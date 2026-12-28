package io.worxbend.tui.dsl

import io.worxbend.tui.core.{
  Color,
  KeyCode,
  KeyEvent,
  KeyModifiers,
  MouseButton,
  MouseEvent,
  MouseEventKind,
  Position,
  Rect,
  Size,
}
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.widgets.ScrollViewState

import org.scalatest.funsuite.AnyFunSuite

final class ScrollView2DSpec extends AnyFunSuite with PilotFixture:

  private given ReactiveScope = ReactiveScope.untracked

  private def screenLines(buffer: Buffer): Vector[String] =
    (buffer.area.y until buffer.area.bottom)
      .map(y => (buffer.area.x until buffer.area.right).map(x => buffer.get(x, y).symbol).mkString)
      .toVector

  private def app(content: => Element): TuiApp =
    new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = content

  test("horizontalScroll handles Right/Left keys, sideways wheel, and Shift+wheel"):
    val backend = HeadlessBackend(Size(10, 4))
    val state   = ScrollViewState()
    val rows    = (0 until 6).map(i => text(s"r$i:0123456789abcdef").length(1))
    val pilot   = startPilot(backend)(
      app(scrollView(column(rows*), state).horizontalScroll(Some(19)).autofocus).runWith(backend)
    )
    pilot.waitForIdle()
    assert(state.scrollX == 0)
    assert(pilot.screenText.contains("r0:012345"))

    pilot.press("right").waitForIdle()
    pilot.press("right").waitForIdle()
    assert(state.scrollX == 2)
    assert(pilot.screenText.contains(":01234567"))

    pilot.press("left").waitForIdle()
    assert(state.scrollX == 1)

    pilot.scrollRight(2, 1).waitForIdle()
    assert(state.scrollX == 2)
    pilot.scrollLeft(2, 1).waitForIdle()
    assert(state.scrollX == 1)

    pilot.scrollDown(2, 1, modifiers = KeyModifiers.Shift).waitForIdle()
    assert(state.scrollX == 2)
    pilot.scrollUp(2, 1, modifiers = KeyModifiers.Shift).waitForIdle()
    assert(state.scrollX == 1)

    // vertical wheel still scrolls vertically
    pilot.scrollDown(2, 1).waitForIdle()
    assert(state.offset == 1 && state.scrollX == 1)

    pilot.press("ctrl+q")
    assert(pilot.awaitTermination())

  test("horizontalScroll() without explicit width measures unwrapped wide content"):
    val backend = HeadlessBackend(Size(10, 4))
    val state   = ScrollViewState()
    val content = column(text("0123456789ABCDEFGHIJ").length(1), text("short").length(1))
    val pilot   = startPilot(backend)(
      app(scrollView(content, state).horizontalScroll().autofocus).runWith(backend)
    )
    pilot.waitForIdle()
    assert(state.maxScrollX == 10)
    assert(pilot.screenText.contains("0123456789"))
    pilot.press("right").waitForIdle()
    assert(state.scrollX == 1)
    assert(pilot.screenText.contains("123456789A"))
    pilot.press("ctrl+q")
    assert(pilot.awaitTermination())

  test("Left/Right bubble from a button to horizontal scroll, while an input keeps them for its caret"):
    val backend    = HeadlessBackend(Size(12, 5))
    val state      = ScrollViewState()
    val inputState = TextInputState("hello")
    val content    = column(
      button("btn")(()).key("btn").length(24),
      input(inputState).key("inp").length(24),
    )
    val pilot      = startPilot(backend)(
      app(scrollView(content, state).horizontalScroll(Some(24))).runWith(backend)
    )
    pilot.waitForIdle()
    // scrollView is stop 0, btn is stop 1, inp is stop 2
    pilot.press("tab").waitForIdle()
    assert(state.scrollX == 0)
    pilot.press("right").waitForIdle()
    assert(state.scrollX == 1, "unconsumed Right from button should bubble to horizontal ScrollView")
    pilot.press("left").waitForIdle()
    assert(state.scrollX == 0)

    pilot.press("tab").waitForIdle()
    val beforeX = state.scrollX
    pilot.press("left").waitForIdle()
    assert(state.scrollX == beforeX, "input must keep Left for its caret")
    assert(inputState.cursor == 4)

    pilot.press("ctrl+q")
    assert(pilot.awaitTermination())

  test("boundsOf and mouse clicks translate accurately by offsetX"):
    val host       = ElementHost()
    host.enableBoundsRecording()
    val state      = ScrollViewState()
    var clicked    = 0
    val view: View =
      scrollView(
        row(spacer.length(12), button("GO") { clicked += 1 }.key("go").length(6)).length(1),
        state,
      ).horizontalScroll(Some(24))
    val buffer     = Buffer(Rect(0, 0, 10, 3))
    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(host.boundsOf("go").isEmpty, "button completely right of viewport is unrecorded")

    state.scrollToX(10)
    host.render(buffer.area, buffer, Theme.Dark, view)
    // content x=12, width=6 shifted by -10 -> screen x=2, width=6 (visible x=2..7 inside 10-wide viewport)
    assert(host.boundsOf("go").contains(Rect(2, 0, 6, 1)))
    assert(host.dispatchMouse(MouseEvent(Position(3, 0), MouseEventKind.Down, KeyModifiers.None, MouseButton.Left)))
    assert(clicked == 1)

  test("sticky header stays pinned at top of vertical scrollView while rows scroll underneath"):
    val host       = ElementHost()
    val state      = ScrollViewState()
    val rows       = (0 until 10).map(i => text(f"row $i%02d - trailing text").length(1))
    val header     = text("HEADER").bg(Color.Blue).sticky.length(1)
    val view: View = scrollView(column((header +: rows)*), state)
    val buffer     = Buffer(Rect(0, 0, 20, 5))

    host.render(buffer.area, buffer, Theme.Dark, view)
    val l0 = screenLines(buffer)
    assert(l0(0).startsWith("HEADER"))
    assert(l0(1).startsWith("row 00"))

    state.scrollDown(4)
    host.render(buffer.area, buffer, Theme.Dark, view)
    val l1 = screenLines(buffer)
    assert(l1(0).startsWith("HEADER"), l1.mkString("\n"))
    assert(!l1(0).contains("trailing"), "scrolled row text must not bleed through behind pinned sticky header")
    assert(l1(0).endsWith("█") || l1(0).endsWith("│") || l1(0).endsWith(" "), l1(0))
    assert(l1(1).startsWith("row 04"), l1.mkString("\n"))

  test("mid-list sticky header scrolls up normally then pins, and multiple sticky headers stack"):
    val host       = ElementHost()
    val state      = ScrollViewState()
    val content    = column(
      text("intro").length(1),
      text("SEC A").sticky.length(1),
      text("a1").length(1),
      text("a2").length(1),
      text("SEC B").sticky.length(1),
      text("b1").length(1),
      text("b2").length(1),
      text("b3").length(1),
      text("b4").length(1),
    )
    val view: View = scrollView(content, state)
    val buffer     = Buffer(Rect(0, 0, 14, 4))

    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(screenLines(buffer)(0).startsWith("intro"))
    assert(screenLines(buffer)(1).startsWith("SEC A"))

    state.scrollTo(2)
    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(screenLines(buffer)(0).startsWith("SEC A"))
    assert(screenLines(buffer)(1).startsWith("a2"))

    state.scrollTo(5)
    host.render(buffer.area, buffer, Theme.Dark, view)
    val lines = screenLines(buffer)
    assert(lines(0).startsWith("SEC A"), lines.mkString("\n"))
    assert(lines(1).startsWith("SEC B"), lines.mkString("\n"))
    assert(lines(2).startsWith("b3"), lines.mkString("\n"))
    assert(lines(3).startsWith("b4"), lines.mkString("\n"))

  test("sticky button keeps accurate boundsOf, wins clicks over scrolled rows, and does not yank offset when focused"):
    val host       = ElementHost()
    host.enableBoundsRecording()
    val state      = ScrollViewState()
    var hdrClicks  = 0
    var bodyClicks = 0
    val header     = button("SORT") { hdrClicks += 1 }.key("sort").sticky.length(1)
    val rows       = (0 until 12).map(i => button(f"row $i%02d") { bodyClicks += 1 }.key(s"r$i").length(1))
    val view: View = scrollView(column((header +: rows)*), state)
    val buffer     = Buffer(Rect(0, 0, 16, 5))

    host.render(buffer.area, buffer, Theme.Dark, view)
    state.scrollTo(5)
    host.render(buffer.area, buffer, Theme.Dark, view)

    assert(host.boundsOf("sort").contains(Rect(0, 0, 15, 1)))
    assert(host.dispatchMouse(MouseEvent(Position(2, 0), MouseEventKind.Down, KeyModifiers.None, MouseButton.Left)))
    assert(hdrClicks == 1 && bodyClicks == 0)

    // focusing the sticky button must not scroll back up to offset 0
    assert(host.focusToKey("sort"))
    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(state.offset == 5)
    assert(screenLines(buffer)(0).contains("SORT"))

  test("sticky header shifts horizontally with offsetX and stays left of the vertical scrollbar"):
    val host       = ElementHost()
    val state      = ScrollViewState()
    val header     = text("COL0  COL1  COL2  COL3").sticky.length(1)
    val rows       = (0 until 8).map(i => text(f"r$i%02d   v$i%02d   w$i%02d   x$i%02d").length(1))
    val view: View = scrollView(column((header +: rows)*), state).horizontalScroll(Some(22))
    val buffer     = Buffer(Rect(0, 0, 12, 4))

    host.render(buffer.area, buffer, Theme.Dark, view)
    state.scrollTo(3)
    state.scrollToX(6)
    host.render(buffer.area, buffer, Theme.Dark, view)
    val lines = screenLines(buffer)
    assert(lines(0).startsWith("COL1  COL2 "), lines.mkString("\n"))
    assert(buffer.get(11, 0).symbol == "█" || buffer.get(11, 0).symbol == "│") // vertical scrollbar intact
    assert(buffer.get(11, 3) == io.worxbend.tui.core.Cell.Empty) // bottom-right corner clean

  test("scrollView handles a single direct child marked sticky"):
    val host       = ElementHost()
    val state      = ScrollViewState()
    val view: View = scrollView(text("ONLY").sticky.length(1), state)
    val buffer     = Buffer(Rect(0, 0, 10, 3))
    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(screenLines(buffer)(0).startsWith("ONLY"))

  test("unmodified Left/Right on a vertical-only scrollView do not get swallowed"):
    val host       = ElementHost()
    val state      = ScrollViewState()
    val view: View = scrollView(column((0 until 6).map(i => text(s"row $i").length(1))*), state)
    val buffer     = Buffer(Rect(0, 0, 10, 4))
    host.render(buffer.area, buffer, Theme.Dark, view)
    assert(!host.dispatchKey(KeyEvent(KeyCode.Right, KeyModifiers.None)))
    assert(!host.dispatchKey(KeyEvent(KeyCode.Left, KeyModifiers.None)))

  test("decorated root column (TrackedElement / PointerElement) masks pinned sticky child from scrolled body"):
    val host       = ElementHost()
    host.enableBoundsRecording()
    val state      = ScrollViewState()
    val header     = text("PINNED").bg(Color.Blue).sticky.length(1)
    val rows       = (0 until 8).map(i => text(f"row $i%02d").length(1))
    // .focusable wraps the root column in TrackedElement; .onMouse wraps in PointerElement
    val tracked    = column((header +: rows)*).focusable.key("root-col")
    val view: View = scrollView(tracked, state)
    val buffer     = Buffer(Rect(0, 0, 16, 4))

    host.render(buffer.area, buffer, Theme.Dark, view)
    state.scrollTo(3)
    host.render(buffer.area, buffer, Theme.Dark, view)
    val trackedLines = screenLines(buffer)
    assert(trackedLines.count(_.contains("PINNED")) == 1, trackedLines.mkString("\n"))
    assert(trackedLines(0).startsWith("PINNED"), trackedLines.mkString("\n"))

    val pointerHost       = ElementHost()
    val pointerCol        = column((header +: rows)*).onMouse(_ => false)
    val pointerView: View = scrollView(pointerCol, state)
    state.scrollTo(0)
    pointerHost.render(buffer.area, buffer, Theme.Dark, pointerView)
    state.scrollTo(3)
    pointerHost.render(buffer.area, buffer, Theme.Dark, pointerView)
    val pointerLines      = screenLines(buffer)
    assert(pointerLines.count(_.contains("PINNED")) == 1, pointerLines.mkString("\n"))
    assert(pointerLines(0).startsWith("PINNED"), pointerLines.mkString("\n"))
