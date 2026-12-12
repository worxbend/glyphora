package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Style, Widget}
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
