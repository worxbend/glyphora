package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Size}
import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

/** `GLYPHORA_DEBUG_LAYOUT=1`: every container outlined dimly, every child laid out to zero cells marked in red. */
final class DebugLayoutSpec extends AnyFunSuite with PilotFixture:

  private final class Squeezed(debug: Boolean) extends TuiApp:
    override protected def debugLayout: Boolean   = debug
    def view(using ReactiveScope, Theme): Element =
      column(
        text("header"),
        row(text("left"), text("gone").length(0), text("right")).length(3),
        text("footer"),
      )

  test("the environment variable is the switch: 1, true or yes turn it on, anything else leaves it off"):
    assert(DebugLayout.enabled(Map("GLYPHORA_DEBUG_LAYOUT" -> "1")))
    assert(DebugLayout.enabled(Map("GLYPHORA_DEBUG_LAYOUT" -> "true")))
    assert(DebugLayout.enabled(Map("GLYPHORA_DEBUG_LAYOUT" -> "YES")))
    assert(!DebugLayout.enabled(Map("GLYPHORA_DEBUG_LAYOUT" -> "0")))
    assert(!DebugLayout.enabled(Map.empty))

  test("containers are outlined and the zero-width child is marked red where it would have been"):
    val backend = HeadlessBackend(Size(24, 6))
    val pilot   = startPilot(backend)(Squeezed(debug = true).runWith(backend))
    pilot.waitForIdle()
    pilot.assertGolden("debug-layout-zero-size").assertGoldenStyled("debug-layout-zero-size")
    val marks   = for
      y <- 0 until 6
      x <- 0 until 24
      if pilot.cellAt(x, y).style.bg.contains(Color.Red)
    yield (x, y)
    // each `text` claims the width it measures, so the row is `left`, then `gone` with nothing, then `right` at column
    // 4: the mark sits on the `r` of `right`, which keeps its glyph and takes the red style
    assert(marks == Seq((4, 1)), marks)
    assert(pilot.cellAt(4, 1).symbol == "r")

  test("a wide glyph whose second column lies on an outline edge keeps its glyph"):
    val backend = HeadlessBackend(Size(24, 6))
    val app     = new TuiApp:
      override protected def debugLayout: Boolean   = true
      def view(using ReactiveScope, Theme): Element = column(text("漢"), text("b"))
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    // `漢` fills columns 0 and 1 of the top row; column 1 is the column's top edge, where a blank cell gets a `─`
    assert(pilot.cellAt(0, 0).symbol == "漢")

  test("off, the frame is exactly the app's"):
    val backend = HeadlessBackend(Size(24, 6))
    val pilot   = startPilot(backend)(Squeezed(debug = false).runWith(backend))
    pilot.waitForIdle()
    assert(pilot.screenLines.head.trim == "header")
    assert(!pilot.screenText.contains("┌"))

  test("an ensureVisible child with non-zero bounds is not marked red as zero-sized"):
    val backend = HeadlessBackend(Size(24, 6))
    val app     = new TuiApp:
      override protected def debugLayout: Boolean   = true
      def view(using ReactiveScope, Theme): Element =
        column(
          text("visible").ensureVisible.length(1),
          button("save")(()).ensureVisible.length(1),
        )
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    val marks   = for
      y <- 0 until 6
      x <- 0 until 24
      if pilot.cellAt(x, y).style.bg.contains(Color.Red)
    yield (x, y)
    assert(marks.isEmpty, marks)

  test("scrollView children scrolled out of view do not spill outlines or red zero-size markers outside viewport"):
    val backend = HeadlessBackend(Size(24, 7))
    val state   = ScrollViewState()
    val app     = new TuiApp:
      override protected def debugLayout: Boolean   = true
      def view(using ReactiveScope, Theme): Element =
        column(
          text("header1").length(1),
          text("    h2").length(1),
          scrollView(
            column((0 until 6).map(i => text(s"row $i").length(1))*),
            6,
            state,
          ).length(3),
          text("    f1").length(1),
          text("footer2").length(1),
        )
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.readOnRenderThread(state.scrollDown(1))
    pilot.waitForIdle()
    assert(pilot.readOnRenderThread(state.offset) == 1)
    val marks   = for
      y <- 0 until 7
      x <- 0 until 24
      if pilot.cellAt(x, y).style.bg.contains(Color.Red)
    yield (x, y)
    assert(marks.isEmpty, marks)
    // blank cells on the second header and first footer row stay blank — the inner outline stays in rows 2..4
    assert(pilot.cellAt(1, 1).symbol == " ")
    assert(pilot.cellAt(1, 5).symbol == " ")

  test("a genuinely zero-sized child inside a scrollView viewport is still marked while scrolled-off siblings are not"):
    val backend = HeadlessBackend(Size(24, 7))
    val state   = ScrollViewState()
    val app     = new TuiApp:
      override protected def debugLayout: Boolean   = true
      def view(using ReactiveScope, Theme): Element =
        column(
          text("header1").length(1),
          text("header2").length(1),
          scrollView(
            column(
              text("row 0").length(1),
              text("row 1").length(1),
              text("gone").length(0),
              text("row 2").length(1),
              text("row 3").length(1),
              text("row 4").length(1),
            ),
            5,
            state,
          ).length(3),
          text("footer1").length(1),
          text("footer2").length(1),
        )
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.readOnRenderThread(state.scrollDown(1))
    pilot.waitForIdle()
    assert(pilot.readOnRenderThread(state.offset) == 1)
    val marks   = for
      y <- 0 until 7
      x <- 0 until 24
      if pilot.cellAt(x, y).style.bg.contains(Color.Red)
    yield (x, y)
    // row 0 scrolled off above (y=1), row 1 at y=2, `gone` at y=3, row 2 at y=3, row 3 at y=4, row 4 off (y=5)
    assert(marks == Seq((0, 3)), marks)
