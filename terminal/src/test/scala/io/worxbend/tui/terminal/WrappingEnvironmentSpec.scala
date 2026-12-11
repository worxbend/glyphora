package io.worxbend.tui.terminal

import org.scalatest.funsuite.AnyFunSuite

/** `JLine3Backend.wrapping` is a test seam: a backend built through it without an explicit environment must not read
  * the developer's own `GLYPHORA_*` or `TMUX` variables, or a suite that passes in CI fails on a laptop that exported
  * `GLYPHORA_KEYBOARD=legacy` or runs inside tmux.
  */
final class WrappingEnvironmentSpec extends AnyFunSuite:
  test("wrapping without an environment ignores the process environment's keyboard override"):
    WiredTerminal.using("xterm-256color") { harness =>
      assert(harness.backend.enableRawMode().isRight)
      harness.forget()
      assert(harness.backend.enableKeyEventTypes().isRight)
      assert(harness.written.contains(AnsiSequences.PushKittyKeyboardEvents))
    }
