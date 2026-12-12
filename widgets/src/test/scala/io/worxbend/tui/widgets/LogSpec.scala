package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Line, Modifiers, Rect, Style}
import io.worxbend.tui.testsupport.BufferAssertions.trimmedLines

import org.scalatest.funsuite.AnyFunSuite

final class LogSpec extends AnyFunSuite:

  private def filled(lines: Int): LogState =
    val state = LogState()
    (1 to lines).foreach(n => state.append(s"line $n"))
    state

  test("the log follows the tail by default"):
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, filled(5))
    assert(trimmedLines(buffer) == Seq("line 3", "line 4", "line 5"))

  test("scrolling up detaches follow; scrolling back to the bottom re-attaches"):
    val state  = filled(5)
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state) // establishes offset = 2
    state.scrollUp(2)
    assert(!state.follow)
    val detached = Buffer(Rect(0, 0, 10, 3))
    Log().render(detached.area, detached, state)
    assert(trimmedLines(detached) == Seq("line 1", "line 2", "line 3"))
    state.append("line 6") // arrives while detached: view must not move
    val stillDetached = Buffer(Rect(0, 0, 10, 3))
    Log().render(stillDetached.area, stillDetached, state)
    assert(trimmedLines(stillDetached) == Seq("line 1", "line 2", "line 3"))
    state.scrollDown(9)
    assert(state.follow)

  test("scrollDown(Int.MaxValue) from a positive offset lands on the tail and re-attaches follow"):
    val state  = filled(100)
    val buffer = Buffer(Rect(0, 0, 10, 10))
    Log().render(buffer.area, buffer, state)
    state.scrollUp(85)
    state.scrollDown(Int.MaxValue)
    assert(state.follow)
    assert(state.offset == 90)

  test("scrollUp(Int.MinValue) does not wrap the offset negative"):
    val state  = filled(100)
    val buffer = Buffer(Rect(0, 0, 10, 10))
    Log().render(buffer.area, buffer, state)
    state.scrollUp(85)
    state.scrollUp(Int.MinValue)
    assert(state.windowTop(10) == 90)

  test("the ring drops the oldest lines past the cap"):
    val state  = LogState(maxLines = 3)
    (1 to 5).foreach(n => state.append(s"line $n"))
    assert(state.size == 3)
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state)
    assert(trimmedLines(buffer) == Seq("line 3", "line 4", "line 5"))

  test("styled lines keep their span styles in the log"):
    val state  = LogState()
    state.append(Line.styled("err", Style.Default.bold))
    val buffer = Buffer(Rect(0, 0, 5, 1))
    Log().render(buffer.area, buffer, state)
    assert(buffer.get(0, 0).style.modifiers.hasAny(Modifiers.Bold))

  test("a chunk containing embedded newlines is split into separate lines, not one row with them dropped"):
    // the ordinary way a Log gets content is a raw chunk from a process or a socket, which routinely spans several
    // lines; `\n` is a zero-width control character (see CharWidth), so treating the whole chunk as one Line would
    // silently drop every embedded newline rather than wrap or reject it.
    val state  = LogState()
    state.append("alpha\nbeta")
    state.append("gamma\ndelta")
    state.append("eps")
    assert(state.size == 5)
    val buffer = Buffer(Rect(0, 0, 10, 5))
    Log().render(buffer.area, buffer, state)
    assert(trimmedLines(buffer) == Seq("alpha", "beta", "gamma", "delta", "eps"))

  test("a trailing newline appends a trailing blank line rather than being dropped"):
    val state = LogState()
    state.append("alpha\n")
    assert(state.size == 2)

  test("a CRLF chunk splits clean, with no trailing carriage return on either line"):
    val state  = LogState()
    state.append("alpha\r\nbeta")
    val buffer = Buffer(Rect(0, 0, 10, 2))
    Log().render(buffer.area, buffer, state)
    assert(trimmedLines(buffer) == Seq("alpha", "beta"))

  test("scrollToTop detaches follow and draws the oldest line in the first row"):
    val state  = filled(5)
    Log().render(Rect(0, 0, 10, 3), Buffer(Rect(0, 0, 10, 3)), state)
    state.scrollToTop()
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state)
    assert(!state.follow)
    assert(trimmedLines(buffer) == Seq("line 1", "line 2", "line 3"))

  test("followTail after a scrollUp pins the window to the newest lines"):
    val state  = filled(5)
    Log().render(Rect(0, 0, 10, 3), Buffer(Rect(0, 0, 10, 3)), state)
    state.scrollUp(2)
    state.followTail()
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state)
    assert(state.follow)
    assert(trimmedLines(buffer) == Seq("line 3", "line 4", "line 5"))

  test("scrollUp while following after new lines are appended scrolls back from the tail, not the stale offset"):
    val state  = filled(3)
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state) // establishes offset = 0, lastViewportHeight = 3
    (4 to 10).foreach(n => state.append(s"line $n"))
    state.scrollUp(2)
    assert(!state.follow)
    assert(state.offset == 5)
    val scrolled = Buffer(Rect(0, 0, 10, 3))
    Log().render(scrolled.area, scrolled, state)
    assert(trimmedLines(scrolled) == Seq("line 6", "line 7", "line 8"))

  test("scrollDown while following resolves to the tail instead of advancing from a stale offset"):
    val state  = filled(3)
    val buffer = Buffer(Rect(0, 0, 10, 3))
    Log().render(buffer.area, buffer, state)
    (4 to 10).foreach(n => state.append(s"line $n"))
    state.scrollDown(2)
    assert(state.follow)
    assert(state.offset == 7)

  test("reveal does not overflow Int or produce a negative offset on huge viewports"):
    val state = filled(20)
    state.follow = false
    state.offset = 1
    state.lastViewportHeight = Int.MaxValue
    state.reveal(10)
    assert(state.offset == 1)

    state.offset = -5
    state.lastViewportHeight = 10
    state.reveal(8)
    assert(state.offset == 0)
