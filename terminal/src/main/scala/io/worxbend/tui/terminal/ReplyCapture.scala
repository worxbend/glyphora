package io.worxbend.tui.terminal

import io.worxbend.tui.core.{ColorScheme, Event, Position, Size}

import scala.collection.mutable

/** The reader half of the reply round trips: what the terminal has answered to the queries [[ReplyQueries]] wrote, and
  * the user's events that arrived while an answer was awaited.
  *
  * Split out of [[InputDecoder]] so the decoder owns one job — turning bytes into events — and this owns the other —
  * correlating a reply with the query outstanding when it arrived. The decoder recognises a reply on the wire and hands
  * its numbers here; this decides what the reply means given which query is waiting, and keeps the answer until the
  * round trip collects it.
  *
  * Render-thread-confined, like the decoder that owns it: exactly one instance per decoder, touched only by the thread
  * that decodes. `nanoTime` is the decoder's own monotonic clock, so the late-reply window is measured on the same
  * clock as the deadline it extends.
  */
private[terminal] final class ReplyCapture(nanoTime: () => Long):

  import ReplyCapture.*

  /** Events decoded while a reply round trip was waiting for its reply, waiting their turn.
    *
    * A cursor-position query is a round trip: the reply travels back on the same stream the user's keystrokes do, and a
    * key pressed while it is in flight arrives first. Dropping those keys would make an inline app lose input every
    * time it anchored itself, so they are held here and handed to the next decode in the order they arrived.
    *
    * Bounded: a query can be armed with `Duration.Inf` and on a terminal that never answers it waits forever, so input
    * that keeps arriving in the meantime must not grow this queue without limit. Past [[DeferredQueueLimit]] the
    * *oldest* is dropped, and [[deferredDrops]] counts how many were: the same bounded-queue policy the runtime's
    * render loop documents for work nobody is draining.
    */
  private val deferred = mutable.Queue.empty[Event]

  /** How many events have been dropped because [[deferred]] was full, since this capture was constructed. */
  private var deferredDropped = 0L

  /** Whether a `CSI … R` currently means a cursor-position report rather than the F3 key. */
  private var awaitingCursorReport = false

  /** When the grace window after a timed-out cursor query closes, or `None` when no such window is open.
    *
    * A query that times out is often answered anyway, a moment later — a slow SSH hop, a busy multiplexer. Without the
    * window that late `CSI 1 ; column R` is read as F3 (see [[InputDecoder]]'s `isFunctionKey3`), a key the user never
    * pressed. For [[LateCursorReportGraceNanos]] after the timeout a `CSI … R` is still read, and dropped, as a reply.
    */
  private var lateCursorReportDeadline: Option[Long] = None

  /** Where the awaited cursor report said the cursor was, once one arrives. */
  private var reportedCursor: Option[Position] = None

  /** What the terminal has said about itself so far during a capability probe, and whether the DA1 fence that ends the
    * probe has arrived.
    *
    * Only meaningful during a probe. Outside one a private-parameter reply is still dropped, unread — a stray
    * device-attributes answer that arrives mid-session must not rewrite what was established at start-up.
    */
  private var probing           = false
  private var probed            = TerminalCapabilities.unknown
  private var probeFenceReached = false

  /** How large the terminal said its text area was in pixels, once a `CSI 4 ; h ; w t` reply arrives.
    *
    * No companion flag, unlike [[awaitingCursorReport]]: a `t` final byte encodes no key, so this reply is unambiguous
    * whether or not a query is outstanding and can be recognised at any moment.
    */
  private var reportedTextArea: Option[Size] = None

  /** The pixel fields of the last mode 2048 in-band resize report, until [[takeInBandPixels]] collects them. A report
    * whose pixel fields are absent or zero leaves this unset: it measured nothing, and the pixel query stays the
    * source.
    */
  private var inBandPixels: Option[Size] = None

  /** The count a test can assert on: a queue that silently drops work needs one number that says it did. */
  def deferredDrops: Long = deferredDropped

  /** The oldest deferred event, removed from the queue, or `None` when nothing is waiting. */
  def takeDeferred(): Option[Event] =
    Option.when(deferred.nonEmpty)(deferred.dequeue())

  /** Queues `event` for a later decode, dropping the oldest deferred event once the queue is full.
    *
    * The oldest rather than the newest, for the reason the render loop gives for the same choice: the events describe
    * arriving state, and if only some can be kept, the most recent ones are the ones worth keeping. The drop is counted
    * in [[deferredDrops]] rather than swallowed.
    */
  def defer(event: Event): Unit =
    if deferred.length >= DeferredQueueLimit then
      val _ = deferred.dequeue()
      deferredDropped += 1
    deferred.enqueue(event)

  /** Whether a `CSI row ; column R` is a cursor report and not F3: a query is outstanding, or one timed out within the
    * last [[LateCursorReportGraceNanos]] and its answer may still be on the way.
    */
  def isAwaitingCursorReport: Boolean =
    awaitingCursorReport || lateCursorReportDeadline.exists(deadline => nanoTime() - deadline < 0)

  /** Arms the cursor-position round trip: forgets any earlier report and reads `CSI … R` as the answer. */
  def armCursorReport(): Unit =
    awaitingCursorReport = true
    reportedCursor = None
    lateCursorReportDeadline = None

  /** Ends the cursor-position round trip. Answered, `CSI … R` is the F3 key again at once; unanswered, it stays a reply
    * for the grace window, so the answer that arrives late is dropped instead of delivered as F3.
    */
  def disarmCursorReport(): Unit =
    awaitingCursorReport = false
    if reportedCursor.isEmpty then lateCursorReportDeadline = Some(nanoTime() + LateCursorReportGraceNanos)

  /** The cursor position the armed round trip received, or `None` while none has arrived. */
  def cursorReport: Option[Position] = reportedCursor

  /** Arms the text-area round trip by forgetting any earlier answer. */
  def armTextAreaReport(): Unit = reportedTextArea = None

  /** The text-area size in pixels the terminal reported, or `None` while none has arrived. */
  def textAreaReport: Option[Size] = reportedTextArea

  /** Whether a capability probe is listening, so replies are folded into it rather than dropped. */
  def isProbing: Boolean = probing

  /** Starts a capability probe from [[TerminalCapabilities.unknown]]. */
  def armProbe(): Unit =
    probing = true
    probed = TerminalCapabilities.unknown
    probeFenceReached = false

  /** Stops the probe listening; later replies are dropped again. */
  def disarmProbe(): Unit = probing = false

  /** What the probe has learned so far. */
  def probeResult: TerminalCapabilities = probed

  /** Whether the DA1 fence has arrived, so every reply the probe was going to get is in. */
  def isProbeFenceReached: Boolean = probeFenceReached

  /** The pixel size the last in-band resize report carried, once — the backend folds it into its pixel cache right
    * after the read that decoded the report.
    */
  def takeInBandPixels(): Option[Size] =
    val taken = inBandPixels
    inBandPixels = None
    taken

  /** Hands a completed control string's payload to the probe, when one is listening. Only a string that reached its
    * terminator gets here: a truncated one has no trustworthy payload and is dropped whole.
    */
  def captureControlString(payload: String): Unit =
    if probing then probed = CapabilityReplies.foldControlString(probed, payload)

  /** Folds a DA/DECRPM/kitty-query reply into the capability set being probed.
    *
    * These replies are never input and never a key. During a capability probe they are also the answers being waited
    * for, so they are read on the way past instead of only being dropped; outside a probe the reply is dropped.
    */
  def captureProbeReply(params: String, finalByte: Int): Unit =
    if probing then
      probed = CapabilityReplies.fold(probed, params, finalByte)
      if CapabilityReplies.endsProbe(finalByte) then probeFenceReached = true

  /** Folds a colour-scheme report into the probe. Called only while [[isProbing]]: outside a probe the same report is a
    * mode 2031 notification, which the decoder delivers as an event instead.
    */
  def captureColorScheme(scheme: ColorScheme): Unit =
    probed = probed.copy(reportedColorScheme = Some(scheme))

  /** Records a cursor-position report.
    *
    * The wire format is one-based row then column; [[Position]] is zero-based column then row, which is the coordinate
    * space every other part of glyphora uses. Both conversions happen here, once.
    */
  def captureCursorReport(numbers: Seq[Int]): Unit =
    lateCursorReportDeadline = None
    numbers match
      case Seq(row, column) if row >= 1 && column >= 1 => reportedCursor = Some(Position(column - 1, row - 1))
      case _                                           => ()

  /** Records the terminal's text-area size in pixels and reports no event for it — or, for a mode 2048 in-band resize
    * report, reports the resize.
    *
    * The pixel answer is deliberately not an [[Event]]: a reply to something this library asked is not something the
    * user did, and a case for it in the event ADT would put a branch no application ever writes into every exhaustive
    * `match` over `Event`. The in-band resize report *is* one, because it is the same fact `SIGWINCH` carries — the
    * window changed — arriving on the input stream instead, which is what makes it reliable over a multiplexer or an
    * SSH hop that loses the signal.
    *
    * The wire order is `4 ; height ; width` for pixels and `48 ; rows ; columns ; height-px ; width-px` for a resize,
    * rows first in both; [[Size]] is width first. The swap happens here, once. A reply with a different leading
    * parameter is some other XTWINOPS answer and is dropped rather than misread.
    */
  def captureTextAreaReport(numbers: Seq[Int]): Option[Event] =
    numbers match
      case Seq(TextAreaReport, height, width) if height >= 0 && width >= 0            =>
        reportedTextArea = Some(Size(width, height))
        None
      case InBandResizeReport +: rows +: columns +: pixels if rows > 0 && columns > 0 =>
        inBandPixels = pixels match
          case height +: width +: _ if height > 0 && width > 0 => Some(Size(width, height))
          case _                                               => None
        Some(Event.Resize(Size(columns, rows)))
      case _                                                                          => None

private[terminal] object ReplyCapture:

  /** How many events may wait in the deferred queue before the oldest start being dropped.
    *
    * The render loop's bounded queues use the same number for the same reason. A reply round trip that waits on a
    * silent terminal — a `Duration.Inf` cursor query is documented as legal — defers every key typed while it waits;
    * without a cap, an unattended terminal with something still writing to it grows the queue without end. A quarter
    * thousand is far past anything a real round trip defers: the queries that use the queue otherwise time out within a
    * tenth of a second.
    */
  val DeferredQueueLimit: Int = 256

  /** How long after a cursor query times out a `CSI … R` is still read as its late answer: one second. Long enough for
    * a slow link to deliver the reply, short enough that a real F3 pressed afterwards is a key again.
    */
  private val LateCursorReportGraceNanos = 1_000_000_000L

  /** The leading parameter of the XTWINOPS reply that carries the text area's pixel size (`CSI 4 ; h ; w t`). Every
    * other leading value is a different XTWINOPS answer — `8` is the size in characters, `9` the screen size — and is
    * dropped rather than misread as pixels.
    */
  private val TextAreaReport = 4

  /** The leading parameter of a mode 2048 in-band resize report (`CSI 48 ; rows ; columns ; h ; w t`). */
  private val InBandResizeReport = 48
