package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Constraint, Size}
import io.worxbend.tui.runtime.RunnerConfig
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.{ManualClock, Pilot}
import io.worxbend.tui.widgets.ScrollViewState

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable
import scala.concurrent.duration.DurationInt

/** End-to-end tests for Slice 2.1 overlay primitives: typed `Modal[A]`, `popover`, hover/focus `.tooltip`, and
  * `drawer`.
  */
final class OverlaysSpec extends AnyFunSuite with PilotFixture:

  private def quitCtrlQ(pilot: Pilot): Unit =
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  // ---- Typed Modal[A] ----

  test("Modal.resolve pops the modal and invokes onResult(Some(value)) exactly once"):
    val results = mutable.ArrayBuffer.empty[Option[String]]
    var leaves  = 0
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      private def pickModal: Modal[String]          =
        Modal[String](
          dismissal = Dismissal.EscapeOrClickOutside,
          label = "Pick",
          onLeave = () => leaves += 1,
        ) { outcome =>
          centered(24, 6)(
            panel("Pick")(
              button("Staging") {
                outcome.resolve("staging")
                outcome.resolve("prod")
                outcome.cancel()
              }
            )
          )
        }
      override def bindings: KeyBindings            = KeyBindings(
        binding("o", "open")(pushModal(pickModal)(r => results += r)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("home page")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    assert(pilot.screenText.contains("Staging"))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(!pilot.screenText.contains("Staging"))
    assert(pilot.screenText.contains("home page"))
    assert(results.toSeq == Seq(Some("staging")))
    assert(leaves == 1)
    quitCtrlQ(pilot)

  test("Modal.cancel pops the modal and invokes onResult(None) once"):
    val results = mutable.ArrayBuffer.empty[Option[Int]]
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      private val modal: Modal[Int]                 = Modal[Int](dismissal = Dismissal.Never) { outcome =>
        centered(24, 5)(
          panel("Cancel test")(
            button("Abort") {
              outcome.cancel()
              outcome.resolve(42)
            }
          )
        )
      }
      override def bindings: KeyBindings            = KeyBindings(
        binding("o", "open")(pushModal(modal)(r => results += r)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("underneath")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    assert(pilot.screenText.contains("Abort"))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(!pilot.screenText.contains("Abort"))
    assert(results.toSeq == Seq(None))
    quitCtrlQ(pilot)

  test("Modal dismissed by Escape, ClickOutside, or external pop invokes onResult(None) once"):
    val results = mutable.ArrayBuffer.empty[Option[String]]
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      private def m(how: Dismissal): Modal[String]  =
        Modal[String](dismissal = how) { _ =>
          centered(20, 5)(panel("Dialog")(text("body")))
        }
      override def bindings: KeyBindings            = KeyBindings(
        binding("e", "escape")(pushModal(m(Dismissal.Escape))(r => results += r)),
        binding("c", "click")(pushModal(m(Dismissal.ClickOutside))(r => results += r)),
        binding("p", "plain")(pushModal(m(Dismissal.Never))(r => results += r)),
        binding("x", "pop")(popScreen()),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("base")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()

    // Escape dismissal
    pilot.pressKey(KeyCode.Char('e')).waitForIdle()
    assert(pilot.screenText.contains("Dialog"))
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains("Dialog"))

    // ClickOutside dismissal
    pilot.pressKey(KeyCode.Char('c')).waitForIdle()
    assert(pilot.screenText.contains("Dialog"))
    pilot.click(1, 1).waitForIdle()
    assert(!pilot.screenText.contains("Dialog"))

    // External popScreen() triggers onLeave -> onResult(None)
    pilot.pressKey(KeyCode.Char('p')).waitForIdle()
    assert(pilot.screenText.contains("Dialog"))
    pilot.pressKey(KeyCode.Char('x')).waitForIdle()
    assert(!pilot.screenText.contains("Dialog"))

    assert(results.toSeq == Seq(None, None, None))
    quitCtrlQ(pilot)

  test("resolving an underlying Modal pops only that modal and leaves the top screen intact"):
    val results                                    = mutable.ArrayBuffer.empty[Option[String]]
    var firstOutcome: Option[ModalOutcome[String]] = None
    val backend                                    = HeadlessBackend(Size(40, 12))
    val app                                        = new TuiApp:
      private val first: Modal[String]   = Modal[String](dismissal = Dismissal.Escape, label = "First") { outcome =>
        firstOutcome = Some(outcome)
        centered(20, 5)(panel("First")(text("first")))
      }
      private val second: Screen         = Screen(centered(20, 5)(panel("Second")(text("second"))), label = "Second")
      override def bindings: KeyBindings = KeyBindings(
        binding("1", "open first")(pushModal(first)(r => results += r)),
        binding("2", "open second")(pushScreen(second)),
        binding("r", "resolve first")(firstOutcome.foreach(_.resolve("done"))),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("root")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.pressKey(KeyCode.Char('1')).waitForIdle()
    pilot.pressKey(KeyCode.Char('2')).waitForIdle()
    assert(pilot.screenText.contains("Second"))
    pilot.pressKey(KeyCode.Char('r')).waitForIdle()
    assert(results.toSeq == Seq(Some("done")))
    assert(pilot.screenText.contains("Second"), "resolving the underlying modal must not pop the top screen")
    quitCtrlQ(pilot)

  test("Modal.confirm resolves Some(true), Some(false), and None across confirm, cancel button, and Esc"):
    val results = mutable.ArrayBuffer.empty[Option[Boolean]]
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      private val confirmModal: Modal[Boolean]      = Modal.confirm("Delete?", "Remove item?")
      override def bindings: KeyBindings            = KeyBindings(
        binding("o", "open")(services.pushModal(confirmModal)(r => results += r)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("items")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()

    // Confirm (Enter on default button 0)
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    assert(pilot.screenText.contains("Delete?"))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(!pilot.screenText.contains("Delete?"))

    // Cancel button (Right then Enter) — also verifies fresh selection state on second push
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    pilot.pressKey(KeyCode.Right).waitForIdle()
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(!pilot.screenText.contains("Delete?"))

    // Dismiss via Escape
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains("Delete?"))

    assert(results.toSeq == Seq(Some(true), Some(false), None))
    assert(AppServices.NoOp.pushModal(Modal.confirm("NoOp", "Safe"))(_ => ()) == ())
    quitCtrlQ(pilot)

  test("Modal leaves with onResult(None) if still open when the app terminates"):
    val results = mutable.ArrayBuffer.empty[Option[String]]
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      private val modal: Modal[String]              = Modal[String]() { _ =>
        centered(20, 5)(panel("Open")(text("still open")))
      }
      override def bindings: KeyBindings            = KeyBindings(
        binding("o", "open")(pushModal(modal)(r => results += r)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("base")

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    assert(pilot.screenText.contains("still open"))
    quitCtrlQ(pilot)
    assert(results.toSeq == Seq(None))

  // ---- popover ----

  test("popover flips above near the bottom edge and honours explicit Below/Above placement"):
    val backend = HeadlessBackend(Size(30, 10))
    val open    = Signal(true)
    val place   = Signal(PopoverPlacement.Auto)
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          spacer(8),
          popover(open.get, place.get, () => open.set(false))(button("Anchor")(()))(
            panel("Pop")(text("POPBODY"))
          ).length(1),
          spacer(1),
        )

    val pilot      = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    val popRowAuto = pilot.screenLines.indexWhere(_.contains("POPBODY"))
    assert(popRowAuto >= 0 && popRowAuto < 8, s"expected Auto popover to flip above row 8, got row $popRowAuto")

    // Explicit Below with only 1 row below clips content height to 1 row
    pilot.readOnRenderThread(place.set(PopoverPlacement.Below))
    pilot.waitForIdle()
    assert(!pilot.screenText.contains("POPBODY"), "Below popover near bottom should clip to the 1 row below")

    // Explicit Above shows cleanly above row 8
    pilot.readOnRenderThread(place.set(PopoverPlacement.Above))
    pilot.waitForIdle()
    val popRowAbove = pilot.screenLines.indexWhere(_.contains("POPBODY"))
    assert(popRowAbove >= 0 && popRowAbove < 8)
    quitCtrlQ(pilot)

  test("popover floats via PortalQueue, escaping panel and scrollView clipping"):
    val backend = HeadlessBackend(Size(24, 8))
    val scroll  = ScrollViewState()
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        row(
          panel("Pane")(
            scrollView(
              column(
                popover(open = true, PopoverPlacement.Below)(button("Go")(()))(
                  panel("Menu")(text("ESCAPED_POPOVER"))
                ).length(1),
                spacer(10),
              ),
              scroll,
            )
          ).length(10),
          text("RIGHT_SIDE").fill,
        )

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    assert(
      pilot.screenText.contains("ESCAPED_POPOVER"),
      s"expected popover to escape panel/scrollView clipping, got:\n${pilot.screenText}",
    )
    quitCtrlQ(pilot)

  test("popover traps focus while open and dismisses on outside click or Escape"):
    val backend   = HeadlessBackend(Size(40, 12))
    val open      = Signal(false)
    var outside   = 0
    var dismisses = 0
    val app       = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          popover(open.get, PopoverPlacement.Below, () => { dismisses += 1; open.set(false) })(
            button("Open")(open.set(true)).key("open-btn")
          )(
            panel("Actions")(
              button("First")(()).key("p1"),
              button("Second")(()).key("p2"),
            )
          ).length(1),
          button("Outside")(outside += 1).key("outside-btn"),
        )

    val pilot = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    assert(pilot.readOnRenderThread(app.focusKey("open-btn")))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(pilot.screenText.contains("Actions"))

    // Focus entered popover and Tab/Shift+Tab cycle strictly inside it
    pilot.pressKey(KeyCode.Tab).waitForIdle()
    val afterFirstTab  = pilot.readOnRenderThread(app.currentHost.flatMap(_.focusedKey))
    assert(afterFirstTab.contains("p2"), s"expected p2 after Tab, got $afterFirstTab")
    pilot.pressKey(KeyCode.Tab).waitForIdle()
    val afterSecondTab = pilot.readOnRenderThread(app.currentHost.flatMap(_.focusedKey))
    assert(afterSecondTab.contains("p1"), s"expected focus trap to wrap to p1, got $afterSecondTab")
    pilot.pressKey(KeyCode.Tab, KeyModifiers.Shift).waitForIdle()
    val afterShiftTab  = pilot.readOnRenderThread(app.currentHost.flatMap(_.focusedKey))
    assert(afterShiftTab.contains("p2"), s"expected Shift+Tab to wrap to p2, got $afterShiftTab")

    // Clicking blank space inside popover keeps it open
    val p1Bounds = app.boundsOf("p1").getOrElse(fail("missing p1 bounds"))
    pilot.click(p1Bounds.x, p1Bounds.y - 1).waitForIdle() // panel top border
    assert(pilot.screenText.contains("Actions"))
    assert(dismisses == 0)

    // Clicking outside dismisses popover without clicking Outside button
    pilot.click(35, 10).waitForIdle()
    assert(!pilot.screenText.contains("Actions"))
    assert(dismisses == 1)
    assert(outside == 0)

    // Reopen and dismiss with Escape
    assert(pilot.readOnRenderThread(app.focusKey("open-btn")))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(pilot.screenText.contains("Actions"))
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains("Actions"))
    assert(dismisses == 2)
    quitCtrlQ(pilot)

  // ---- Hover/Focus .tooltip decorator ----

  test("hover .tooltip waits for delay under ManualClock, appears via PortalQueue, and hides when pointer leaves"):
    val backend = HeadlessBackend(Size(30, 10))
    val clock   = ManualClock()
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          button("Other")(()).key("other"),
          text("HoverMe").key("target").tooltip("Helpful tip", delay = 400.millis),
        )

    val pilot        = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    val targetBounds = app.boundsOf("target").getOrElse(fail("missing target bounds"))

    pilot.hover(targetBounds).waitForIdle()
    assert(!pilot.screenText.contains("Helpful tip"), "tooltip must not appear before delay elapses")

    // Half the delay: still hidden
    pilot.advanceClock(clock, 200.millis, draws = 0)
    pilot.tick().waitForIdle()
    assert(!pilot.screenText.contains("Helpful tip"), "tooltip must not appear at 200ms < 400ms")

    // Past the delay: AmbientTicker wakes and shows tooltip (no configured tickRate needed!)
    pilot.advanceClock(clock, 250.millis, draws = 0)
    pilot.waitUntil("tooltip appears once delay expires")(pilot.screenText.contains("Helpful tip"))

    // Moving pointer off hides the tooltip
    pilot.mouseMove(28, 9).waitForIdle()
    assert(!pilot.screenText.contains("Helpful tip"), "tooltip must hide when pointer leaves")
    quitCtrlQ(pilot)

  test("focus .tooltip appears after delay under ManualClock and hides on blur"):
    val backend = HeadlessBackend(Size(30, 10))
    val clock   = ManualClock()
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(50.millis))
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          button("Save")(()).key("save").tooltip("Persist changes", delay = 300.millis),
          button("Cancel")(()).key("cancel"),
        )

    val pilot = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    assert(!pilot.screenText.contains("Persist changes"))

    pilot.advanceClock(clock, 150.millis, draws = 0)
    pilot.tick().waitForIdle()
    assert(!pilot.screenText.contains("Persist changes"))

    pilot.advanceClock(clock, 200.millis, draws = 0)
    pilot.waitUntil("focus tooltip appears")(pilot.screenText.contains("Persist changes"))

    // Moving focus away hides tooltip immediately
    pilot.pressKey(KeyCode.Tab).waitForIdle()
    assert(!pilot.screenText.contains("Persist changes"))
    quitCtrlQ(pilot)

  test("tooltip flips above near bottom edge and escapes panel clipping"):
    val backend = HeadlessBackend(Size(30, 8))
    val clock   = ManualClock()
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          spacer(5),
          row(
            panel("P")(
              text("TipTarget").key("tip").tooltip("LONG_TOOLTIP_ESCAPING", delay = 0.millis)
            ).length(12),
            spacer,
          ).length(3),
        )

    val pilot  = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    val bounds = app.boundsOf("tip").getOrElse(fail("missing tip bounds"))
    pilot.hover(bounds).waitForIdle()
    assert(pilot.screenText.contains("LONG_TOOLTIP_ESCAPING"))
    val tipRow = pilot.screenLines.indexWhere(_.contains("LONG_TOOLTIP_ESCAPING"))
    assert(tipRow >= 0 && tipRow < bounds.y, s"expected tooltip above row ${bounds.y}, got row $tipRow")
    quitCtrlQ(pilot)

  // ---- drawer overlay ----

  test("drawer docks cleanly on all 4 sides with Constraint size"):
    def renderSide(side: DrawerSide, size: Constraint): (Pilot, Int, Int) =
      val backend = HeadlessBackend(Size(40, 12))
      val app     = new TuiApp:
        override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
        def view(using ReactiveScope, Theme): Element =
          drawer(side, open = true, size = size)(
            panel("DrawerPanel")(text("DRAWER"))
          )(
            text("BACKGROUND").fg(Color.Rgb(200, 200, 200))
          )
      val pilot   = startPilot(backend)(app.runWith(backend))
      pilot.waitForIdle()
      val row     = pilot.screenLines.indexWhere(_.contains("DRAWER"))
      val col     = if row >= 0 then pilot.screenLines(row).indexOf("DRAWER") else -1
      (pilot, col, row)

    val (leftPilot, leftCol, _) = renderSide(DrawerSide.Left, Constraint.Length(14))
    assert(leftCol >= 0 && leftCol < 14, s"Left drawer expected col < 14, got $leftCol")
    quitCtrlQ(leftPilot)

    val (rightPilot, rightCol, _) = renderSide(DrawerSide.Right, Constraint.Length(14))
    assert(rightCol >= 26, s"Right drawer expected col >= 26, got $rightCol")
    quitCtrlQ(rightPilot)

    val (topPilot, _, topRow) = renderSide(DrawerSide.Top, Constraint.Length(4))
    assert(topRow >= 0 && topRow < 4, s"Top drawer expected row < 4, got $topRow")
    quitCtrlQ(topPilot)

    val (bottomPilot, _, bottomRow) = renderSide(DrawerSide.Bottom, Constraint.Length(4))
    assert(bottomRow >= 8, s"Bottom drawer expected row >= 8, got $bottomRow")
    quitCtrlQ(bottomPilot)

  test("drawer renders translucent tinted scrim, traps focus, and dismisses on scrim click or Escape"):
    val backend   = HeadlessBackend(Size(40, 12))
    val open      = Signal(false)
    var dismisses = 0
    var bgClicks  = 0
    val app       = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        drawer(DrawerSide.Left, open.get, Constraint.Length(16), () => { dismisses += 1; open.set(false) })(
          panel("Menu")(
            button("Item1")(()).key("d1"),
            button("Item2")(()).key("d2"),
          )
        )(
          column(
            text("BRIGHT_TEXT").fg(Color.Rgb(240, 240, 240)),
            button("OpenDrawer")(open.set(true)).key("bg-btn"),
            button("OtherBG")(bgClicks += 1).key("bg-other"),
          )
        )

    val pilot      = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    val untintedFg = pilot.cellAt(0, 0).style.fg

    // Open drawer
    pilot.readOnRenderThread(open.set(true))
    pilot.waitForIdle()
    assert(pilot.screenText.contains("Item1"))

    // Scrim tinted background cells (column 25 is outside the 16-col left drawer)
    val tintedCellFg = pilot.cellAt(25, 0).style.fg
    assert(tintedCellFg.isDefined && tintedCellFg != untintedFg, s"expected tinted scrim fg, got $tintedCellFg")

    // Focus trapped inside drawer panel
    pilot.pressKey(KeyCode.Tab).waitForIdle()
    assert(pilot.readOnRenderThread(app.currentHost.flatMap(_.focusedKey)).contains("d2"))
    pilot.pressKey(KeyCode.Tab).waitForIdle()
    assert(pilot.readOnRenderThread(app.currentHost.flatMap(_.focusedKey)).contains("d1"))

    // Clicking inside drawer panel border does NOT dismiss
    pilot.click(0, 0).waitForIdle()
    assert(pilot.screenText.contains("Item1"))
    assert(dismisses == 0)

    // Clicking tinted scrim dismisses without clicking background
    pilot.click(30, 5).waitForIdle()
    assert(!pilot.screenText.contains("Item1"))
    assert(dismisses == 1)
    assert(bgClicks == 0)

    // Reopen and dismiss with Escape
    pilot.readOnRenderThread(open.set(true))
    pilot.waitForIdle()
    assert(pilot.screenText.contains("Item1"))
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains("Item1"))
    assert(dismisses == 2)
    quitCtrlQ(pilot)

  test("Modal.resolve still delivers onResult once when onLeave throws"):
    val stack   = ScreenStack()
    stack.beginRun()
    val results = mutable.ArrayBuffer.empty[Option[String]]
    val modal   = Modal[String](onLeave = () => throw IllegalStateException("leave boom")) { _ =>
      text("x")
    }
    var handle  = Option.empty[ModalOutcome[String]]
    val bound   = modal.bind(stack, r => results += r)
    stack.pushWithId(bound.screen, bound.onDiscard)(bound.bindId)
    val caught  = intercept[IllegalStateException] {
      val _ = bound.screen.view(using io.worxbend.tui.runtime.ReactiveScope.untracked, Theme.Dark)
      stack.removeEntry(1L)
    }
    assert(caught.getMessage == "leave boom")
    assert(results.toSeq == Seq(None))

    // Also test settlement via resolve when onLeave throws
    val results2 = mutable.ArrayBuffer.empty[Option[String]]
    val modal2   = Modal[String](onLeave = () => throw IllegalStateException("resolve leave boom")) { outcome =>
      handle = Some(outcome)
      text("y")
    }
    val bound2   = modal2.bind(stack, r => results2 += r)
    stack.pushWithId(bound2.screen, bound2.onDiscard)(bound2.bindId)
    val _        = bound2.screen.view(using io.worxbend.tui.runtime.ReactiveScope.untracked, Theme.Dark)
    val caught2  = intercept[IllegalStateException](handle.foreach(_.resolve("ok")))
    assert(caught2.getMessage == "resolve leave boom")
    assert(results2.toSeq == Seq(Some("ok")))

  test("Modal.resolve called off the render thread throws without settling the modal"):
    val results                                = mutable.ArrayBuffer.empty[Option[String]]
    var captured: Option[ModalOutcome[String]] = None
    val backend                                = HeadlessBackend(Size(40, 12))
    val app                                    = new TuiApp:
      private val modal: Modal[String]              = Modal[String]() { outcome =>
        captured = Some(outcome)
        centered(20, 5)(panel("ThreadCheck")(text("open")))
      }
      override def bindings: KeyBindings            = KeyBindings(
        binding("o", "open")(pushModal(modal)(r => results += r)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element = text("home")

    val pilot = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.pressKey(KeyCode.Char('o')).waitForIdle()
    assert(pilot.screenText.contains("open"))

    val offThread = intercept[IllegalStateException](captured.foreach(_.resolve("bad")))
    assert(offThread.getMessage.contains("render thread"))
    assert(results.isEmpty)

    // Subsequent Escape must still close the modal and deliver None
    pilot.pressKey(KeyCode.Escape).waitForIdle()
    assert(!pilot.screenText.contains("open"))
    assert(results.toSeq == Seq(None))
    quitCtrlQ(pilot)

  test("unentered Modal notifies onResult(None) on pop, and leaveAll removes settled Modal"):
    val stack    = ScreenStack()
    val results1 = mutable.ArrayBuffer.empty[Option[String]]
    val modal1   = Modal[String]()(_ => text("pre-run"))
    val bound1   = modal1.bind(stack, r => results1 += r)
    stack.pushWithId(bound1.screen, bound1.onDiscard)(bound1.bindId)
    stack.pop()
    assert(results1.toSeq == Seq(None))

    // Active modal settled by leaveAll is removed from stack so next run won't re-enter it
    stack.beginRun()
    val results2 = mutable.ArrayBuffer.empty[Option[String]]
    val modal2   = Modal[String]()(_ => text("active"))
    val bound2   = modal2.bind(stack, r => results2 += r)
    stack.pushWithId(bound2.screen, bound2.onDiscard)(bound2.bindId)
    assert(stack.depthNow == 1)
    stack.leaveAll()
    assert(results2.toSeq == Seq(None))
    assert(stack.depthNow == 0)

  test("TooltipDwellTracker.hasDue ignores already-shown tooltips while another is dwelling"):
    val tracker = TooltipDwellTracker()
    tracker.beginFrame()
    assert(!tracker.evaluate("a", active = true, "tip A", 100.millis, 0L))
    tracker.endFrame()

    // Tooltip A becomes shown at t=100ms; tooltip B starts dwelling at t=100ms
    tracker.beginFrame()
    assert(tracker.evaluate("a", active = true, "tip A", 100.millis, 100_000_000L))
    assert(!tracker.evaluate("b", active = true, "tip B", 200.millis, 100_000_000L))
    tracker.endFrame()

    assert(tracker.isWaiting)
    assert(!tracker.hasDue(150_000_000L), "shown tooltip A must not trigger hasDue while B is still dwelling")
    assert(tracker.hasDue(300_000_000L), "hasDue must turn true once B reaches its delay")
