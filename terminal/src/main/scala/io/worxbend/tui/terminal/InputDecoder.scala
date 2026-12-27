package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, KeyModifiers, Position, Size}

import java.io.InterruptedIOException

import scala.collection.mutable.ArrayDeque
import scala.concurrent.duration.Duration

/** Decodes terminal input bytes into [[Event]]s: printable keys, control keys, ANSI CSI/SS3 escape sequences for
  * navigation and function keys, kitty-protocol keys, bracketed paste, and both SGR and legacy X10 mouse reports.
  *
  * Reads through an injected `read(timeoutMillis) => Int` function, so the decoder is testable with scripted input and
  * independent of JLine. That function answers with a character code, or with one of two *different* negative values,
  * spelled the way JLine's `NonBlockingReader` spells them:
  *
  *   - [[InputDecoder.EndOfStream]] (`-1`) — end of file. The other end of the stream is gone (piped input that ran
  *     out, a closed terminal) and no later read can ever produce a character. This decodes to `Event.EndOfInput`.
  *   - any other negative value, in practice `-2` — the read timed out with nothing available. This decodes to `None`,
  *     and the next read may well produce a character.
  *
  * Telling those two apart is the whole point of the distinction: while they were collapsed into one "nothing
  * available" answer, a caller polling after end of file got an instant `None` every time and spun at 100% CPU.
  *
  * A sequence the decoder does not recognize — a device-attributes reply, a cursor-position report, a torn sequence
  * that timed out mid-flight — decodes to `None` and is dropped. It must never be reported as a key: synthesizing an
  * `Escape` from unparsed bytes means a capability probe silently closes the user's dialog. Two terminal messages are
  * the exception and surface as events, because they describe something that *happened* rather than answer something
  * this library asked: a mode 2048 in-band resize report is an `Event.Resize`, and a mode 2031 colour-scheme report is
  * an `Event.ColorSchemeChanged`.
  *
  * An instance is **not** thread-safe: it owns a shared read cursor and a buffer of pending characters, so exactly one
  * reading thread may call `decode`. Two threads calling it at once interleave their reads into sequences neither of
  * them sent, and the pending buffer can hand one thread's characters to the other. `JLine3Backend` upholds this by
  * only ever decoding from the thread parked in its blocking read.
  *
  * A `wake()` — the interrupt `JLine3Backend` uses to pull the render thread out of a blocking read, which JLine's
  * reader surfaces as an `InterruptedIOException` — consumes no character and yields without converting remaining text
  * into keys. One that lands while a sequence is half read re-queues everything of it consumed so far (`ESC`, `ESC O`,
  * `ESC [ 1 ; 5`, a high surrogate), so the next `decode` re-parses the sequence whole once the rest arrives; one that
  * lands inside a control string being skipped leaves the skip resumable, so no part of a reply is ever dispatched as a
  * keypress. A re-queued `ESC` does not restart the escape window: the resumed read is given what was left of the
  * interrupted read's budget, so a lone Escape is reported once `escapeTimeoutMillis` has elapsed however often the
  * wakes come. A *timeout* — as opposed to a wake — still tears the sequence exactly as it always did, because a
  * timeout says the rest never came where a wake says nothing about the bytes still in flight.
  *
  * `escapeTimeoutMillis` bounds how long the decoder waits for the rest of a sequence after `ESC`. It also decides how
  * long a lone `ESC` takes to report; raise it on high-latency links where a real `ESC [ A` can arrive split.
  * `nanoTime` is the monotonic clock every deadline here is measured against — the reply round trips' and the escape
  * window's. It is injectable so a test can move it by hand; production code leaves it on `System.nanoTime`.
  *
  * An `ESC` always *starts* a sequence, so one arriving mid-sequence aborts whatever was being read (ECMA-48 says so,
  * and every terminal relies on it). The decoder hands that `ESC` back rather than consuming it, which means two
  * genuine Escape presses report two `Escape` keys — the second one after the escape timeout — where a truncated
  * sequence followed by a real one reports only the real one.
  */
private[terminal] final class InputDecoder(
    read: Long => Int,
    escapeTimeoutMillis: Long = InputDecoder.DefaultEscapeTimeoutMillis,
    nanoTime: () => Long = () => System.nanoTime(),
):

  import InputDecoder.*

  /** Characters already taken from the reader that the next reads must see again, in wire order.
    *
    * Two things put characters here. A speculative read that turns out to belong to the *next* sequence is pushed back
    * — an `ESC` arriving mid-CSI, the non-surrogate after a lone high surrogate. And a `wake()` interrupt that lands
    * while a sequence is half read re-queues everything of that sequence consumed so far, so the next [[decode]]
    * re-parses the whole sequence once the rest arrives instead of the prefix being lost and the remainder delivered as
    * literal keystrokes. Bounded by [[InputDecoder.PendingCapacity]]: the longest prefix a sequence can re-queue is the
    * CSI introducer plus [[InputDecoder.MaxParamLength]] parameter characters, and exceeding the bound is a programmer
    * error in this class, never something input can cause.
    */
  private val pending = ArrayDeque.empty[Int]

  /** When the read a wake interrupted would have given up, carried to the read that resumes it.
    *
    * A re-queued prefix is consumed without touching the reader, so the first reader read of the next [[decode]] is the
    * very read the wake cut short; it gets the *remaining* budget of that read rather than a fresh escape window.
    * Without this a lone `ESC` under wakes arriving closer together than `escapeTimeoutMillis` — a 60 fps ticker —
    * would be re-queued forever and never reported; with it the Escape is reported once the window has elapsed, even if
    * every read inside it was interrupted. See [[nextInSequence]].
    */
  private var carriedDeadline: Option[Long] = None

  /** A control-string skip in progress, kept across wakes exactly as [[paste]] is. See [[skipControlString]]. */
  private var controlString: Option[ControlStringSkip] = None

  /** An overrun CSI scan still discarding towards its final byte when a wake landed. See [[scanCsi]]. */
  private var csiOverrun: Option[CsiProgress] = None

  /** Whether the most recent [[decodeOnce]] was cut short mid-sequence by an `InterruptedIOException`. */
  private var wakeInterrupted = false

  /** Whether the stream has already reported end of file.
    *
    * End of file is permanent, so this is a latch: once it is set, [[decode]] answers `Event.EndOfInput` without
    * reading again. Remembering it is what keeps a caller from being told "nothing available" a moment later and going
    * back to waiting on a stream that can never speak — and it means the underlying reader is not touched again after
    * it has said it is finished.
    */
  private var ended = false

  /** In-flight paste progress belongs to the decoder, not a decode call: a wake only suspends its read. */
  private var paste: Option[PasteProgress] = None

  /** The reply round trips' half of the decoder's state: answers awaited, answers received, and the events deferred
    * while waiting. See [[ReplyCapture]].
    */
  private val replies = ReplyCapture(nanoTime)

  /** How many deferred events have been dropped because the queue was full. See [[ReplyCapture.deferredDrops]]. */
  private[terminal] def deferredDrops: Long = replies.deferredDrops

  /** The pixel size the last in-band resize report carried, once. See [[ReplyCapture.takeInBandPixels]]. */
  private[terminal] def takeInBandPixels(): Option[Size] = replies.takeInBandPixels()

  /** Decodes the next event, blocking up to `timeoutMillis` for the first character.
    *
    * `None` means "no event": either the timeout elapsed or the bytes read were a sequence with no glyphora meaning.
    *
    * An event held back by a cursor-position query is delivered first and costs no read at all, so a key pressed during
    * that round trip reaches the application in the order it was typed.
    */
  def decode(timeoutMillis: Long): Option[Event] =
    replies.takeDeferred().orElse(decodeOnce(timeoutMillis))

  /** [[decode]] without the deferred queue: one read, one decode. */
  private def decodeOnce(timeoutMillis: Long): Option[Event] =
    wakeInterrupted = false
    if ended then Some(Event.EndOfInput)
    else if paste.nonEmpty then paste.flatMap(decodePaste)
    else if controlString.nonEmpty then controlString.flatMap(resumeControlString)
    else if csiOverrun.nonEmpty then csiOverrun.flatMap(resumeCsiOverrun)
    else
      val first = next(timeoutMillis)
      if first == EndOfStream then
        ended = true
        Some(Event.EndOfInput)
      else if first < 0 then None
      else
        // A wake that interrupts a read *inside* the sequence `first` opened has re-queued everything consumed so far
        // by the time it unwinds to here — see `pending` — so nothing is lost and the next decode re-parses it. An
        // interrupt on the read of `first` itself is left to the caller: nothing was consumed, and `EventPump` already
        // reads it as "nothing arrived".
        try decodeFirst(first)
        catch
          case _: InterruptedIOException =>
            wakeInterrupted = true
            None

  /** Reads the terminal's reply to a Device Status Report, giving up after `timeout`.
    *
    * Called only by [[JLine3Backend.queryCursorPosition]], immediately after it has written `ESC[6n`. While this is
    * running, a `CSI row ; column R` is read as that report; at every other moment the same bytes stay the F3 key, and
    * [[isFunctionKey3]] explains why the two cannot be told apart on their contents alone.
    *
    * Anything else that decodes while the reply is awaited is a real event the user produced, so it is queued rather
    * than dropped and comes back out of the next [[decode]] calls in order — in order up to the deferred queue's bound,
    * past which the oldest waiters are dropped and counted in [[deferredDrops]]. `None` means the terminal did not
    * answer in time — which is the ordinary outcome on a terminal that does not implement the report, not a failure.
    *
    * Subject to the same one-reader rule as [[decode]], and for a sharper reason: a second thread decoding concurrently
    * would take the reply out of this one's hands and drop it as an unrecognised sequence.
    */
  private[terminal] def readCursorReport(timeout: Duration): Option[Position] =
    replies.armCursorReport()
    try awaitReply(timeout, () => replies.cursorReport)
    finally replies.disarmCursorReport()

  /** Reads the terminal's reply to [[AnsiSequences.RequestTextAreaPixels]], giving up after `timeout`.
    *
    * Called only by [[JLine3Backend.windowSize]], immediately after it has written `ESC[14t`. Everything
    * [[readCursorReport]] says about ordering applies unchanged: it must run on the render thread, a key typed while
    * the reply is in flight is queued rather than dropped, and `None` means the terminal did not answer — which is the
    * ordinary outcome on the many terminals that do not implement the report.
    */
  private[terminal] def readTextAreaSize(timeout: Duration): Option[Size] =
    replies.armTextAreaReport()
    awaitReply(timeout, () => replies.textAreaReport)

  /** Reads the terminal's answers to the capability queries, giving up after `timeout`.
    *
    * Called only by [[JLine3Backend.enableRawMode]], immediately after it has written the queries — DA1 last, because
    * DA1 is the fence: terminals answer in the order the queries arrived, so its reply means everything that was going
    * to be answered has been.
    *
    * Subject to the same rules as the other two reply round trips: render thread only, and a key typed while the
    * answers are in flight is queued rather than dropped, both bounded as [[ReplyCapture]] documents. A terminal that
    * answers nothing at all — including one that does not implement DA1 — costs the full timeout once, at start-up, and
    * yields [[TerminalCapabilities.unknown]], which every caller reads as "use the features anyway".
    */
  private[terminal] def readCapabilityReport(timeout: Duration): TerminalCapabilities =
    replies.armProbe()
    try
      val _ = awaitReply(timeout, () => Option.when(replies.isProbeFenceReached)(()))
      replies.probeResult
    finally replies.disarmProbe()

  /** Pumps the decoder until `arrived` answers or `timeout` runs out, queueing every real event it meets.
    *
    * Shared by the two reply round trips so there is one loop, and therefore one place where the ordering guarantee
    * they both make — nothing the user typed is lost, it is only deferred — is actually implemented. The "nothing is
    * lost" half holds up to the deferred queue's bound: past it the oldest deferred events are dropped and counted,
    * which is what keeps an unbounded wait on a chatty terminal from growing the queue without end.
    *
    * `Duration.Inf` means "wait until the reply arrives", and so does any finite wait too large to express in
    * nanoseconds. That second case is not pedantry: `Long.MaxValue * 1_000_000` does not fit in a `Long`, it wraps
    * round to a small negative number, and the deadline computed from it is a moment about a millisecond in the *past*
    * — the loop below would never run once, and the query would answer "the terminal cannot say" without having waited
    * at all. `MaxWaitMillis` is where that clamp sits.
    */
  private def awaitReply[A](timeout: Duration, arrived: () => Option[A]): Option[A] =
    val unbounded = !timeout.isFinite || timeout.toMillis >= InputDecoder.MaxWaitMillis / 2
    val deadline  = if unbounded then Long.MaxValue else nanoTime() + math.max(1L, timeout.toMillis) * NanosPerMilli
    // `ended` stops the wait: past end of file `decodeOnce` answers without reading, so the loop would only spin
    while arrived().isEmpty && !ended && (unbounded || deadline - nanoTime() > 0) do
      // an unbounded wait still reads in bounded steps, so the loop keeps its shape and each read has a sane timeout
      // to hand the terminal
      val remaining =
        if unbounded then InputDecoder.UnboundedPollMillis
        else math.max(1L, (deadline - nanoTime()) / NanosPerMilli)
      decodeOnce(remaining).foreach(replies.defer)
      if wakeInterrupted then throw new InterruptedIOException("wake")
    arrived()

  private def decodeFirst(first: Int): Option[Event] =
    if first == Esc then decodeEscape() else decodeControl(first, KeyModifiers.None)

  /** One non-`ESC` input byte as a key, folding in whatever modifiers its prefix already established.
    *
    * Shared by the bare and the `ESC`-prefixed paths, so Alt+Backspace reports [[KeyCode.Backspace]] with
    * [[KeyModifiers.Alt]] rather than a raw `Char(127)`. A key spec names the key, so a decoded event that names
    * something else is a binding that can never fire — and the kitty path (`CSI 127;3u`) already reports the named key,
    * which would otherwise make the very same binding work on one terminal and not on another.
    *
    * The C0 controls that are not a named key are reported as the Ctrl-plus-character they encode: `0x01`-`0x1a` are
    * Ctrl+A to Ctrl+Z, `0x00` is Ctrl+Space, and `0x1c`-`0x1f` are Ctrl plus `\`, `]`, `^`, `_` (ASCII caret notation).
    * Reporting those as an unmodified `Char` is worse than useless — text inputs insert any character that arrives with
    * no modifier, so the control code lands in the model as an invisible, zero-width, corrupt cell.
    *
    * The 8-bit C1 range (`0x80`-`0x9f`) names no key at all — it is what an 8-bit-mode terminal sends instead of an
    * `ESC` prefix — so it decodes to `None` for the same reason: reporting one as an unmodified `Char` corrupts every
    * text model it reaches. The reader hands back UTF-16 code units, never raw UTF-8 bytes, so a value in that range
    * here is a genuine C1 character and never a continuation byte.
    */
  private def decodeControl(byte: Int, modifiers: KeyModifiers): Option[Event] =
    byte match
      case 0x0d | 0x0a                 => key(KeyCode.Enter, modifiers)
      case 0x09                        => key(KeyCode.Tab, modifiers)
      case 0x7f | 0x08                 => key(KeyCode.Backspace, modifiers)
      case c if c >= 1 && c <= 26      => key(KeyCode.Char('a' + c - 1), modifiers | KeyModifiers.Ctrl)
      case 0                           => key(KeyCode.Char(' '), modifiers | KeyModifiers.Ctrl)
      case c if c >= 0x1c && c <= 0x1f => key(KeyCode.Char(c + 0x40), modifiers | KeyModifiers.Ctrl)
      case c if c >= 0x80 && c <= 0x9f => None
      case c                           => printable(c, modifiers)

  /** A printable character, recombining a UTF-16 surrogate pair into the single code point it encodes.
    *
    * The reader hands back UTF-16 code units, so an astral character (any emoji) arrives as two surrogates; reporting
    * them separately would deliver two unpaired halves that corrupt whatever string they land in. A surrogate that
    * turns out to have no partner is dropped for the same reason: half a character is not a keypress, and the byte that
    * followed it is pushed back so the next `decode` still sees it. A wake while waiting for the low half re-queues the
    * high one (and [[decodeEscape]] the `ESC` before it, when there was one), so the pair is recombined on the next
    * decode instead of being lost.
    */
  private def printable(first: Int, modifiers: KeyModifiers): Option[Event] =
    if Character.isHighSurrogate(first.toChar) then
      val low = requeuingOnWake(first)(nextInSequence())
      if low >= 0 && Character.isLowSurrogate(low.toChar) then
        key(KeyCode.Char(Character.toCodePoint(first.toChar, low.toChar)), modifiers)
      else
        pushBack(low)
        None
    else if Character.isLowSurrogate(first.toChar) then None
    else key(KeyCode.Char(first), modifiers)

  /** A lone ESC is the Escape key; ESC `[`/`O` opens a control sequence; ESC `]`/`P`/`_` opens a terminal reply; ESC
    * plus anything else is Alt plus whatever that byte decodes to on its own.
    *
    * On a wake anywhere inside the sequence the `ESC` goes back to the front of [[pending]], ahead of whatever the body
    * re-queued, and the next decode re-parses the sequence against the remaining escape window ([[carriedDeadline]]).
    */
  private def decodeEscape(): Option[Event] = requeuingOnWake(Esc)(decodeEscapeBody(nextInSequence()))

  /** The body of [[decodeEscape]], taking the character after the `ESC` as an argument rather than reading it.
    *
    * Split out so [[skipControlString]] can re-dispatch a character it has already consumed — the one that ended a
    * truncated reply by opening a new sequence — and have the decode that was skipping the reply answer for that
    * sequence, which is the ordering the truncated-reply regressions pin.
    */
  private def decodeEscapeBody(byte: Int): Option[Event] =
    byte match
      case c if c < 0      => key(KeyCode.Escape)
      case '['             => decodeCsi()
      case 'O'             => decodeSs3()
      case Esc             =>
        // ESC ESC: the second ESC opens the *next* sequence, so it is handed back rather than swallowed. That is what
        // makes `ESC` followed by an arrow key report Escape and then Up instead of Escape and the literal text `[A`.
        pushBack(Esc)
        key(KeyCode.Escape)
      case ']' | 'P' | '_' => skipControlString()
      case c               => decodeControl(c, KeyModifiers.Alt)

  /** Consumes an OSC (`ESC ]`), DCS (`ESC P`) or APC (`ESC _`) control string up to its terminator and drops it — or,
    * during a capability probe, reads it first.
    *
    * These carry terminal *replies* — an OSC 11 background-colour answer, a DECRQSS status report, a kitty graphics
    * acknowledgement. The only one glyphora asks for is OSC 11, and only inside [[readCapabilityReport]]; anything
    * sharing the tty (tmux, a shell prompt, a program run under [[Backend.suspend]]) can leave any of them in the
    * buffer, and without this the introducer surfaces as Alt+`]` and every byte of the payload is dispatched as a
    * keystroke — where a `q` quits and an Enter submits.
    *
    * The price is that Alt+`]`, Alt+Shift+P and Alt+`_` can no longer be bound: their legacy encoding is byte-identical
    * to a control-string introducer, and one byte of lookahead cannot tell the two apart. That trade is deliberate — a
    * dead rare key beats a reply typing itself into the focused widget — and routing the OSC 11 answer to the probe
    * changes nothing about it: the string is consumed exactly as before, and only its *payload* is now also read while
    * a probe is listening. Outside a probe the payload is still dropped unread, so a stray reply cannot rewrite what
    * start-up established.
    *
    * A truncated reply — one whose `ESC` opens a new sequence instead of the `ESC \` terminator — is *not* dropped: the
    * character after that `ESC` is re-dispatched through [[decodeEscapeBody]] and whatever it decodes to is returned
    * from here, so the sequence it opened is never delivered as ordinary keystrokes, where a `q` quits and an Enter
    * submits.
    *
    * The payload is unbounded, so a wake cannot re-queue it. The skip is resumable instead, exactly as a paste is: the
    * terminator state and the `consumed` budget behind [[MaxControlStringLength]] survive the wake, and the next
    * [[decode]] keeps discarding until the terminator, the cap, or permanent end of file before it reads anything as a
    * key. Nothing of a reply may ever be dispatched as a keypress; a cap that restarted on every wake would also let a
    * wake-happy app skip without end.
    */
  private def skipControlString(): Option[Event] =
    val skip = ControlStringSkip()
    controlString = Some(skip)
    resumeControlString(skip)

  /** Hands a completed control string's payload to the probe, when one is listening. Only a string that reached its
    * terminator gets here: a truncated one has no trustworthy payload and is dropped whole.
    */
  private def captureControlString(skip: ControlStringSkip): Unit =
    replies.captureControlString(skip.payload.result())

  /** Continues `skip` until the terminator, the length cap, a timeout, or the next wake — see [[skipControlString]].
    *
    * A truncated control string whose `ESC` opens another control string (`ESC ]`, `ESC P`, `ESC _`) restarts the loop
    * iteratively rather than recursing through [[decodeEscapeBody]], so repeated malformed introducers cannot overflow
    * the call stack.
    */
  private def resumeControlString(skip: ControlStringSkip): Option[Event] =
    var active                = skip
    var budget                = MaxControlStringLength
    var result: Option[Event] = None
    try
      while budget > 0 && controlString.contains(
          active
        ) && (active.afterEsc || active.consumed < MaxControlStringLength)
      do
        budget -= 1
        if active.afterEsc then
          val terminator = nextInSequence()
          controlString = None
          // `ESC \` ends the string and means nothing else; anything else after the ESC is a new sequence that has to be
          // decoded here. A timed-out read stays `None`: turning a truncated reply into an `Escape` is exactly the
          // invented keypress this class promises never to report. A wake inside *that* sequence has re-queued what it
          // consumed by the time it reaches here; the `ESC` that opened it goes back in front, and the next decode
          // re-parses it whole.
          if terminator == '\\' then captureControlString(active)
          else if terminator == ']' || terminator == 'P' || terminator == '_' then
            active = ControlStringSkip()
            controlString = Some(active)
          else if terminator >= 0 then
            result =
              try decodeEscapeBody(terminator)
              catch
                case _: InterruptedIOException =>
                  requeue(Seq(Esc))
                  wakeInterrupted = true
                  None
        else
          val c = nextInSequence()
          active.consumed += 1
          if c == Bel then
            controlString = None
            captureControlString(active)
          else if c < 0 then controlString = None
          else if c == Esc then active.afterEsc = true
          else if active.payload.length < MaxCapturedControlString then active.payload.append(c.toChar)
      if active.consumed >= MaxControlStringLength && controlString.contains(active) then controlString = None
      result
    catch
      // the wake consumed no character: the skip, its terminator state and its length budget stay exactly as they are,
      // and the next decode resumes discarding before it reads anything as a key
      case _: InterruptedIOException =>
        wakeInterrupted = true
        result

  /** Mutable progress of a control-string skip, confined to the decoder's one reading thread and retained only until
    * the string ends. `consumed` is the budget behind [[MaxControlStringLength]]; a wake leaves it where it was.
    * `payload` keeps the first [[MaxCapturedControlString]] characters of the string for [[captureControlString]] — a
    * colour reply is a few dozen characters, and anything longer is not a reply this library reads.
    */
  private final class ControlStringSkip:
    var consumed = 0
    var afterEsc = false
    val payload  = StringBuilder()

  /** CSI sequences: parameters (digits, `;`, `:` and the private `<`/`>`/`=`/`?` prefixes) then a final byte in
    * 0x40-0x7E. [[scanCsi]] reads the sequence off the wire and says how it ended; only a complete one becomes an
    * event, because a torn or oversized sequence must never be turned into an invented key.
    */
  private def decodeCsi(): Option[Event] =
    scanCsi(CsiProgress()) match
      case CsiScan.Complete(params, finalByte)      => decodeCsiFinal(params, finalByte)
      case CsiScan.Overrun(prefix, Some(finalByte)) =>
        if finalByte == 'c' then
          val _ = replies.captureProbeReply(prefix, finalByte)
        None
      case CsiScan.Torn | CsiScan.Overrun(_, None)  => None

  /** Reads the body of a CSI sequence — everything after the `ESC [` introducer — and names how it ended.
    *
    * Called from [[decodeCsi]] with a fresh `progress`, and from [[resumeCsiOverrun]] with one a wake left behind, on
    * the same thread as [[decode]], because it advances the decoder's shared read cursor (and therefore its pending
    * buffer). It never decides what a sequence *means*; it only hands back the parameters and the final byte, or the
    * reason there are none.
    *
    * The three outcomes:
    *   - [[CsiScan.Complete]] — a final byte in 0x40-0x7E arrived with the parameters intact.
    *   - [[CsiScan.Torn]] — the read timed out mid-flight, so the sequence never finished arriving.
    *   - [[CsiScan.Overrun]] — the sequence outgrew [[MaxParamLength]] (and possibly [[MaxSequenceLength]] on top of
    *     that), so its parameters are no longer trustworthy.
    *
    * Only `Complete` produces an event; the other two are dropped by the caller. Past [[MaxParamLength]] the scan keeps
    * reading anyway, discarding characters until the final byte, because a verbose primary-DA reply really does overrun
    * that budget on some terminals and stopping mid-sequence left the remaining parameter digits in the buffer to be
    * decoded as keystrokes at startup. [[MaxSequenceLength]] is the backstop that keeps that resynchronization from
    * running forever: reached only once the parameter budget has already overflowed, it abandons the read outright.
    *
    * A wake is not a tear. While the parameters are intact it re-queues `[` and every parameter character read so far
    * (the `ESC` is [[decodeEscape]]'s to re-queue) and lets the interrupt unwind, so the next decode re-parses the
    * whole sequence; once they have overrun there is nothing trustworthy to re-queue, so the scan is parked in
    * [[csiOverrun]] and the next decode resumes discarding towards the final byte instead of reading the rest as
    * keystrokes.
    */
  private def scanCsi(progress: CsiProgress): CsiScan =
    var result: CsiScan = CsiScan.Torn
    var done            = false
    while !done do
      try
        val c = nextInSequence()
        progress.consumed += 1
        if c < 0 then done = true // Torn: the read timed out (or hit end of file) before the final byte
        else if c == Esc then
          // an ESC means the sequence in flight was torn off by a new one; hand it back so the next `decode` re-parses
          // it rather than consuming the new sequence's `[` as this one's final byte
          pushBack(c)
          done = true
        else if c >= 0x40 && c <= 0x7e then
          result =
            if progress.overrun then CsiScan.Overrun(progress.privatePrefix, Some(c))
            else CsiScan.Complete(progress.params.result(), c)
          done = true
        else if progress.params.length < MaxParamLength then progress.params.append(c.toChar)
        else if progress.consumed >= MaxSequenceLength then
          result = CsiScan.Overrun(progress.privatePrefix, None) // not a sequence at all: stop looking for a final byte
          done = true
        else progress.overrun = true // parameters are being dropped; the scan continues so the stream stays aligned
      catch
        case wake: InterruptedIOException =>
          if progress.overrun then
            csiOverrun = Some(progress)
            wakeInterrupted = true
            done = true
          else
            requeue('['.toInt +: progress.params.toSeq.map(_.toInt))
            throw wake
    result

  /** Picks an overrun scan up where a wake left it. It can only end Torn or Overrun, and neither is an event. */
  private def resumeCsiOverrun(progress: CsiProgress): Option[Event] =
    csiOverrun = None // re-installed by the scan if another wake lands before the final byte
    scanCsi(progress) match
      case CsiScan.Overrun(prefix, Some('c')) =>
        val _ = replies.captureProbeReply(prefix, 'c')
      case _                                  => ()
    None

  /** Mutable progress of one CSI scan, confined to the decoder's one reading thread. It outlives the scan only when a
    * wake lands after the parameters overran — see [[csiOverrun]].
    */
  private final class CsiProgress:
    val params   = StringBuilder()
    var consumed = 0
    var overrun  = false

    def privatePrefix: String =
      if params.nonEmpty && (params.charAt(0) == '?' || params.charAt(0) == '>' || params.charAt(0) == '=') then
        params.charAt(0).toString
      else ""

  /** Dispatches a complete CSI sequence to its decoding tier: mouse report, terminal reply, or key.
    *
    * The tiers are tried in this order on purpose, and the order is load-bearing twice over: the mouse forms claimed by
    * [[isMouseReport]] overlap the urxvt form's bare `M` final byte, and a terminal reply (`?`/`>`/`=` parameters, a
    * cursor report's `R`, XTWINOPS's `t`) must be recognised before the key path can reach for it, because a reply is
    * never a key. Within each tier the same rule holds — see [[decodeMouseForm]] and [[decodeTerminalReply]].
    */
  private def decodeCsiFinal(params: String, finalByte: Int): Option[Event] =
    if isMouseReport(params, finalByte) then decodeMouseForm(params, finalByte)
    else if isTerminalReply(params, finalByte) then decodeTerminalReply(params, finalByte)
    else decodeCsiModifiedKey(params, finalByte)

  /** Whether a sequence is one of the three mouse report forms: X10 (`CSI M`), SGR (`CSI < … M/m`) or urxvt (`CSI …
    * M`).
    */
  private def isMouseReport(params: String, finalByte: Int): Boolean =
    finalByte == 'M' || (params.startsWith("<") && finalByte == 'm')

  /** The three mouse report forms, in the order they have to be tried. */
  private def decodeMouseForm(params: String, finalByte: Int): Option[Event] =
    if params.isEmpty && finalByte == 'M' then decodeX10Mouse()
    else if params.startsWith("<") && (finalByte == 'M' || finalByte == 'm') then
      decodeSgrMouse(params.drop(1), finalByte == 'M')
    // empty params and the `<` prefix were both taken above, so a bare `M` here is the urxvt form
    else decodeUrxvtMouse(params)

  /** Whether a sequence is a reply from the terminal rather than user input: a private-parameter reply (DA, DECRPM,
    * XTVERSION, a colour-scheme report), a cursor-position report, or an XTWINOPS answer.
    */
  private def isTerminalReply(params: String, finalByte: Int): Boolean =
    isPrivateReply(params) || (replies.isAwaitingCursorReport && finalByte == 'R') || finalByte == 't'

  /** The terminal replies, in the order they have to be tried. Query replies are captured and yield `None`; unsolicited
    * notifications (`ColorSchemeChanged`, `Resize`) become [[Event]]s.
    */
  private def decodeTerminalReply(params: String, finalByte: Int): Option[Event] =
    if isPrivateReply(params) && finalByte == 'n' then decodeColorSchemeReport(params)
    else if isPrivateReply(params) then
      replies.captureProbeReply(params, finalByte)
      None
    // A cursor-position report is caught here rather than down in `decodeCsiKey`, because its second parameter is a
    // *column*, and the modifier extraction below rejects any second parameter above 16 — so a report from anywhere
    // right of column 16 would never have reached a case at all.
    else if replies.isAwaitingCursorReport && finalByte == 'R' then
      parameterNumbers(parameterFields(params)).foreach(replies.captureCursorReport)
      None
    // XTWINOPS `CSI 4 ; h ; w t` and mode 2048 `CSI 48 ; rows ; cols ; h ; w t`. Caught here, before the key path,
    // because `t` is not a key on any terminal and a reply must never be dispatched into whatever has focus.
    else decodeWindowReport(params)

  /** Decodes a `CSI … t` window report: `CSI 4 ; h ; w t` records the text-area pixel reply, while a mode 2048
    * `CSI 48 ; rows ; columns ; h ; w t` notification records any valid pixel size and delivers `Event.Resize`.
    *
    * The wire order is rows/height first in both; [[Size]] is width/columns first. Any other leading parameter is some
    * other XTWINOPS answer (`8` is characters, `9` is screen) and is dropped rather than misread.
    */
  private def decodeWindowReport(params: String): Option[Event] =
    parameterNumbers(parameterFields(params)).flatMap {
      case Seq(TextAreaReport, height, width)
          if height >= 0 && width >= 0 && height <= MaxPixelDimension && width <= MaxPixelDimension =>
        replies.captureTextAreaReport(Size(width, height))
        None
      case InBandResizeReport +: rows +: columns +: pixels
          if rows > 0 && columns > 0 && rows <= MaxWindowDimension && columns <= MaxWindowDimension =>
        val pixelSize = pixels match
          case height +: width +: _
              if height > 0 && width > 0 && height <= MaxPixelDimension && width <= MaxPixelDimension =>
            Some(Size(width, height))
          case _ => None
        replies.captureInBandPixels(pixelSize)
        Some(Event.Resize(Size(columns, rows)))
      case _ => None
    }

  /** A CSI key sequence: the modifier, when the sequence carries one, is the second parameter. */
  private def decodeCsiModifiedKey(params: String, finalByte: Int): Option[Event] =
    val fields = parameterFields(params)
    parameterNumbers(fields).flatMap { numbers =>
      val eventType = kittyEventType(fields)
      numbers.drop(1).headOption match
        case Some(code) => modifiersFromCode(code).flatMap(decodeCsiKey(numbers, eventType, finalByte, _))
        case None       => decodeCsiKey(numbers, eventType, finalByte, KeyModifiers.None)
    }

  /** The numeric parameters of a CSI sequence, in order, read from its [[parameterFields]].
    *
    * One reading of the parameter string for every sequence shape, because the two that existed disagreed: the mouse
    * one accepted neither an empty field nor a sub-parameter, so an SGR report written as `CSI <0:1;10;5M` — legal, and
    * what a terminal that reports a sub-parameter sends — matched nothing and the whole click was dropped.
    *
    * An empty field keeps its position and defaults to 1 (`CSI ;5A` is Ctrl+Up, exactly as `CSI 1;5A` is — ECMA-48
    * §5.4.1: "a default value of 1 is used when no explicit value is given"), and a `:` sub-parameter (kitty writes the
    * shifted key and the base layout key after a colon) is discarded: glyphora has no vocabulary for it, and a
    * parameter it cannot read must not shift the ones after it out of position.
    *
    * All or nothing: `None` when any field is not an Int (an overflow, a stray byte). Dropping just that field moved
    * every later one a slot left — `CSI 113;4294967297u` lost its modifier and arrived as a bare `q` — so a sequence
    * with an unreadable field decodes to no event at all.
    */
  private def parameterNumbers(fields: Seq[String]): Option[Seq[Int]] =
    val numbers = fields.flatMap(_.takeWhile(_ != ':').toIntOption)
    Option.when(numbers.length == fields.length)(numbers)

  /** The positional fields of a CSI parameter string.
    *
    * One owner for "which field is at which index", because that is the rule the numeric reading above and the
    * sub-parameter reading in [[kittyEventType]] must agree on. An empty field (`CSI ;5A`, a sequence that omits its
    * first parameter) keeps its position and reads as `"1"`: skipping it instead used to shift every later field one
    * slot left, and the modifier code landed in the key's own slot — `CSI ;5A` decoded as a plain Up with Ctrl dropped.
    * A sequence with no parameters at all stays field-less, so `CSI ~` names nothing rather than defaulting to
    * `CSI 1~`.
    */
  private def parameterFields(params: String): Seq[String] =
    if params.isEmpty then Seq.empty
    else params.split(";", -1).toSeq.map(field => if field.isEmpty then "1" else field)

  /** Decodes a CSI key sequence, then applies the kitty event type ([[kittyEventType]]) the sequence carried.
    *
    * The event type is applied once, here, rather than inside the arm for the kitty `u` form. A terminal asked for
    * event types by [[Backend.enableKeyEventTypes]] reports them on *every* key it sends, and the keys that kept their
    * legacy shapes — `CSI 1;1:3B` for a released Down arrow, `CSI 3;1:3~` for a released Delete — carry it in the same
    * sub-parameter of the same parameter. Reading it in one place is what keeps an arrow release from arriving as a
    * second press, which made a list scroll two rows per keystroke in an application that opted in.
    */
  private def decodeCsiKey(
      numbers: Seq[Int],
      eventType: Int,
      finalByte: Int,
      modifiers: KeyModifiers,
  ): Option[Event] =
    decodeCsiKeyPress(numbers, finalByte, modifiers).map(withEventType(_, eventType))

  /** The event a CSI key sequence names, always as a press; [[decodeCsiKey]] turns it into a release when the sequence
    * said so.
    */
  private def decodeCsiKeyPress(
      numbers: Seq[Int],
      finalByte: Int,
      modifiers: KeyModifiers,
  ): Option[Event] =
    finalByte match
      // `CSI 1 R` is F3 only when it cannot be a cursor report; see `isFunctionKey3`
      case 'R' if !isFunctionKey3(numbers)                => None
      case 'Z'                                            => key(KeyCode.Tab, modifiers | KeyModifiers.Shift)
      case 'I'                                            => Some(Event.FocusGained)
      case 'O'                                            => Some(Event.FocusLost)
      case 'u'                                            => decodeKittyKey(numbers, modifiers)
      case '~' if numbers.headOption.contains(PasteStart) =>
        val progress = PasteProgress()
        paste = Some(progress)
        decodePaste(progress)
      case '~'                                            => decodeTilde(numbers, modifiers)
      // arrows, Home/End and kitty's `CSI 1 P/Q/R/S` F1-F4: the same letters as the SS3 forms in `decodeSs3`
      case letter                                         => CsiKeys.letterKey(letter).flatMap(key(_, modifiers))

  /** A `CSI ? 997 ; state n` colour-scheme report: folded into the probe while one is listening, and an event
    * otherwise.
    *
    * The one private-parameter reply that *does* become an event, and deliberately so. During the probe it is the
    * answer to the `CSI ? 996 n` query and is read like any other answer. After the probe it is a mode 2031
    * notification — the user flipped their system theme — which is something that happened, not something this library
    * asked, and the application has to hear about it to follow. Any other DSR with private parameters is dropped as it
    * always was.
    */
  private def decodeColorSchemeReport(params: String): Option[Event] =
    CapabilityReplies.colorSchemeReport(params) match
      case Some(scheme) if replies.isProbing =>
        replies.captureColorScheme(scheme)
        None
      case Some(scheme)                      => Some(Event.ColorSchemeChanged(scheme))
      case None                              => None

  /** Whether a `CSI … R` is F3 rather than a cursor-position report.
    *
    * The two collide: F3 (modified) is `CSI 1 ; modifier R`, a CPR is `CSI row ; column R`, and a CPR must never
    * surface as a key. They are told apart by F3's first parameter always being 1 and its second always being a
    * plausible xterm modifier code — rejecting every two-parameter form instead, as this used to, drops Ctrl+F3 and
    * Shift+F3 while their F1/F2/F4 neighbours work. A report of row 1 at a column of 16 or less is ambiguous on its
    * contents alone; it reaches this check only when no cursor query is armed and none timed out within the grace
    * window [[ReplyCapture.isAwaitingCursorReport]] keeps open, so it is read as F3.
    */
  private def isFunctionKey3(numbers: Seq[Int]): Boolean =
    numbers match
      case Seq()        => true
      case Seq(1)       => true
      case Seq(1, code) => code >= 1 && code <= MaxModifierCode
      case _            => false

  /** Private-parameter CSI sequences are replies from the terminal (DA, DECRPM, XTVERSION), never user input. */
  private def isPrivateReply(params: String): Boolean =
    params.nonEmpty && (params.head == '?' || params.head == '>' || params.head == '=')

  /** `CSI n ~` navigation/function keys; the modifier, when present, is the second parameter. */
  private def decodeTilde(numbers: Seq[Int], modifiers: KeyModifiers): Option[Event] =
    numbers.headOption.flatMap(CsiKeys.tildeKey).map(c => Event.Key(KeyEvent(c, modifiers)))

  /** Kitty keyboard protocol `CSI codepoint ; modifiers u`: unambiguous keys, no Esc timeout heuristic.
    *
    * The code point vocabulary itself lives in [[KittyKeys]]; [[foldShiftedChar]] rewrites the one shape kitty reports
    * differently from every legacy terminal.
    */
  private def decodeKittyKey(numbers: Seq[Int], modifiers: KeyModifiers): Option[Event] =
    numbers.headOption.flatMap(KittyKeys.keyCode).map(code => Event.Key(foldShiftedChar(code, modifiers)))

  /** Rewrites a decoded press as a release when the sequence carried [[KittyRelease]], and leaves it alone otherwise.
    *
    * Only a [[Event.Key]] is rewritten. The other things a CSI key sequence can decode to — focus in/out, a bracketed
    * paste — are not keypresses and have no released form, so an event type reported alongside them means nothing.
    */
  private def withEventType(event: Event, eventType: Int): Event =
    event match
      case Event.Key(key) if eventType == KittyRelease => Event.KeyRelease(key)
      case other                                       => other

  /** The event-type sub-parameter of a kitty key report — the `3` in `CSI 97;5:3u`.
    *
    * Kitty writes `modifiers:eventType` in the *second* CSI parameter. [[parameterNumbers]] deliberately drops
    * everything after a `:`, because a sub-parameter it cannot read must not shift the positional parameters after it;
    * this reads that one field back without disturbing that reading, which is why it takes the positional fields rather
    * than the numbers.
    *
    * Missing, unparseable, or any value other than [[KittyRelease]] reads as a press. That is the safe default twice
    * over: it is what a terminal without the flag would have sent, and kitty's auto-repeat (`:2`) is deliberately a
    * press here — see [[Event.KeyRelease]] for why a repeat is not an event of its own.
    */
  private def kittyEventType(fields: Seq[String]): Int =
    fields.lift(1).flatMap(_.split(':').toSeq.lift(1)).flatMap(_.toIntOption).getOrElse(KittyPress)

  /** Rewrites a kitty "base key plus a Shift bit" report into the single legacy encoding, so a key spec has one
    * spelling that works on every terminal.
    *
    * Kitty reports the *unshifted* key together with a Shift modifier — Alt+Shift+A arrives as `CSI 97;4u`, which is
    * `Char('a')` with Alt|Shift. A legacy terminal sends `ESC 'A'` for the same keypress, which [[decodeControl]]
    * reports as `Char('A')` with Alt and no Shift bit. Left alone, the two encodings reach the binding table as
    * different keys: `"alt+A"` would fire under xterm and never under kitty, and `"alt+shift+a"` the reverse. Folding
    * here means exactly one vocabulary ever reaches a [[KeyEvent]], and the legacy one is chosen because it is what
    * every other code path in the library already produces.
    *
    * Two cases, matching what the legacy wire format can actually carry:
    *   - Ctrl is *not* held: emit the uppercase code point and clear Shift — `CSI 97;4u` becomes `Char('A')` + Alt.
    *   - Ctrl *is* held: emit the base (lower-case) code point and clear Shift — a legacy terminal collapses both
    *     Ctrl+S and Ctrl+Shift+S onto the control byte `0x13`, which decodes as `Char('s')` + Ctrl, so case cannot
    *     survive there and must not survive here either. `CSI 115;6u` therefore decodes identically to `0x13`.
    *
    * A character with no uppercase form (a digit, punctuation, an emoji) is left exactly as reported: dropping its
    * Shift bit would throw away the only signal that the key was shifted at all, and reconstructing the shifted glyph
    * would need a keyboard-layout table the decoder does not have.
    */
  private def foldShiftedChar(code: KeyCode, modifiers: KeyModifiers): KeyEvent =
    code match
      case KeyCode.Char(codePoint) if modifiers.hasAny(KeyModifiers.Shift) =>
        val upper = Character.toUpperCase(codePoint)
        if upper == codePoint then KeyEvent(code, modifiers)
        else if modifiers.hasAny(KeyModifiers.Ctrl) then KeyEvent(code, modifiers.without(KeyModifiers.Shift))
        else KeyEvent(KeyCode.Char(upper), modifiers.without(KeyModifiers.Shift))
      case _                                                               => KeyEvent(code, modifiers)

  /** Bracketed paste: everything between `CSI 200~` and `CSI 201~` is one paste payload.
    *
    * The terminator is matched against a rolling tail rather than by consuming a fixed lookahead. A payload may
    * legitimately contain `ESC` (bracketed paste does not guarantee control-free text, and terminals differ on what
    * they filter), and any speculative read that cannot push back would swallow the real terminator's own `ESC [`.
    *
    * [[PasteProgress.PasteLimit]] caps how much of the payload is *kept*, never how much is read. Stopping the loop at
    * the cap left the rest of the payload — and its terminator — in the buffer, where the following `decode` calls read
    * it as ordinary keystrokes and dispatch it into whatever has focus: a `q` quits, an Enter submits. Past the cap the
    * text is truncated but the terminator is still consumed, so the stream stays aligned.
    * [[PasteProgress.PasteDrainLimit]] bounds each batch, so a paste whose terminator never arrives cannot spin here
    * forever. At a budget boundary its retained prefix is delivered once; subsequent calls keep discarding in bounded
    * batches until the stream is aligned again.
    *
    * The two negative answers the reader can give are told apart here, exactly as [[decodeOnce]] tells them apart for
    * an event's first byte — and for the same reason, one sequence deeper. [[EndOfStream]] is permanent: no later read
    * can produce the rest of the payload, so the paste ends where the stream did. A timed-out read is not: the sender
    * has merely gone quiet for [[PasteTimeoutMillis]], which a large paste arriving over a slow link does routinely,
    * and which the reader produces on its own whenever it is configured to return as soon as no byte is ready. Ending
    * the paste there truncated it *and* left the rest of the payload and the `CSI 201~` terminator in the buffer, to be
    * dispatched into the focused widget one keystroke at a time — a paste containing a `q` quit the application and one
    * containing a newline submitted the form. So a stall is waited out instead, up to [[PasteStallLimit]] consecutive
    * empty reads, and the counter resets the moment a character arrives. Exhausting that budget yields the retained
    * prefix once, but keeps the rolling terminator: a sender that resumes even later must still not dispatch commands.
    *
    * A reader interrupt is a wake, not silence or EOF: it yields `None` and leaves the payload, rolling terminator and
    * both budgets intact. The next decode resumes this paste before interpreting any more bytes as keys.
    */
  private def decodePaste(progress: PasteProgress): Option[Event] =
    // The reader clears the interrupt and consumes no character. Keep every counter and the rolling tail so a wake
    // inside the terminator, or while draining oversized input, resumes exactly where it stopped.
    try
      var done = false
      while !done && progress.canDrain(PasteStallLimit) do
        val c = next(PasteTimeoutMillis)
        if c == EndOfStream then
          ended = true
          done = true
        else if c < 0 then progress.recordStall()
        else done = progress.consume(c)
      // A budget is a yield, not a trustworthy end marker. Keep discarding until the terminator or permanent EOF;
      // otherwise a late q/newline becomes an application command. Only the retained prefix is delivered, once.
      if done then paste = None
      progress.finishBatch()
    catch
      case _: InterruptedIOException =>
        wakeInterrupted = true
        None

  /** SS3 sequences (`ESC O x`): F1-F4, Home/End, the DECCKM application-mode cursor keys, and the DECKPAM application
    * keypad.
    *
    * The keypad block is what a terminal sends for the numeric keypad once DECKPAM (`ESC =`, "application keypad mode")
    * is on — the same tmux `xterm-keys` setting that motivates the DECCKM cursor arms below turns it on too. Before
    * these arms existed every one of those finals fell through to `None`, so on such a terminal the whole numeric
    * keypad was dead: pressing keypad `4` typed nothing at all rather than a `4`.
    *
    * Keypad finals fold onto the plain keys they print, exactly as [[KittyKeys]] folds its `KP_*` code points. glyphora
    * has no separate keypad concept, so the same physical key must produce the same event whichever protocol the
    * terminal happens to speak.
    */
  private def decodeSs3(): Option[Event] =
    val finalByte = requeuingOnWake('O'.toInt)(nextInSequence())
    // F1-F4, Home/End and the application cursor keys DECCKM (`CSI ?1h`) turns on, e.g. under tmux `xterm-keys`
    CsiKeys.letterKey(finalByte).fold(decodeSs3Keypad(finalByte))(key(_))

  /** The application keypad (DECKPAM) finals of an SS3 sequence. The finals are those in XTerm's `ctlseqs.ms`,
    * "PC-Style Function Keys".
    */
  private def decodeSs3Keypad(finalByte: Int): Option[Event] =
    finalByte match
      case 'M' => key(KeyCode.Enter)     // keypad Enter
      case 'j' => key(KeyCode.Char('*'))
      case 'k' => key(KeyCode.Char('+'))
      case 'l' => key(KeyCode.Char(',')) // keypad separator, a comma on the layouts that have one
      case 'm' => key(KeyCode.Char('-'))
      case 'n' => key(KeyCode.Char('.')) // keypad Delete doubles as the decimal point
      case 'o' => key(KeyCode.Char('/'))
      case 'X' => key(KeyCode.Char('='))
      case ' ' => key(KeyCode.Char(' '))
      case 'I' => key(KeyCode.Tab)
      // `p` through `y` are the digits 0 through 9, in order. Placed after the letter arms above so that the guard
      // cannot shadow one of them if a final is ever added inside the range.
      case digit if digit >= 'p' && digit <= 'y' => key(KeyCode.Char(('0' + (digit - 'p')).toChar))
      case _                                     => None

  /** SGR mouse report `CSI < b ; x ; y (M|m)`. The parameters are parsed here so that [[parameterNumbers]] stays the
    * decoder's one reading of a CSI parameter string; what the numbers mean is [[MouseReports]]'s.
    */
  private def decodeSgrMouse(params: String, isPress: Boolean): Option[Event] =
    parameterNumbers(parameterFields(params)).flatMap(MouseReports.sgr(_, isPress))

  /** urxvt mouse report `CSI b ; x ; y M` (DEC mode 1015); see [[MouseReports.urxvt]] for the format. */
  private def decodeUrxvtMouse(params: String): Option[Event] =
    parameterNumbers(parameterFields(params)).flatMap(MouseReports.urxvt)

  /** Legacy X10 mouse report `CSI M b x y`: three raw bytes read straight off the wire, which is why this half stays in
    * the decoder — [[MouseReports.x10]] owns the arithmetic on them, including the range check that rejects a
    * replacement character standing in for a coordinate byte.
    */
  private def decodeX10Mouse(): Option[Event] =
    // the `CSI M` introducer is already consumed when this runs, so each read re-queues it along with the bytes read so
    // far (and `decodeEscape` adds the `ESC`): a wake between the coordinates re-parses the whole report next time
    val button = requeuingOnWake('['.toInt, 'M'.toInt)(nextInSequence())
    if button < 0 then None
    else
      val column = requeuingOnWake('['.toInt, 'M'.toInt, button)(nextInSequence())
      if column < 0 then None
      else
        val row = requeuingOnWake('['.toInt, 'M'.toInt, button, column)(nextInSequence())
        if row < 0 then None else MouseReports.x10(button, column, row)

  /** xterm modifier parameter: `code - 1` is a bitmask of shift/alt/ctrl.
    *
    * kitty extends it with super (8), hyper (16) and meta (32), which have no [[KeyModifiers]] counterpart, and with
    * caps-lock (64) and num-lock (128), which are lock *states* rather than held modifiers and carry no meaning for a
    * binding. A key held with a modifier glyphora cannot represent is dropped, never delivered bare: Super+Q arriving
    * as a plain `q` fires the quit binding.
    */
  private def modifiersFromCode(code: Int): Option[KeyModifiers] =
    if code < 1 || code > 256 then None
    else
      val bits = code - 1
      if (bits & UnrepresentableModifiers) != 0 then None else Some(modifiersFromBits(bits))

  private def key(code: KeyCode, modifiers: KeyModifiers = KeyModifiers.None): Option[Event] =
    Some(Event.Key(KeyEvent(code, modifiers)))

  /** The character an event starts with: a pending one when there is one, else a read bounded by the caller's timeout.
    */
  private def next(timeoutMillis: Long): Int =
    if pending.nonEmpty then pending.removeHead() else read(timeoutMillis)

  /** The next character *inside* a sequence: a pending one when there is one, else a read that waits out the escape
    * window — or what is left of it, when a wake cut this same read short a moment ago ([[carriedDeadline]]).
    *
    * Once that budget is spent it answers [[ReadExpired]] without reading at all, which is what lets a lone `ESC` be
    * reported however often the wakes come. A wake that lands here records the deadline for the resumed read before the
    * interrupt unwinds; the budget is rounded up to whole milliseconds so a resumption never asks for zero.
    */
  private def nextInSequence(): Int =
    if pending.nonEmpty then pending.removeHead()
    else
      val deadline  = carriedDeadline.getOrElse(nanoTime() + escapeTimeoutMillis * NanosPerMilli)
      carriedDeadline = None
      val nanosLeft = deadline - nanoTime()
      if nanosLeft <= 0 then ReadExpired
      else
        try read((nanosLeft + NanosPerMilli - 1) / NanosPerMilli)
        catch
          case wake: InterruptedIOException =>
            carriedDeadline = Some(deadline)
            throw wake

  /** Runs `body`; if a wake interrupts a read inside it, hands `consumed` — this layer's share of the sequence's prefix
    * — back to the front of [[pending]] before letting the interrupt unwind to [[decodeOnce]].
    *
    * Layers nest: the innermost reader re-queues its own bytes first, and each enclosing layer puts its bytes in front
    * of them, so the prefix comes back in wire order — `decodeEscape` contributes the `ESC`, `scanCsi` the `[` and the
    * parameters, `printable` the high surrogate. A layer that instead leaves a resumable state behind (a control-string
    * skip, an overrun scan) swallows the interrupt itself and never reaches here.
    */
  private def requeuingOnWake[A](consumed: Int*)(body: => A): A =
    try body
    catch
      case wake: InterruptedIOException =>
        requeue(consumed)
        throw wake

  /** Whether the decoder still holds something the next [[decode]] will act on without a new character arriving: a
    * pending character, a control-string skip or an overrun scan in progress, or an escape window a wake cut short.
    *
    * A caller that drives the decoder from a finite script — [[HeadlessBackend.postInput]] — cannot tell from its own
    * script iterator whether the decoder is done: a CSI torn off by a fresh `ESC` hands that `ESC` back, so the last
    * character of the script can still be inside the decoder after the iterator has run dry. It decides from this
    * alone, so every resumable state has to be visible here. A blocking reader never needs this, because it simply
    * reads again. The headless read function never throws `InterruptedIOException`, which is what makes the resumable
    * states reachable only through the JLine pump.
    */
  private[terminal] def hasPending: Boolean =
    pending.nonEmpty || controlString.nonEmpty || csiOverrun.nonEmpty || carriedDeadline.nonEmpty

  /** Puts `consumed` at the front of [[pending]], in order, to be read again before anything else. */
  private def requeue(consumed: Seq[Int]): Unit =
    if pending.length + consumed.length > PendingCapacity then
      throw IllegalStateException(
        s"InputDecoder re-queued ${pending.length + consumed.length} characters, more than any sequence can consume"
      )
    pending.prependAll(consumed)

  private def pushBack(c: Int): Unit =
    if c >= 0 then requeue(Seq(c))

private[terminal] object InputDecoder:

  /** The xterm shift/alt/ctrl bitmask (bit 0 shift, bit 1 alt, bit 2 ctrl) as a [[KeyModifiers]] set.
    *
    * Bits above those three are ignored here; a caller that must reject them — `modifiersFromCode`, because a key held
    * with a modifier glyphora cannot express must not be delivered bare — checks for them before calling.
    *
    * It lives on the companion, rather than on the decoder that reads the bits off the wire, because [[MouseReports]]
    * needs the same reading: a mouse report's modifier bits are the CSI ones shifted up by two, and one owner is what
    * keeps a Ctrl+click and a Ctrl+arrow from disagreeing about which bit is Ctrl.
    */
  private[terminal] def modifiersFromBits(bits: Int): KeyModifiers =
    var modifiers = KeyModifiers.None
    if (bits & 1) != 0 then modifiers = modifiers | KeyModifiers.Shift
    if (bits & 2) != 0 then modifiers = modifiers | KeyModifiers.Alt
    if (bits & 4) != 0 then modifiers = modifiers | KeyModifiers.Ctrl
    modifiers

  /** How long to wait for the rest of an escape sequence — and therefore how long a lone `ESC` takes to report. */
  val DefaultEscapeTimeoutMillis: Long = 50L

  /** Maximum rows/columns accepted from an in-band resize report (`CSI 48 ; rows ; cols t`), matching `Console`'s
    * `COLUMNS`/`LINES` ceiling so a crafted stdin sequence cannot trigger gigabyte frame allocations.
    */
  private[terminal] val MaxWindowDimension: Int = 10_000

  /** Maximum pixel width/height accepted from XTWINOPS 14 or mode 2048 pixel reports. */
  private[terminal] val MaxPixelDimension: Int = 100_000

  /** How a CSI sequence ended, as read off the wire by `InputDecoder.scanCsi`.
    *
    * Purely a description of the bytes: what a completed sequence *means* is decided afterwards, by `decodeCsiFinal`.
    */
  private enum CsiScan:

    /** A final byte in 0x40-0x7E arrived; `params` is everything between the introducer and it. */
    case Complete(params: String, finalByte: Int)

    /** The read timed out before the final byte: the sequence never finished arriving and is dropped. */
    case Torn

    /** The sequence outgrew its size budget, so its parameters are incomplete and the whole sequence is dropped. */
    case Overrun(prefix: String, finalByte: Option[Int])

  /** What the read function returns when the input stream has reached end of file.
    *
    * The value is JLine's: `NonBlockingReader.EOF`. Its sibling `READ_EXPIRED` is `-2`, and everything in the decoder
    * that merely asks "did a character arrive?" mid-sequence still tests `< 0`, because a sequence torn off by end of
    * file is torn exactly as one torn off by a timeout is. Only the *first* read of an event distinguishes them.
    */
  private[terminal] val EndOfStream = -1

  /** What the read function returns when the wait elapsed and no character arrived — JLine's `READ_EXPIRED`.
    *
    * This is the sentinel a *scripted* reader wants once its script runs dry: it means "nothing right now", which is
    * what a quiet terminal reports, whereas [[EndOfStream]] means the stream is gone for good and makes the decoder
    * answer `Event.EndOfInput`. A test harness that hands back `EndOfStream` instead is telling the decoder the
    * terminal died, and will be told so on every subsequent call.
    */
  private[terminal] val ReadExpired = -2

  private val Bel                = 7
  private val Esc                = 0x1b
  private val PasteTimeoutMillis = 200L
  private val PasteStart         = 200
  private val MaxParamLength     = 64

  /** The kitty keyboard protocol's event-type sub-parameter values. Only the release is acted on: a repeat is reported
    * as an ordinary press, which is what every legacy terminal already produces for a held key.
    */
  private val KittyPress   = 1
  private val KittyRelease = 3

  /** How many consecutive empty reads — [[PasteTimeoutMillis]] apiece — a paste waits through before yielding its
    * retained prefix and continuing in discard-only mode.
    *
    * It bounds only a sender that has gone *silent*: the count resets on every character that arrives, so a slow paste
    * that keeps trickling is never abandoned, however long it takes in total. After yielding, each subsequent batch has
    * a fresh stall budget; silence never restores ordinary key decoding without a terminator.
    */
  private val PasteStallLimit = 10

  /** How many bytes one CSI sequence may consume before it is abandoned outright. Only reachable once the parameter
    * budget has already overflowed, and far past anything a real terminal emits.
    */
  private val MaxSequenceLength = 4096

  /** The same bound for a control string, whose payload (a colour, a title, a graphics acknowledgement) is short. */
  private val MaxControlStringLength = 4096

  /** How much of a control string's payload is kept for the probe to read. An OSC 11 reply is under thirty characters;
    * the rest of the string is still consumed, only not remembered.
    */
  private val MaxCapturedControlString = 128

  /** The most characters the pending buffer may hold: the longest prefix a wake can re-queue is `[` plus
    * [[MaxParamLength]] parameter characters behind the `ESC`, and the pushback of a single torn-off `ESC` on top of
    * that. Anything past it is a defect in this class, so the bound is enforced with a throw rather than a drop.
    */
  private val PendingCapacity = MaxParamLength + 8

  /** How many events may wait in the deferred queue before the oldest start being dropped. See
    * [[ReplyCapture.DeferredQueueLimit]].
    */
  private[terminal] val DeferredQueueLimit: Int = ReplyCapture.DeferredQueueLimit

  /** The largest xterm modifier parameter: `1 + shift|alt|ctrl|meta`. Used only to tell a modified F3 from a
    * cursor-position report, which are otherwise the same shape.
    */
  private val MaxModifierCode = 16

  /** Nanoseconds in a millisecond, for the deadline arithmetic in `awaitReply`. A named constant so the two places that
    * convert cannot disagree by a factor of a thousand — which reads as a query that returns instantly or one that
    * hangs, and neither points at the arithmetic.
    */
  private val NanosPerMilli = 1000000L

  /** The largest millisecond wait that still converts to nanoseconds inside a `Long`. A finite timeout at or above it
    * is treated as "wait until the reply arrives" — the same as `Duration.Inf` — rather than multiplied into a negative
    * deadline.
    */
  private val MaxWaitMillis = Long.MaxValue / NanosPerMilli

  /** How long one read of an unbounded wait blocks for before looping. Long enough that waiting costs nothing, short
    * enough that a thread parked here is not parked in a way a debugger cannot make sense of.
    */
  private val UnboundedPollMillis = 1000L

  /** kitty's super, hyper and meta bits, none of which [[KeyModifiers]] can express. */
  private val UnrepresentableModifiers = 8 | 16 | 32

  /** The leading parameter of the XTWINOPS reply that carries the text area's pixel size (`CSI 4 ; h ; w t`). */
  private val TextAreaReport = 4

  /** The leading parameter of a mode 2048 in-band resize report (`CSI 48 ; rows ; columns ; h ; w t`). */
  private val InBandResizeReport = 48
