package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

final class CommandPaletteSpec extends AnyFunSuite with PilotFixture:

  private def startApp(commands: Int, ran: Int => Unit): Pilot =
    val backend = HeadlessBackend(Size(60, 24))
    val testApp = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings((1 to commands).map(n => binding(s"f$n", f"command $n%02d")(ran(n)))*)
      def view(using ReactiveScope, Theme): Element = text("base")
    startPilot(backend)(testApp.runWith(backend)).waitForIdle()

  private def openPalette(pilot: Pilot): Pilot =
    pilot.pressKey(KeyCode.Char('p'), KeyModifiers.Ctrl).waitForIdle()

  test("Down past the last match stops on it, so Enter still runs the last command"):
    var ran   = Option.empty[Int]
    val pilot = openPalette(startApp(3, n => ran = Some(n)))
    (1 to 5).foreach(_ => pilot.pressKey(KeyCode.Down))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(ran.contains(3))

  test("moving the selection past the rows that fit keeps its marker on screen"):
    val pilot = openPalette(startApp(15, _ => ()))
    (1 to 12).foreach(_ => pilot.pressKey(KeyCode.Down))
    pilot.waitForIdle()
    assert(pilot.screenLines.exists(_.contains("> f13")))

  test("typing narrows the matches, so Enter runs the one command the filter leaves"):
    var ran   = Option.empty[Int]
    val pilot = openPalette(startApp(15, n => ran = Some(n)))
    pilot.typeText("14").pressKey(KeyCode.Enter).waitForIdle()
    assert(ran.contains(14))

  test("a filter that shrinks the list under a moved selection still runs the remaining match"):
    var ran   = Option.empty[Int]
    val pilot = openPalette(startApp(15, n => ran = Some(n)))
    (1 to 5).foreach(_ => pilot.pressKey(KeyCode.Down))
    pilot.typeText("command 02").pressKey(KeyCode.Enter).waitForIdle()
    assert(ran.contains(2))

  test("Esc closes the palette"):
    val pilot = openPalette(startApp(3, _ => ()))
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains(Messages.active.paletteTitle))

  test("Up on the first match keeps the selection on it"):
    var ran   = Option.empty[Int]
    val pilot = openPalette(startApp(3, n => ran = Some(n)))
    pilot.pressKey(KeyCode.Up).pressKey(KeyCode.Enter).waitForIdle()
    assert(ran.contains(1))

  test("Enter with no matches runs nothing and leaves the palette open"):
    var ran   = Option.empty[Int]
    val pilot = openPalette(startApp(3, n => ran = Some(n)))
    pilot.typeText("zzz").pressKey(KeyCode.Enter).waitForIdle()
    assert(ran.isEmpty)
    assert(pilot.screenText.contains(Messages.active.paletteTitle))

  test("reopening the palette clears the filter and selects the first match again"):
    val pilot = openPalette(startApp(3, _ => ()))
    pilot.pressKey(KeyCode.Down).typeText("03").pressKey(KeyCode.Escape).waitForIdle()
    openPalette(pilot)
    assert(pilot.screenLines.exists(_.contains("> f1")))
    assert(pilot.screenLines.exists(_.contains("f2")))
