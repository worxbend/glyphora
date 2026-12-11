package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.DurationInt

/** The SIGTSTP / SIGCONT handover, driven through the handler bodies without stopping the JVM. */
final class StopContinueSpec extends AnyFunSuite:

  private def dressed[A](body: (JLine3Backend, ByteArrayOutputStream) => A): A =
    val sink     = ByteArrayOutputStream()
    val terminal =
      LineDisciplineTerminal("stop-continue", "xterm-256color", sink, UTF_8, Terminal.SignalHandler.SIG_IGN)
    val backend  =
      JLine3Backend.wrapping(terminal, ColorDepth.TrueColor, knownCapabilities = Some(TerminalCapabilities.unknown))
    try
      assert(backend.enableRawMode().isRight)
      assert(backend.enterAlternateScreen().isRight)
      body(backend, sink)
    finally
      val _ = backend.close()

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
    dressed { (backend, sink) =>
      backend.releaseForStop()
      sink.reset()
      assert(backend.draw(labelled("ab")).isRight)
      assert(sink.size() == 0)
    }

  test("the frame withheld while stopped is painted after SIGCONT"):
    dressed { (backend, sink) =>
      backend.releaseForStop()
      assert(backend.draw(labelled("ab")).isRight)
      backend.onContinue()
      sink.reset()
      assert(backend.draw(labelled("ab")).isRight)
      assert(sink.toString(UTF_8).contains("ab"))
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
