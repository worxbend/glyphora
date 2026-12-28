package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable.ArrayBuffer

final class TerminalViewElementSpec extends AnyFunSuite with PilotFixture:

  private val Esc = "\u001b"

  test("forwards encoded keys, bracketed pastes with breakout stripping, and scrolls via mouse wheel"):
    val emu      = TerminalEmulator(16, 3)
    emu.feed(s"$Esc[?1;2004h")
    emu.feed("row1\r\nrow2\r\nrow3\r\nrow4\r\nrow5")
    val state    = TerminalViewState(emu)
    val received = ArrayBuffer.empty[String]
    val backend  = HeadlessBackend(Size(16, 3))
    val app      = new TuiApp:
      def view(using ReactiveScope, Theme): Element =
        terminalView(state, onInput = received += _).onKeyEvent {
          case KeyEvent(KeyCode.Char('q'), mods) if mods.hasAny(KeyModifiers.Ctrl) =>
            quit()
            true
          case _                                                                   => false
        }
    val pilot    = startPilot(backend) { app.runWith(backend) }

    pilot.waitForIdle()
    assert(pilot.screenLines.map(_.trim) == Seq("row3", "row4", "row5"))

    pilot.press("a").pressKey(KeyCode.Up).pressKey(KeyCode.Enter).press("ctrl+c").waitForIdle()
    assert(received.toSeq == Seq("a", s"${Esc}OA", "\r", "\u0003"))

    received.clear()
    pilot.paste(s"hi$Esc[201~there").waitForIdle()
    assert(received.toSeq == Seq(s"$Esc[200~hithere$Esc[201~"))

    pilot.scrollUp(2, 1).waitForIdle()
    assert(state.scrollOffset == 1)
    assert(pilot.screenLines.map(_.trim) == Seq("row2", "row3", "row4"))

    pilot.scrollDown(2, 1).waitForIdle()
    assert(state.scrollOffset == 0)
    assert(pilot.screenLines.map(_.trim) == Seq("row3", "row4", "row5"))

    pilot.press("ctrl+q")
    assert(pilot.awaitTermination())

  test("feeding the emulator on the render thread triggers a redraw via Versioned watching"):
    val emu     = TerminalEmulator(12, 2)
    val state   = TerminalViewState(emu)
    val backend = HeadlessBackend(Size(12, 2))
    val app     = new TuiApp:
      def view(using ReactiveScope, Theme): Element =
        terminalView(state).onKeyEvent {
          case KeyEvent(KeyCode.Char('q'), mods) if mods.hasAny(KeyModifiers.Ctrl) =>
            quit()
            true
          case _                                                                   => false
        }
    val pilot   = startPilot(backend) { app.runWith(backend) }

    pilot.waitForIdle()
    pilot.readOnRenderThread(emu.feed("hello"))
    pilot.waitForIdle()
    assert(pilot.screenLines.head.trim == "hello")

    pilot.press("ctrl+q")
    assert(pilot.awaitTermination())
