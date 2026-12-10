package io.worxbend.tui.terminal

import io.worxbend.tui.core.Position

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal
import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.duration.{Duration, DurationInt}

/** The parts of [[JLine3Backend]] that do not need a real TTY.
  *
  * Constructing the backend needs a controlling terminal, which CI does not have, so anything testable here has to be a
  * pure function on the companion — which is reason enough to keep the timeout arithmetic there rather than inline.
  */
final class JLine3BackendSpec extends AnyFunSuite:

  test("a finite timeout is passed through in milliseconds"):
    assert(JLine3Backend.readTimeoutMillis(250.millis) == 250L)
    assert(JLine3Backend.readTimeoutMillis(2.seconds) == 2000L)

  test("an infinite timeout becomes JLine's blocking read instead of throwing"):
    // `Duration.Inf.toMillis` throws, and the throw was caught as `BackendError.Io` — which the runner treats as
    // fatal, so the blocking read that `Backend.readEvent` documents killed the app instead of waiting
    assert(JLine3Backend.readTimeoutMillis(Duration.Inf) == 0L)

  test("a positive timeout under one millisecond rounds up instead of becoming a blocking read"):
    // `500.micros.toMillis` is 0, which JLine reads as "block until input": a sub-millisecond poll parked forever
    assert(JLine3Backend.readTimeoutMillis(500.micros) == 1L)
    assert(JLine3Backend.readTimeoutMillis(1.nanos) == 1L)

  test("a negative caret position goes out as a well-formed CUP clamped to the first row and column"):
    val sink     = ByteArrayOutputStream()
    val terminal =
      LineDisciplineTerminal("negative-caret", "xterm-256color", sink, UTF_8, Terminal.SignalHandler.SIG_IGN)
    val backend  = JLine3Backend.wrapping(terminal, ColorDepth.TrueColor, Map("TERM" -> "xterm-256color"))
    try
      assert(backend.setCursorPosition(Position(-3, 2)).isRight)
      assert(sink.toString(UTF_8).endsWith("\u001b[3;1H"))
    finally
      val _ = backend.close()
