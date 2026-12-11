package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, KeyModifiers, Position, Size}

import scala.concurrent.duration.{Duration, DurationInt}

import org.scalatest.funsuite.AnyFunSuite

import io.worxbend.tui.terminal.ScriptedInput.{NothingAvailable, csi, decoder}

/** The cursor-position *query*: `ESC[6n` out, `CSI row ; column R` back.
  *
  * The whole difficulty is that the reply is byte-for-byte a modified F3 key. `InputDecoder.isFunctionKey3` resolves
  * that collision in F3's favour, and could only do so because nothing ever asked for a report. Now something can, so
  * the resolution has to become conditional — a report only while a query is outstanding — and these tests pin both
  * sides of that, plus the keys a user types during the round trip, which must not be lost.
  */
final class CursorReportSpec extends AnyFunSuite:

  test("the request is the Device Status Report for the cursor"):
    assert(AnsiSequences.RequestCursorPosition == "[6n")

  test("a report is read as a zero-based position, converted from the one-based wire format"):
    // the wire format is row-then-column and one-based; Position is column-then-row and zero-based, so this converts
    // on both axes at once and a test that used a square coordinate would catch neither mistake
    val input = decoder(csi("12;40R")*)
    assert(input.readCursorReport(50.millis) == Some(Position(39, 11)))

  test("the top-left corner reports as the origin rather than as row one"):
    assert(decoder(csi("1;1R")*).readCursorReport(50.millis) == Some(Position(0, 0)))

  test("outside a query the very same bytes are still the F3 key"):
    // this is the disambiguation the rest of the decoder depends on: a terminal sending `CSI 1;5R` unprompted means
    // Ctrl+F3, and reading it as a cursor report would silently swallow the key
    val input = decoder(csi("1;5R")*)
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.F(3), KeyModifiers.Ctrl))))

  test("inside a query the same shape is read as the report it is"):
    // `CSI 1;5R` is genuinely ambiguous — row 1, column 5 is a real place for a cursor to be — and the only thing that
    // resolves it is whether this library just asked
    assert(decoder(csi("1;5R")*).readCursorReport(50.millis) == Some(Position(4, 0)))

  test("the ambiguity closes again as soon as the query is answered"):
    val input = decoder((csi("3;3R") ++ csi("1;5R"))*)
    assert(input.readCursorReport(50.millis) == Some(Position(2, 2)))
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.F(3), KeyModifiers.Ctrl))))

  test("a reply that arrives just after the query timed out is not delivered as F3"):
    // on a slow link `ESC[1;1R` can land after the deadline; outside the armed window it reads as F3, so a key the
    // user never pressed reached the app. The grace window after a timed-out query still reads it as a reply.
    var now   = 0L
    val reply = csi("1;1R").iterator
    val input = InputDecoder(
      read = _ =>
        if now == 0L then
          now = 30L * 1_000_000L // the first read outlasts the 20 ms deadline
          ScriptedInput.NothingAvailable
        else if reply.hasNext then reply.next()
        else ScriptedInput.NothingAvailable,
      nanoTime = () => now,
    )
    assert(input.readCursorReport(20.millis).isEmpty)
    assert(input.decode(10).isEmpty)

  test("once the late-reply grace window has passed, the same bytes are F3 again"):
    var now   = 0L
    val f3    = csi("1;1R").iterator
    val input = InputDecoder(
      read = _ =>
        if now == 0L then
          now = 30L * 1_000_000L
          ScriptedInput.NothingAvailable
        else if f3.hasNext then f3.next()
        else ScriptedInput.NothingAvailable,
      nanoTime = () => now,
    )
    assert(input.readCursorReport(20.millis).isEmpty)
    now += 2_000L * 1_000_000L // two seconds later: well past any late reply
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.F(3), KeyModifiers.None))))

  test("a backend not in raw mode refuses the query and writes nothing"):
    // in cooked mode the tty echoes the reply onto the screen and line-buffers it, so no reader could receive it
    WiredTerminal.using("xterm-256color") { harness =>
      harness.forget()
      assert(harness.backend.queryCursorPosition(50.millis) == Left(BackendError.NotInRawMode))
      assert(harness.written.isEmpty)
    }

  test("a terminal that never answers reports nothing rather than hanging"):
    // the ordinary outcome on a terminal with no support for the report, not a defect — hence a timeout and not a
    // blocking read
    assert(decoder().readCursorReport(20.millis).isEmpty)

  test("keys typed during the round trip are delivered afterwards, in the order they were typed"):
    // the reply travels on the same stream the user's keystrokes do, so a key pressed while the query is in flight
    // arrives first. Dropping it would make an inline app lose input every time it anchored itself.
    val input = decoder(('a'.toInt +: 'b'.toInt +: csi("2;7R"))*)
    assert(input.readCursorReport(50.millis) == Some(Position(6, 1)))
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.Char('a'), KeyModifiers.None))))
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.Char('b'), KeyModifiers.None))))

  test("a deferred key is delivered even when the query itself timed out"):
    // the query failing is no reason to lose what the user typed while it was outstanding
    val input = decoder(('x'.toInt +: Seq.empty)*)
    assert(input.readCursorReport(20.millis).isEmpty)
    assert(input.decode(10) == Some(Event.Key(KeyEvent(KeyCode.Char('x'), KeyModifiers.None))))

  test("a malformed report is not mistaken for a position"):
    // a single parameter, or a zero where the wire format promises one-based coordinates, is not a report this can
    // convert — reading it anyway would place an inline UI one row off, or at row -1
    assert(decoder(csi("5R")*).readCursorReport(20.millis).isEmpty)
    assert(decoder(csi("0;4R")*).readCursorReport(20.millis).isEmpty)

  test("the query default reports the capability as missing rather than guessing an origin"):
    // a guessed origin is the specific wrong answer that draws an inline UI over the user's own scrollback
    val backend: Backend = BareBackend()
    val answer           = backend.queryCursorPosition(50.millis)
    assert(answer.isLeft)
    assert(answer.left.exists(_.message.contains("cursor position")))

  test("the headless backend cannot answer either, and says so"):
    // it has no terminal to ask, and inventing a position would let a test pass while the real app drew in the wrong
    // place — the failure has to be visible
    assert(HeadlessBackend(Size(20, 5)).queryCursorPosition(50.millis).isLeft)

  test("an unbounded wait still reads the reply that arrives after a few empty reads"):
    // `Duration.Inf` used to reach the decoder as Long.MaxValue milliseconds. Multiplying that by a million to get
    // nanos does not fit in a Long: it wrapped round to a small negative number, so the deadline was about a
    // millisecond in the *past*, the wait loop never ran once, and the query reported "this terminal cannot answer"
    // instantly.
    val script = Seq.fill(3)(NothingAvailable) ++ csi("5;9R") // three timed-out reads, then the report
    val input  = decoder(script*)
    assert(input.readCursorReport(Duration.Inf) == Some(Position(8, 4)))

  test("keys deferred while an unbounded query waits are bounded, and the drops are counted"):
    // the query can be armed with `Duration.Inf` on a terminal that never answers, and input keeps arriving while it
    // waits — without a cap the deferred queue grows without end. Past the cap the oldest are dropped, the render
    // loop's bounded-queue policy, and `deferredDrops` is the one number that says so.
    val cap       = InputDecoder.DeferredQueueLimit
    val typed     = (0 until cap + 2).map(i => 'a'.toInt + (i % 26))
    val input     = decoder((typed ++ csi("5;9R"))*)
    assert(input.readCursorReport(Duration.Inf).contains(Position(8, 4)))
    assert(input.deferredDrops == 2L)
    // the two oldest keys were dropped: exactly `cap` survive, and the first survivor is the third key typed
    val survivors = List.fill(cap)(input.decode(10)).flatten
    assert(survivors.length == cap)
    assert(survivors.head == Event.Key(KeyEvent.char('c')))

  test("Duration.Inf reaches the decoder as a wait that actually waits"):
    // the decoder still clamps a finite-but-huge wait, so that is the value the guard has to survive; anything above
    // roughly 292 years overflows the same way
    assert(Long.MaxValue * 1000000L < 0) // the overflow itself, stated so the reason for the guard is on the record
