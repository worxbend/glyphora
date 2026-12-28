package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, Style, Widget}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class ScrollViewSpec extends AnyFunSuite:

  private val tallContent: Widget =
    (area, buffer) => (0 until area.height).foreach(y => buffer.setString(area.x, area.y + y, s"row $y", Style.Default))

  private val view = ScrollView(tallContent, contentHeight = 8)

  test("shows the top window initially with a scrollbar on the right"):
    val buffer = rendered(view, ScrollViewState(), 10, 3)
    val lines  = trimmedLines(buffer)
    assert(lines.head.startsWith("row 0"))
    assert(lines(2).startsWith("row 2"))
    assert(buffer.get(9, 0).symbol == "█") // thumb at top

  test("scrolling down shifts the window and clamps at the end"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3) // establish viewport metrics
    state.scrollDown(3)
    assert(trimmedLines(rendered(view, state, 10, 3)).head.startsWith("row 3"))
    state.scrollDown(99)
    assert(state.offset == 5) // 8 rows - 3 viewport
    assert(trimmedLines(rendered(view, state, 10, 3)).head.startsWith("row 5"))

  test("content that fits renders without a scrollbar"):
    val buffer = rendered(view, ScrollViewState(), 10, 8)
    assert(buffer.get(9, 0).symbol != "█")

  test("last jumps to the bottom of the content and first comes back to the top"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3) // establish viewport metrics
    state.last()
    assert(state.offset == 5)
    assert(trimmedLines(rendered(view, state, 10, 3)).head.startsWith("row 5"))
    state.first()
    assert(state.offset == 0)
    assert(trimmedLines(rendered(view, state, 10, 3)).head.startsWith("row 0"))

  test("a page moves by the measured viewport, not by a fixed step"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3)
    state.pageDown()
    assert(state.offset == 3) // one viewport of three rows, not the DSL's ten-row default
    state.pageDown()
    assert(state.offset == 5) // clamped at the bottom rather than running past the content
    state.pageUp()
    assert(state.offset == 2)

  test("scrollTo and scrollBy clamp into the scrollable range"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3)
    state.scrollTo(999)
    assert(state.offset == 5)
    state.scrollTo(-4)
    assert(state.offset == 0)
    state.scrollBy(2)
    assert(state.offset == 2)
    state.scrollBy(-99)
    assert(state.offset == 0)

  test("scrollBy(Int.MaxValue) from a positive offset lands on the last row instead of wrapping to the top"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3)
    state.scrollTo(2)
    state.scrollBy(Int.MaxValue)
    assert(state.offset == 5)

  test("the moves are no-ops on a state that has never been rendered"):
    // the content and viewport heights are recorded during render, so before the first frame there is nothing to
    // measure a move against and every move must leave the offset alone rather than guess
    val fresh = ScrollViewState()
    fresh.last()
    assert(fresh.offset == 0)
    fresh.pageDown()
    assert(fresh.offset == 0)
    fresh.scrollTo(50)
    assert(fresh.offset == 0)

  test("rendering with an already-clamped offset does not bump state.version"):
    val state = ScrollViewState()
    val _     = rendered(view, state, 10, 3)
    val v1    = state.version
    val _     = rendered(view, state, 10, 3)
    assert(state.version == v1)

    state.scrollTo(3)
    val v2 = state.version
    val _  = rendered(view, state, 10, 3)
    assert(state.version == v2)

  test("rendering with non-positive contentHeight resets bounds, clamps offset to 0, and clears search matches"):
    val state  = ScrollViewState()
    val search = SearchState()
    search.query = "row"
    val _      =
      val buffer = io.worxbend.tui.core.Buffer(io.worxbend.tui.core.Rect(0, 0, 10, 3))
      view.render(buffer.area, buffer, state, search)
    assert(search.matches.nonEmpty)
    state.scrollTo(4)
    assert(state.offset == 4)

    val emptyView = ScrollView(tallContent, contentHeight = 0)
    val buffer2   = io.worxbend.tui.core.Buffer(io.worxbend.tui.core.Rect(0, 0, 10, 3))
    emptyView.render(buffer2.area, buffer2, state, search)
    assert(state.offset == 0)
    assert(search.matches.isEmpty)
    state.last()
    assert(state.offset == 0)

  test("rendering at width 1 with overflowing scrollbar updates state bounds, clamps offset, and clears search"):
    val state  = ScrollViewState()
    val search = SearchState()
    search.query = "row"
    val wide   = io.worxbend.tui.core.Buffer(io.worxbend.tui.core.Rect(0, 0, 10, 3))
    view.render(wide.area, wide, state, search)
    assert(search.matches.nonEmpty)
    state.scrollTo(5)
    assert(state.offset == 5)

    // Narrow to width 1 with a shorter content height (6 > 4): contentWidth == 0, maxOffset == 2
    val shorter = ScrollView(tallContent, contentHeight = 6)
    val narrow  = io.worxbend.tui.core.Buffer(io.worxbend.tui.core.Rect(0, 0, 1, 4))
    shorter.render(narrow.area, narrow, state, search)
    assert(state.lastViewportHeight == 4)
    assert(state.lastContentHeight == 6)
    assert(state.offset == 2)
    assert(search.matches.isEmpty)

  test("horizontal scroll state clamps offsets, exposes aliases, and bumps version only on change"):
    val state = ScrollViewState()
    assert(state.offsetX == 0 && state.scrollX == 0 && state.maxScrollX == 0)
    val v0    = state.version
    state.scrollRight(5)
    assert(state.offsetX == 0 && state.version == v0)

    state.contentWidth = 30
    state.viewportWidth = 10
    val v1 = state.version
    assert(v1 > v0)
    assert(state.contentWidth == 30 && state.viewportWidth == 10)
    assert(state.maxScrollX == 20)

    state.scrollRight(7)
    assert(state.scrollX == 7 && state.version > v1)
    val v2 = state.version
    state.scrollRight(99)
    assert(state.scrollX == 20 && state.version > v2)
    val v3 = state.version
    state.scrollRight(5)
    assert(state.scrollX == 20 && state.version == v3)

    state.scrollLeft(8)
    assert(state.scrollX == 12)
    state.scrollLeft(Int.MaxValue)
    assert(state.scrollX == 0)
    state.scrollToX(15)
    assert(state.scrollX == 15)
    state.scrollToX(999)
    assert(state.scrollX == 20)
    state.firstX()
    assert(state.scrollX == 0)
    state.lastX()
    assert(state.scrollX == 20)

    state.scrollToX(3)
    state.scrollByX(Int.MaxValue)
    assert(state.scrollX == 20)

  test("horizontal overflow renders scrollbar on bottom row and shifts content by offsetX"):
    val wideText        = "0123456789abcdefghij"
    val content: Widget =
      (area, buffer) =>
        (0 until area.height).foreach(y => buffer.setString(area.x, area.y + y, wideText, Style.Default))
    val state           = ScrollViewState()
    val view2d          = ScrollView(content, contentHeight = 3, contentWidth = Some(20))

    val b0 = rendered(view2d, state, 10, 4)
    assert(trimmedLines(b0).head == "0123456789")
    assert(b0.get(0, 3).symbol == "█") // horizontal scrollbar thumb at left edge
    assert(state.viewportWidth == 10 && state.contentWidth == 20 && state.maxScrollX == 10)
    val vBefore = state.version
    val _       = rendered(view2d, state, 10, 4)
    assert(state.version == vBefore, "re-rendering an already-clamped 2D state must not bump version")

    state.scrollRight(5)
    val b1 = rendered(view2d, state, 10, 4)
    assert(trimmedLines(b1).head == "56789abcde")

    state.lastX()
    val b2 = rendered(view2d, state, 10, 4)
    assert(trimmedLines(b2).head == "abcdefghij")
    assert(b2.get(9, 3).symbol == "█") // thumb at right edge

  test("dual scrollbars reserve both edges and leave the bottom-right corner clean"):
    val content: Widget =
      (area, buffer) =>
        (0 until area.height).foreach(y => buffer.setString(area.x, area.y + y, s"r$y:0123456789abcdef", Style.Default))
    val state           = ScrollViewState()
    val view2d          = ScrollView(content, contentHeight = 8, contentWidth = Some(19))
    val buffer          = rendered(view2d, state, 10, 4)
    assert(state.lastViewportWidth == 9 && state.lastViewportHeight == 3)
    assert(state.maxScrollX == 10 && state.maxOffset == 5)
    assert(buffer.get(9, 0).symbol == "█") // vertical bar on right edge above corner
    assert(buffer.get(0, 3).symbol == "█") // horizontal bar on bottom edge left of corner
    assert(buffer.get(9, 3) == io.worxbend.tui.core.Cell.Empty)

  test("showHorizontalScrollbar = false hides bottom bar while still scrolling horizontally"):
    val content: Widget =
      (area, buffer) => buffer.setString(area.x, area.y, "0123456789abcdefghij", Style.Default)
    val state           = ScrollViewState()
    val view2d = ScrollView(content, contentHeight = 2, showHorizontalScrollbar = false, contentWidth = Some(20))
    val b0     = rendered(view2d, state, 10, 2)
    assert(state.lastViewportHeight == 2)
    assert(trimmedLines(b0).head == "0123456789")
    assert(b0.get(0, 1).symbol == " ")
    state.scrollRight(10)
    assert(trimmedLines(rendered(view2d, state, 10, 2)).head == "abcdefghij")

  test("horizontal scrolling blanks wide graphemes cut at either viewport edge in the owner's style"):
    val bgStyle         = Style.bg(io.worxbend.tui.core.Color.Blue)
    // "漢"=0..1, "字"=2..3, "漢"=4..5, "字"=6..7
    val content: Widget =
      (area, buffer) => buffer.setString(area.x, area.y, "漢字漢字", bgStyle)
    val state           = ScrollViewState()
    val view2d          = ScrollView(content, contentHeight = 1, contentWidth = Some(8))
    // scroll to offsetX = 1 in a 4-column viewport (plus 1 row for hbar -> area height 2):
    // visible columns are 1..4 -> col 1 is right half of "漢", col 2..3 is "字", col 4 is left half of "漢"
    state.contentWidth = 8
    state.viewportWidth = 4
    state.scrollToX(1)
    val buffer          = rendered(view2d, state, 4, 2)
    assert(buffer.get(0, 0).symbol == " " && buffer.get(0, 0).style == bgStyle)
    assert(buffer.get(1, 0).symbol == "字" && buffer.get(1, 0).style == bgStyle)
    assert(buffer.isContinuation(2, 0))
    assert(buffer.get(3, 0).symbol == " " && buffer.get(3, 0).style == bgStyle)

  test("revealX scrolls horizontally as little as possible"):
    val state = ScrollViewState()
    state.contentWidth = 30
    state.viewportWidth = 10
    state.revealX(15, 4) // ends at 19 -> offsetX = 9
    assert(state.scrollX == 9)
    state.revealX(12, 3) // already visible
    assert(state.scrollX == 9)
    state.revealX(4, 2)
    assert(state.scrollX == 4)

  test("non-positive contentHeight resets horizontal offset and contentWidth too"):
    val state = ScrollViewState()
    state.contentWidth = 20
    state.viewportWidth = 10
    state.scrollToX(5)
    val _     = rendered(ScrollView(tallContent, contentHeight = 0, contentWidth = Some(20)), state, 10, 3)
    assert(state.offset == 0 && state.offsetX == 0 && state.contentWidth == 0)

  test("searched ScrollView rejects extreme document dimensions exceeding MaxSearchCells"):
    val state  = ScrollViewState()
    val search = SearchState()
    search.query = "needle"
    val huge   = ScrollView(tallContent, contentHeight = 10_000, contentWidth = Some(1_000))
    val buffer = Buffer(Rect(0, 0, 20, 5))
    val err    = intercept[IllegalArgumentException](huge.render(buffer.area, buffer, state, search))
    assert(err.getMessage.contains("MaxSearchCells"))
