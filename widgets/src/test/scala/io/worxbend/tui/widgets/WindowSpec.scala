package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Color, Position, Rect, Style}
import io.worxbend.tui.testsupport.BufferAssertions.{lines, rendered}

import org.scalatest.funsuite.AnyFunSuite

final class WindowSpec extends AnyFunSuite:

  test("the frame carries the title and a resize grip in its bottom-right corner"):
    val buffer = rendered(Window("Notes"), WindowStack().window(0, 0, 12, 4), 12, 4)
    assert(
      lines(buffer) == Seq(
        "┌ Notes ───┐",
        "│          │",
        "│          │",
        "└──────────◢",
      )
    )

  test("arrange mode is announced in the title"):
    val state = WindowStack().window(0, 0, 20, 3)
    state.mode = WindowMode.Moving
    assert(lines(rendered(Window("Notes"), state, 20, 3)).head.startsWith("┌ Notes · move "))
    state.mode = WindowMode.Resizing
    assert(lines(rendered(Window("Notes"), state, 20, 3)).head.startsWith("┌ Notes · resize "))

  test("moving and resizing change the rect; a resize never shrinks below the minimum"):
    val state = WindowStack().window(2, 3, 20, 6)
    state.moveBy(5, -1)
    assert(state.rect == Rect(7, 2, 20, 6))
    state.resizeBy(-30, -30)
    assert(state.rect == Rect(7, 2, WindowState.MinWidth, WindowState.MinHeight))

  test("a drag moves (or resizes) by how far the pointer travelled since the press"):
    val state = WindowStack().window(2, 3, 20, 6)
    state.startDrag(Position(10, 3), resizing = false)
    state.dragTo(Position(15, 5))
    assert(state.rect == Rect(7, 5, 20, 6))
    state.dragTo(Position(12, 3))
    assert(state.rect == Rect(4, 3, 20, 6))
    state.endDrag()
    state.dragTo(Position(40, 40))
    assert(state.rect == Rect(4, 3, 20, 6))
    state.startDrag(Position(23, 8), resizing = true)
    state.dragTo(Position(25, 10))
    assert(state.rect == Rect(4, 3, 22, 8))

  test("settled bounds clamp batched moves, resizes, reversed drags and tiny stack resizes"):
    val state = WindowStack().window(2, 1, 16, 5)
    state.settle(io.worxbend.tui.core.Size(40, 12))
    state.moveBy(Int.MaxValue, Int.MinValue)
    assert(state.rect == Rect(24, 0, 16, 5))
    state.moveBy(-1, 1)
    assert(state.rect == Rect(23, 1, 16, 5))
    state.startDrag(Position(26, 1), resizing = false)
    state.dragTo(Position(39, 1))
    assert(state.rect.x == 24)
    state.dragTo(Position(38, 1))
    assert(state.rect.x == 23)
    state.settle(io.worxbend.tui.core.Size(30, 12))
    assert(state.rect.x == 14)
    state.dragTo(Position(37, 1))
    assert(state.rect.x == 13)
    state.endDrag()
    state.settle(io.worxbend.tui.core.Size(40, 12))
    state.resizeBy(Int.MaxValue, Int.MaxValue)
    assert(state.rect == Rect(0, 0, 40, 12))
    state.resizeBy(-1, -1)
    assert(state.rect == Rect(0, 0, 39, 11))
    state.settle(io.worxbend.tui.core.Size(3, 1))
    assert(state.rect == Rect(0, 0, 3, 1))

  test("raise puts a window above every window of its stack raised before it"):
    val desk = WindowStack()
    val a    = desk.window(0, 0, 10, 4)
    val b    = desk.window(0, 0, 10, 4)
    b.raise()
    a.raise()
    assert(a.z > b.z)

  test("each stack keeps its own order, so one stack's raises never reach another's"):
    val first  = WindowStack()
    val second = WindowStack()
    first.window(0, 0, 10, 4).raise()
    first.window(0, 0, 10, 4).raise()
    val lone   = second.window(0, 0, 10, 4)
    lone.raise()
    assert(lone.z == 1L)

  test("inner is the area inside the frame"):
    assert(Window("x").inner(Rect(3, 2, 10, 5)) == Rect(4, 3, 8, 3))
    assert(Window("x").inner(Rect(3, 2, 2, 2)) == Rect(4, 3, 0, 0))

  test("window style clears the interior and layers into border and title styles"):
    val base        = Style.Default.withBg(Color.Blue).withFg(Color.White)
    val borderStyle = Style.Default.withFg(Color.Cyan)
    val titleStyle  = Style.Default.bold
    val window      = Window("Notes", style = base, borderStyle = borderStyle, titleStyle = titleStyle)
    val buffer      = rendered(window, WindowStack().window(0, 0, 12, 4), 12, 4)
    assert(buffer.get(2, 2).style == base)
    assert(buffer.get(0, 1).style == base.patch(borderStyle))
    assert(buffer.get(3, 0).style == base.patch(borderStyle).patch(base.patch(titleStyle)))
