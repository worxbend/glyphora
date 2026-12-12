package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal
import org.jline.utils.NonBlockingReader
import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayOutputStream, InterruptedIOException, PrintWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.{Duration, DurationInt}

/** The SIGTSTP / SIGCONT handover, driven through the handler bodies without stopping the JVM. */
final class StopContinueSpec extends AnyFunSuite:

  private def dressed[A](body: (JLine3Backend, WiredTerminal) => A): A =
    WiredTerminal.using("xterm-256color", knownCapabilities = Some(TerminalCapabilities.unknown)) { harness =>
      assert(harness.backend.enableRawMode().isRight)
      assert(harness.backend.enterAlternateScreen().isRight)
      body(harness.backend, harness)
    }

  test("a second SIGTSTP before SIGCONT does not overwrite the modes the first one handed back"):
    dressed { (backend, _) =>
      backend.releaseForStop()
      backend.releaseForStop()
      backend.onContinue()
      assert(backend.isRawMode)
      assert(backend.alternateScreenActive)
    }

  private def labelled(text: String): Buffer =
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.setString(0, 0, text, Style.Default)
    buffer

  test("a frame drawn after SIGTSTP handed the terminal back writes nothing"):
    dressed { (backend, harness) =>
      backend.releaseForStop()
      harness.forget()
      assert(backend.draw(labelled("ab")).isRight)
      assert(harness.written.isEmpty)
    }

  test("the frame withheld while stopped is painted after SIGCONT"):
    dressed { (backend, harness) =>
      backend.releaseForStop()
      assert(backend.draw(labelled("ab")).isRight)
      backend.onContinue()
      harness.forget()
      assert(backend.draw(labelled("ab")).isRight)
      assert(harness.written.contains("ab"))
    }

  private def awaitParked(thread: Thread): Unit =
    val parked   = Set(Thread.State.WAITING, Thread.State.TIMED_WAITING)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while !parked(thread.getState) && System.nanoTime() < deadline do Thread.onSpinWait()
    assert(parked(thread.getState), s"reader never parked; last state ${thread.getState}")

  test("a poll while input is handed back parks without spinning or reading until woken or resumed"):
    val sink      = ByteArrayOutputStream()
    val readCalls = AtomicInteger(0)
    val terminal  =
      new LineDisciplineTerminal("paused-poll", "xterm-256color", sink, UTF_8, Terminal.SignalHandler.SIG_IGN):
        private lazy val countingReader: NonBlockingReader =
          val delegate = super.reader()
          new NonBlockingReader:
            override protected def read(timeout: Long, peek: Boolean): Int                              =
              val _ = readCalls.incrementAndGet()
              if peek then delegate.peek(timeout) else delegate.read(timeout)
            override def readBuffered(chars: Array[Char], offset: Int, length: Int, timeout: Long): Int =
              delegate.readBuffered(chars, offset, length, timeout)
            override def shutdown(): Unit = delegate.shutdown()
            override def close(): Unit    = delegate.close()
        override def reader(): NonBlockingReader           = countingReader
    val backend   =
      JLine3Backend.wrapping(terminal, ColorDepth.TrueColor, knownCapabilities = Some(TerminalCapabilities.unknown))
    try
      assert(backend.enableRawMode().isRight)
      assert(backend.enterAlternateScreen().isRight)
      backend.releaseForStop()
      // the pause's own wake sends the loop round once without touching the underlying input stream
      assert(backend.readEvent(50.millis) == Right(None))
      assert(readCalls.get() == 0)

      def readWhileParked(timeout: Duration)(release: => Unit): Unit =
        val started = CountDownLatch(1)
        val result  = AtomicReference[Option[Either[BackendError, Option[io.worxbend.tui.core.Event]]]](None)
        val reader  = Thread(
          () =>
            started.countDown()
            result.set(Some(backend.readEvent(timeout)))
          ,
          "paused-poll-reader",
        )
        reader.setDaemon(true)
        reader.start()
        try
          assert(started.await(5, TimeUnit.SECONDS))
          awaitParked(reader)
          assert(readCalls.get() == 0)
          release
          reader.join(5000)
          assert(!reader.isAlive)
          assert(result.get().contains(Right(None)))
          assert(readCalls.get() == 0)
        finally
          reader.interrupt()
          reader.join(5000)

      readWhileParked(5.seconds)(backend.wake())
      assert(backend.readEvent(20.millis) == Right(None))
      assert(readCalls.get() == 0)
      readWhileParked(Duration.Inf)(backend.onContinue())

      val expectedSize = backend.size.fold(err => fail(err.toString), identity)
      assert(backend.readEvent(10.millis) == Right(Some(io.worxbend.tui.core.Event.Resize(expectedSize))))
      assert(backend.readEvent(10.millis) == Right(None))
      assert(backend.readEvent(10.millis) == Right(None))
      assert(readCalls.get() > 0)
    finally
      val _ = backend.close()

  test("SIGTSTP during enableRawMode's capability probe skips post-probe raw dressing until SIGCONT"):
    val sink          = ByteArrayOutputStream()
    val probeStarted  = CountDownLatch(1)
    val stopFinished  = CountDownLatch(1)
    @volatile var ref = Option.empty[JLine3Backend]
    val terminal      =
      new LineDisciplineTerminal("dress-race", "xterm-256color", sink, UTF_8, Terminal.SignalHandler.SIG_IGN):
        private lazy val gatingReader: NonBlockingReader =
          val delegate = super.reader()
          new NonBlockingReader:
            override protected def read(timeout: Long, peek: Boolean): Int                              =
              if probeStarted.getCount > 0 then
                probeStarted.countDown()
                try
                  val _ = stopFinished.await(5, TimeUnit.SECONDS)
                catch case _: InterruptedException => throw new InterruptedIOException("wake")
              if peek then delegate.peek(timeout) else delegate.read(timeout)
            override def readBuffered(chars: Array[Char], offset: Int, length: Int, timeout: Long): Int =
              delegate.readBuffered(chars, offset, length, timeout)
        override def reader(): NonBlockingReader         = gatingReader
    val backend       = JLine3Backend.wrapping(terminal, ColorDepth.TrueColor)
    ref = Some(backend)
    try
      val stopper       = Thread(
        () =>
          assert(probeStarted.await(5, TimeUnit.SECONDS))
          sink.reset()
          ref.foreach(_.releaseForStop())
          stopFinished.countDown()
        ,
        "sigtstp-during-probe",
      )
      stopper.start()
      assert(backend.enableRawMode().isRight)
      stopper.join(5000)
      assert(!stopper.isAlive)
      assert(!backend.isRawMode)
      val postStopBytes = sink.toString(UTF_8)
      assert(!postStopBytes.contains(AnsiSequences.EnableBracketedPaste))
      assert(!postStopBytes.contains(AnsiSequences.PushKittyKeyboard))
      sink.reset()
      backend.onContinue()
      assert(backend.isRawMode)
      assert(sink.toString(UTF_8).contains(AnsiSequences.EnableBracketedPaste))
      assert(sink.toString(UTF_8).contains(AnsiSequences.PushKittyKeyboard))
      sink.reset()
      assert(backend.close().isRight)
      assert(sink.toString(UTF_8).contains(AnsiSequences.PopKittyKeyboard))
    finally
      stopFinished.countDown()
      val _ = backend.close()

  test("reserveInlineRows holds screenOwnership across writing newlines and updating inlineRows"):
    val sink          = ByteArrayOutputStream()
    val wroteNewlines = CountDownLatch(1)
    val stopperParked = CountDownLatch(1)
    val baseWriter    = PrintWriter(sink, false, UTF_8)
    val terminal      =
      new LineDisciplineTerminal("inline-race", "xterm-256color", sink, UTF_8, Terminal.SignalHandler.SIG_IGN):
        override def writer(): PrintWriter = new PrintWriter(sink, false, UTF_8):
          override def write(s: String): Unit =
            baseWriter.write(s)
            if s == "\n\n" then
              wroteNewlines.countDown()
              val _ = stopperParked.await(5, TimeUnit.SECONDS)
          override def flush(): Unit          = baseWriter.flush()
          override def checkError(): Boolean  = baseWriter.checkError()
    val backend       =
      JLine3Backend.wrapping(terminal, ColorDepth.TrueColor, knownCapabilities = Some(TerminalCapabilities.unknown))
    try
      assert(backend.enableRawMode().isRight)
      val stopper = Thread(() => backend.releaseForStop(), "sigtstp-during-reserve")
      val starter = Thread(
        () =>
          assert(wroteNewlines.await(5, TimeUnit.SECONDS))
          stopper.start()
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while stopper.getState != Thread.State.BLOCKED && System.nanoTime() < deadline do Thread.onSpinWait()
          assert(stopper.getState == Thread.State.BLOCKED)
          stopperParked.countDown()
        ,
        "wait-for-lock-contention",
      )
      starter.start()
      assert(backend.reserveInlineRows(2).isRight)
      starter.join(5000)
      stopper.join(5000)
      assert(!stopper.isAlive)
      assert(backend.inlineRows == 2)
      assert(sink.toString(UTF_8).contains("\r\n"), "releaseForStop must see inlineRows == 2 and park below it")
    finally
      stopperParked.countDown()
      val _ = backend.close()
