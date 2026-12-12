package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, Size}

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal
import org.jline.utils.NonBlockingReader
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.duration.DurationInt

import io.worxbend.tui.terminal.ScriptedInput.{csi, decoder}

final class WindowSizeSpec extends AnyFunSuite:

  // ------------------------------------------------------------------ the value

  test("a reported window divides into a cell size and an aspect ratio"):
    val window = WindowSize(Size(80, 24), Some(Size(800, 480)))
    assert(window.cellPixels.contains(Size(10, 20)))
    assert(window.cellAspectRatio.contains(2.0))

  test("nothing is derived when the terminal reported no pixels at all"):
    val window = WindowSize(Size(80, 24), None)
    assert(window.cellPixels.isEmpty)
    assert(window.cellAspectRatio.isEmpty)

  /** Every one of these would divide by zero or produce a meaningless cell. `None` means "assume a cell shape", and
    * that is the only honest answer for all of them.
    */
  test("a degenerate report yields no cell geometry rather than a fabricated one"):
    assert(WindowSize(Size(80, 24), Some(Size(0, 0))).cellPixels.isEmpty)
    assert(WindowSize(Size(80, 24), Some(Size(800, 0))).cellPixels.isEmpty)
    assert(WindowSize(Size(80, 24), Some(Size(0, 480))).cellPixels.isEmpty)
    assert(WindowSize(Size(0, 0), Some(Size(800, 480))).cellPixels.isEmpty)
    assert(WindowSize(Size(0, 24), Some(Size(800, 480))).cellAspectRatio.isEmpty)

  /** A window narrower than its own cell grid rounds a cell down to zero columns, and a ratio over a zero width is an
    * infinity. Reporting `None` keeps callers from ever seeing one.
    */
  test("a window too small for one whole cell reports no aspect ratio"):
    assert(WindowSize(Size(80, 24), Some(Size(40, 480))).cellPixels.contains(Size(0, 20)))
    assert(WindowSize(Size(80, 24), Some(Size(40, 480))).cellAspectRatio.isEmpty)

  /** The mirror case: a window shorter than its own cell grid rounds a cell down to zero rows, and a ratio of `0.0`
    * would be a made-up cell shape that sends any caller dividing by it to infinity.
    */
  test("a window too short for one whole cell reports no aspect ratio"):
    assert(WindowSize(Size(80, 24), Some(Size(800, 10))).cellPixels.contains(Size(10, 0)))
    assert(WindowSize(Size(80, 24), Some(Size(800, 10))).cellAspectRatio.isEmpty)

  // ------------------------------------------------------------------ the default

  /** A backend written before `windowSize` existed: it overrides only what the trait leaves abstract. Building one here
    * is the compile-time half of the non-breaking promise — if `windowSize` ever became abstract, this stops compiling.
    */
  private def onlySize(reported: Either[BackendError, Size]): Backend = BareBackend(reported)

  test("a backend that implements only size reports cells and no pixels"):
    assert(onlySize(Right(Size(100, 40))).windowSize == Right(WindowSize(Size(100, 40), None)))

  test("a failing size makes windowSize fail the same way rather than reporting a guess"):
    assert(onlySize(Left(BackendError.NotInRawMode)).windowSize == Left(BackendError.NotInRawMode))

  // ------------------------------------------------------------------ the headless seam

  test("a headless backend reports whatever pixel size a test states, and none by default"):
    val backend = HeadlessBackend(Size(80, 24))
    assert(backend.windowSize == Right(WindowSize(Size(80, 24), None)))
    backend.pixelsTo(Some(Size(800, 480)))
    assert(backend.windowSize.map(_.cellAspectRatio) == Right(Some(2.0)))
    backend.pixelsTo(None)
    assert(backend.windowSize.map(_.cellPixels) == Right(None))

  test("a headless resize keeps the pixel size the test set, so the two seams stay independent"):
    val backend = HeadlessBackend(Size(80, 24))
    backend.pixelsTo(Some(Size(800, 480)))
    backend.resizeTo(Size(40, 24))
    assert(backend.windowSize == Right(WindowSize(Size(40, 24), Some(Size(800, 480)))))

  /** The fake has to fail where the trait default and the JLine backend fail, or a caller's windowSize error path is
    * unreachable through a `Pilot`. The arming is consumed once, as it is for `size`.
    */
  test("a headless backend armed to fail its size fails windowSize once, then recovers"):
    val backend = HeadlessBackend(Size(80, 24))
    backend.failNext(HeadlessBackend.Op.Size, BackendError.NotInRawMode)
    assert(backend.windowSize == Left(BackendError.NotInRawMode))
    assert(backend.windowSize == Right(WindowSize(Size(80, 24), None)))

  // ------------------------------------------------------------------ the reply

  test("a text-area report is captured and never surfaces as a keypress"):
    val input = decoder(csi("4;480;800t")*)
    assert(input.readTextAreaSize(10.millis).contains(Size(800, 480)))

  test("the reply's height-then-width wire order is swapped exactly once"):
    val input = decoder(csi("4;1080;1920t")*)
    assert(input.readTextAreaSize(10.millis).contains(Size(1920, 1080)))

  test("a report that arrives unasked is still dropped rather than dispatched as a key"):
    assert(decoder(csi("4;480;800t")*).decode(10).isEmpty)

  /** `CSI 8 ; rows ; cols t` is the *character* size report and `CSI 9 ; …` the screen size. Reading either as pixels
    * would hand a caller a cell geometry off by an order of magnitude.
    */
  test("a different XTWINOPS answer is dropped instead of being read as pixels"):
    assert(decoder(csi("8;24;80t")*).readTextAreaSize(10.millis).isEmpty)
    assert(decoder(csi("9;1080;1920t")*).readTextAreaSize(10.millis).isEmpty)
    assert(decoder(csi("t")*).readTextAreaSize(10.millis).isEmpty)

  test("a truncated report yields nothing and leaves the decoder usable"):
    val input = decoder((csi("4;480") ++ Seq('q'.toInt))*)
    assert(input.readTextAreaSize(10.millis).isEmpty)

  /** The ordering guarantee both reply round trips make: a key typed while the query is in flight is queued, not
    * dropped, and comes back out in the order it was typed.
    */
  test("keys typed while the query is in flight are delivered afterwards, in order"):
    val input = decoder((Seq('a'.toInt, 'b'.toInt) ++ csi("4;480;800t"))*)
    assert(input.readTextAreaSize(50.millis).contains(Size(800, 480)))
    assert(input.decode(10).contains(Event.Key(KeyEvent.char('a'))))
    assert(input.decode(10).contains(Event.Key(KeyEvent.char('b'))))

  test("a terminal that never answers times out rather than blocking forever"):
    assert(decoder().readTextAreaSize(5.millis).isEmpty)

  /** F3 and a cursor report collide on their contents; a text-area report does not collide with anything, so it must
    * not disturb the sequences around it.
    */
  test("capturing a report leaves the following key intact"):
    val input = decoder((csi("4;480;800t") ++ csi("A"))*)
    assert(input.readTextAreaSize(10.millis).contains(Size(800, 480)))
    assert(input.decode(10).contains(Event.Key(KeyEvent.of(KeyCode.Up))))

  test("a non-pause wake during windowSize does not abort the pixel query or cache None"):
    val sink        = ByteArrayOutputStream()
    val wokeOnce    = AtomicBoolean(false)
    val onFirstRead = AtomicReference[() => Unit](() => ())
    val terminal    = new LineDisciplineTerminal(
      "glyphora-window-wake",
      "xterm-256color",
      sink,
      UTF_8,
      Terminal.SignalHandler.SIG_IGN,
    ):
      private val baseReader                   = super.reader()
      private val hooked                       = new NonBlockingReader:
        override protected def read(timeout: Long, isPeek: Boolean): Int                     =
          if !wokeOnce.getAndSet(true) then onFirstRead.get()()
          if isPeek then baseReader.peek(timeout) else baseReader.read(timeout)
        override def readBuffered(cbuf: Array[Char], off: Int, len: Int, timeout: Long): Int =
          baseReader.readBuffered(cbuf, off, len, timeout)
        override def shutdown(): Unit                                                        = baseReader.shutdown()
        override def close(): Unit                                                           = baseReader.close()
      override def reader(): NonBlockingReader = hooked

    val backend = JLine3Backend.wrapping(
      terminal,
      ColorDepth.TrueColor,
      knownCapabilities = Some(TerminalCapabilities.unknown),
    )
    try
      assert(backend.enableRawMode().isRight)
      onFirstRead.set { () =>
        val waker = Thread(() => backend.wake(), "window-size-waker")
        waker.start()
        waker.join(5000)
        terminal.processInputBytes("\u001b[4;480;800t".getBytes(UTF_8))
      }
      val expectedCells = backend.size.fold(err => fail(err.toString), identity)
      val first         = backend.windowSize
      assert(first == Right(WindowSize(expectedCells, Some(Size(800, 480)))))
      sink.reset()
      val second        = backend.windowSize
      assert(second == Right(WindowSize(expectedCells, Some(Size(800, 480)))))
      assert(!sink.toString(UTF_8).contains(AnsiSequences.RequestTextAreaPixels))
      assert(backend.readEvent(5.seconds) == Right(None))
    finally
      val _ = backend.close()
