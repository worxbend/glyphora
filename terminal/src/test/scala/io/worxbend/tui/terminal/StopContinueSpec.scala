package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.scalatest.funsuite.AnyFunSuite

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
