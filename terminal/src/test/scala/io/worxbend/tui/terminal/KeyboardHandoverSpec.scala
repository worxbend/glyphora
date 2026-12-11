package io.worxbend.tui.terminal

import org.scalatest.funsuite.AnyFunSuite

final class KeyboardHandoverSpec extends AnyFunSuite:
  test("suspend restores requested key event reporting"):
    WiredTerminal.using("xterm-256color") { harness =>
      val backend = harness.backend
      assert(backend.enableRawMode().isRight)
      assert(backend.enableKeyEventTypes().isRight)
      harness.forget()
      assert(backend.suspend(()).isRight)
      assert(harness.written.contains(AnsiSequences.PushKittyKeyboardEvents))
    }

  for operation <- Seq("suspend", "printAbove", "insertBefore", "redress") do
    test(s"$operation preserves enhanced mode across repeated handovers with balanced keyboard stack"):
      WiredTerminal.using("xterm-256color") { harness =>
        val backend = harness.backend
        assert(backend.enableRawMode().isRight)
        assert(backend.enableKeyEventTypes().isRight)
        for _ <- 0 until 2 do
          harness.forget()
          operation match
            case "suspend"      => assert(backend.suspend(()).isRight)
            case "printAbove"   => assert(backend.printAbove(Seq("message")).isRight)
            case "insertBefore" =>
              assert(backend.reserveInlineRows(2).isRight)
              assert(backend.insertBefore(1, (_, _) => ()).isRight)
            case _              =>
              val dressing = TerminalDressing(backend)
              val released = dressing.releaseTerminal()
              assert(released.failure.isEmpty)
              dressing.reacquireTerminal(released.state)
          val bytes = harness.written
          assert(bytes.contains(AnsiSequences.PushKittyKeyboardEvents))
          assert(backend.keyEventTypesActive)
          assert(bytes.sliding(AnsiSequences.PopKittyKeyboard.length).count(_ == AnsiSequences.PopKittyKeyboard) == 2)
        harness.forget()
        assert(backend.close().isRight)
        val bytes   = harness.written
        assert(bytes.sliding(AnsiSequences.PopKittyKeyboard.length).count(_ == AnsiSequences.PopKittyKeyboard) == 1)
      }

  test("fresh raw mode does not inherit a previous session's enhanced request"):
    WiredTerminal.using("xterm-256color") { harness =>
      val backend = harness.backend
      assert(backend.enableRawMode().isRight)
      assert(backend.enableKeyEventTypes().isRight)
      assert(backend.disableRawMode().isRight)
      assert(backend.enableRawMode().isRight)
      harness.forget()
      assert(backend.suspend(()).isRight)
      assert(!harness.written.contains(AnsiSequences.PushKittyKeyboardEvents))
      assert(!backend.keyEventTypesActive)
    }
