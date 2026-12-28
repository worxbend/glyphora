package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Event, GlyphSupport, KeyCode, KeyEvent, KeyModifiers, Rect, Size, Style}

import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PipedInputStream, PipedOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

final class StreamBackendSpec extends AnyFunSuite:

  test("usesProcessStdio is false and glyph/color overrides apply without touching globals"):
    val in      = ByteArrayInputStream(Array.emptyByteArray)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(
      in,
      out,
      Size(80, 24),
      env = Map("TERM" -> "xterm-256color"),
      colorDepth = Some(ColorDepth.Ansi16),
      glyphs = Some(GlyphSupport.BoxDrawing),
    )
    assert(!backend.usesProcessStdio)
    assert(backend.glyphSupport == GlyphSupport.BoxDrawing)
    assert(backend.size == Right(Size(80, 24)))
    assert(backend.close() == Right(()))

  test("decodes ASCII, control, CSI arrows, UTF-8 CJK/emoji, and EOF over piped streams"):
    val pipeOut = PipedOutputStream()
    val pipeIn  = PipedInputStream(pipeOut, 4096)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(pipeIn, out, Size(40, 10))
    try
      val payload = "a\u0003\u001b[A漢😀"
      pipeOut.write(payload.getBytes(UTF_8))
      pipeOut.flush()
      pipeOut.close()

      assert(backend.readEvent(1.second) == Right(Some(Event.Key(KeyEvent(KeyCode.Char('a'), KeyModifiers.None)))))
      assert(backend.readEvent(1.second) == Right(Some(Event.Key(KeyEvent(KeyCode.Char('c'), KeyModifiers.Ctrl)))))
      assert(backend.readEvent(1.second) == Right(Some(Event.Key(KeyEvent(KeyCode.Up, KeyModifiers.None)))))
      assert(
        backend.readEvent(1.second) == Right(Some(Event.Key(KeyEvent(KeyCode.Char('漢'.toInt), KeyModifiers.None))))
      )
      assert(
        backend.readEvent(1.second) == Right(
          Some(Event.Key(KeyEvent(KeyCode.Char("😀".codePointAt(0)), KeyModifiers.None)))
        )
      )
      assert(backend.readEvent(1.second) == Right(Some(Event.EndOfInput)))
    finally
      val _ = backend.close()

  test("draw emits ANSI diff only for changed cells and clears when shrinking"):
    val in      = ByteArrayInputStream(Array.emptyByteArray)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(in, out, Size(10, 3), colorDepth = Some(ColorDepth.TrueColor))
    try
      assert(backend.enterAlternateScreen().isRight)
      out.reset()
      val first      = Buffer(Rect(0, 0, 10, 3))
      first.setString(0, 0, "hello", Style.Default)
      assert(backend.draw(first).isRight)
      val firstBytes = out.toString(UTF_8)
      assert(firstBytes.contains("hello"))
      out.reset()

      // Identical frame emits nothing.
      assert(backend.draw(first).isRight)
      assert(out.size() == 0)

      // Single changed cell emits diff containing only the update.
      val second    = first.snapshot
      second.setString(4, 0, "!", Style.Default)
      assert(backend.draw(second).isRight)
      val diffBytes = out.toString(UTF_8)
      assert(diffBytes.contains("!"))
      assert(!diffBytes.contains("hell"))
      out.reset()

      // Narrowing forces screen clear.
      val shrunk      = Buffer(Rect(0, 0, 6, 3))
      shrunk.setString(0, 0, "hi", Style.Default)
      assert(backend.draw(shrunk).isRight)
      val shrunkBytes = out.toString(UTF_8)
      assert(shrunkBytes.contains("hi"))
      assert(shrunkBytes.contains("\u001b[2J") || shrunkBytes.contains("\u001b[0J"))
    finally
      val _ = backend.close()

  test("postResize updates size, coalesces resizes, and wakes blocked reader"):
    val pipeOut                                               = PipedOutputStream()
    val pipeIn                                                = PipedInputStream(pipeOut)
    val out                                                   = ByteArrayOutputStream()
    val backend                                               = StreamBackend(pipeIn, out, Size(20, 10))
    val reading                                               = CountDownLatch(1)
    @volatile var result: Either[BackendError, Option[Event]] = Right(None)

    val reader = new Thread(() => {
      reading.countDown()
      result = backend.readEvent(5.seconds)
    })
    reader.start()
    try
      assert(reading.await(1, TimeUnit.SECONDS))
      Thread.sleep(25)
      backend.postResize(Size(50, 15))
      backend.postResize(Size(100, 30))
      reader.join(2000)
      assert(!reader.isAlive)
      assert(backend.size == Right(Size(100, 30)))
      assert(result == Right(Some(Event.Resize(Size(100, 30)))))
    finally
      val _ = backend.close()
      pipeOut.close()

  test("close is idempotent, interrupts waiting readEvent, and restores modes"):
    val pipeOut = PipedOutputStream()
    val pipeIn  = PipedInputStream(pipeOut)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(pipeIn, out, Size(20, 5))
    assert(backend.enterAlternateScreen().isRight)
    assert(backend.enableRawMode().isRight)
    assert(backend.hideCursor().isRight)
    assert(backend.enableMouseCapture().isRight)

    val started                                                   = CountDownLatch(1)
    @volatile var readResult: Either[BackendError, Option[Event]] = Right(None)
    val reader                                                    = new Thread(() => {
      started.countDown()
      readResult = backend.readEvent(5.seconds)
    })
    reader.start()
    assert(started.await(1, TimeUnit.SECONDS))
    Thread.sleep(25)

    assert(backend.close() == Right(()))
    assert(backend.close() == Right(()))
    reader.join(2000)
    assert(!reader.isAlive)
    assert(readResult == Right(None) || readResult == Right(Some(Event.EndOfInput)))

    val written = out.toString(UTF_8)
    assert(written.contains(AnsiSequences.LeaveAlternateScreen))
    assert(written.contains(AnsiSequences.ShowCursor))
    assert(written.contains(AnsiSequences.DisableMouseCapture))
    assert(backend.draw(Buffer(Rect(0, 0, 20, 5))).isLeft)
    pipeOut.close()

  test("unchecked InputStream failure surfaces as Left instead of hanging readEvent"):
    val failing = new java.io.InputStream:
      override def read(): Int = throw IllegalStateException("boom")
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(failing, out, Size(20, 5))
    try
      val result = backend.readEvent(1.second)
      assert(result.isLeft, s"expected Left on unchecked read failure, got $result")
    finally
      val _ = backend.close()

  test("close restores window title without spurious closed error"):
    val in      = ByteArrayInputStream(Array.emptyByteArray)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(in, out, Size(20, 5))
    assert(backend.setTitle("app") == Right(()))
    out.reset()
    assert(backend.close() == Right(()))
    assert(out.toString(UTF_8).contains(AnsiSequences.PopTitle))

  test("postResize ignores dimensions above MaxWindowDimension"):
    val in      = ByteArrayInputStream(Array.emptyByteArray)
    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(in, out, Size(20, 5))
    try
      backend.postResize(Size(InputDecoder.MaxWindowDimension + 1, 5))
      backend.postResize(Size(20, InputDecoder.MaxWindowDimension + 1))
      assert(backend.size == Right(Size(20, 5)))
      backend.postResize(Size(InputDecoder.MaxWindowDimension, InputDecoder.MaxWindowDimension))
      assert(backend.size == Right(Size(InputDecoder.MaxWindowDimension, InputDecoder.MaxWindowDimension)))
    finally
      val _ = backend.close()

  test("close interrupts reader thread blocked on full byte buffer without spinning"):
    val gate       = new java.util.concurrent.CountDownLatch(1)
    val noisyInput = new java.io.InputStream:
      @volatile private var first                                  = true
      override def read(): Int                                     =
        if first then
          first = false
          'a'.toInt
        else
          gate.await(5, TimeUnit.SECONDS)
          -1
      override def read(buf: Array[Byte], off: Int, len: Int): Int =
        if first then
          first = false
          var i = 0
          while i < len do
            buf(off + i) = 'a'.toByte
            i += 1
          len
        else
          gate.await(5, TimeUnit.SECONDS)
          -1

    val out     = ByteArrayOutputStream()
    val backend = StreamBackend(noisyInput, out, Size(20, 5))
    try
      assert(backend.readEvent(1.second).isRight)
      Thread.sleep(30)
      assert(backend.close() == Right(()))
      // Allow any remaining reader teardown to complete cleanly.
      Thread.sleep(30)
    finally
      gate.countDown()
      val _ = backend.close()

  test("readEvent does not time out prematurely for MaxWaitMillis, Duration.Inf, or Long.MaxValue nanos"):
    val cases = Seq[Duration](
      FiniteDuration(StreamBackend.MaxWaitMillis, TimeUnit.MILLISECONDS),
      Duration.Inf,
      FiniteDuration(Long.MaxValue, TimeUnit.NANOSECONDS),
    )
    cases.foreach { timeout =>
      val pipeOut = PipedOutputStream()
      val pipeIn  = PipedInputStream(pipeOut)
      val out     = ByteArrayOutputStream()
      val backend = StreamBackend(pipeIn, out, Size(20, 5))
      try
        val waker = new Thread(() => {
          Thread.sleep(100L)
          backend.wake()
        })
        waker.setDaemon(true)
        val start = System.nanoTime()
        waker.start()
        val res   = backend.readEvent(timeout)
        val ms    = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        waker.join(2000L)
        assert(!waker.isAlive)
        assert(res == Right(None), s"unexpected result for timeout $timeout: $res")
        assert(ms >= 50L, s"readEvent($timeout) timed out prematurely in ${ms}ms")
      finally
        val _ = backend.close()
        pipeOut.close()
    }

  test("insertBefore caps height to MaxWindowDimension matching reserveInlineRows"):
    val in                          = ByteArrayInputStream(Array.emptyByteArray)
    val out                         = ByteArrayOutputStream()
    val backend                     = StreamBackend(in, out, Size(10, 5))
    var observedHeight: Option[Int] = None
    try
      val result      = backend.insertBefore(
        InputDecoder.MaxWindowDimension + 50,
        (area, _) => observedHeight = Some(area.height),
      )
      assert(result == Right(()))
      assert(observedHeight.contains(InputDecoder.MaxWindowDimension))
      val emittedRows = out.toString(UTF_8).count(_ == '\n')
      assert(emittedRows == InputDecoder.MaxWindowDimension)
    finally
      val _ = backend.close()

  test("ceilNanosToMillis converts positive nanosecond boundaries without Long overflow"):
    val nsPerMs = StreamBackend.NanosPerMilli
    val maxWait = StreamBackend.MaxWaitMillis
    assert(StreamBackend.ceilNanosToMillis(1L) == 1L)
    assert(StreamBackend.ceilNanosToMillis(nsPerMs) == 1L)
    assert(StreamBackend.ceilNanosToMillis((maxWait - 1L) * nsPerMs) == maxWait - 1L)
    assert(StreamBackend.ceilNanosToMillis(maxWait * nsPerMs) == maxWait)
    assert(StreamBackend.ceilNanosToMillis(Long.MaxValue - nsPerMs) == maxWait)
    assert(StreamBackend.ceilNanosToMillis(Long.MaxValue) == maxWait + 1L)
