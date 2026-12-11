package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable

/** A helper written outside the app swaps screens and runs the "back or quit" `Esc` through `AppServices`. */
final class ServicesScreenNavigationSpec extends AnyFunSuite with PilotFixture:

  /** Not a member of the app: it can see `AppServices`, not the app's protected `replaceScreen`/`screenDepthNow`. */
  private def backOrQuit(using services: AppServices): Unit =
    if services.screenDepthNow > 0 then services.popScreen() else services.quit()

  private def swapTo(label: String)(using services: AppServices): Unit =
    services.replaceScreen(Screen.full(text(label)))

  private final class NavApp extends TuiApp:
    val depths: mutable.ArrayBuffer[Int]          = mutable.ArrayBuffer.empty
    override def bindings: KeyBindings            = KeyBindings(
      binding("1", "push one")(pushScreen(Screen.full(text("screen one")))),
      binding("2", "swap to two")(swapTo("screen two")),
      binding("d", "depth")(depths += summon[AppServices].screenDepthNow),
      binding("esc", "back")(backOrQuit),
    )
    def view(using ReactiveScope, Theme): Element = text("base screen")

  test("the services' replaceScreen swaps the top screen in place and screenDepthNow reports the stack"):
    val backend = HeadlessBackend(Size(30, 3))
    val app     = NavApp()
    val pilot   = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.press("d", "1", "d", "2", "d").waitForIdle()
    assert(pilot.screenText.contains("screen two"), pilot.screenLines)
    assert(app.depths.toVector == Vector(0, 1, 1))
    pilot.press("esc").waitForIdle()
    assert(pilot.screenText.contains("base screen"), pilot.screenLines)
    pilot.press("esc")
    assert(pilot.awaitTermination())

  test("outside a run the no-op services report an empty stack"):
    assert(AppServices.NoOp.screenDepthNow == 0)
