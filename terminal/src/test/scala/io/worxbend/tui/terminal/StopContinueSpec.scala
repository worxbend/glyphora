package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal
import org.jline.utils.NonBlockingReader
import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayOutputStream, InterruptedIOException, PrintWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.DurationInt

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

  test("a poll while input is handed back waits out its timeout instead of spinning"):
    dressed { (backend, _) =>
      backend.releaseForStop()
      // the pause's own wake sends the loop round once; it is every poll after that one which must not spin
      assert(backend.readEvent(50.millis) == Right(None))
      val started      = System.nanoTime()
      assert(backend.readEvent(50.millis) == Right(None))
      val waitedMillis = (System.nanoTime() - started) / 1000000L
      assert(waitedMillis >= 40L, s"returned after $waitedMillis ms")
    }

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
