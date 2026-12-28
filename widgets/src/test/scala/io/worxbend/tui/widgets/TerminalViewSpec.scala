package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Modifiers, Rect, Style, TerminalEmulator}
import io.worxbend.tui.testsupport.BufferAssertions.trimmedLines

import org.scalatest.funsuite.AnyFunSuite

final class TerminalViewSpec extends AnyFunSuite:

  test("renders live viewport, scrollback offsets, and cursor highlight"):
    val emu   = TerminalEmulator(10, 3)
    emu.feed("line1\r\nline2\r\nline3\r\nline4\r\nline5")
    val state = TerminalViewState(emu)

    val live = Buffer(Rect(0, 0, 10, 3))
    TerminalView().render(live.area, live, state)
    assert(trimmedLines(live) == Seq("line3", "line4", "line5"))
    assert(live.get(emu.cursor.x, emu.cursor.y).style.modifiers.hasAny(Modifiers.Reverse))

    val v0 = state.version
    state.scrollUp(2)
    assert(state.version > v0)
    assert(state.scrollOffset == 2)

    val scrolled = Buffer(Rect(0, 0, 10, 3))
    TerminalView().render(scrolled.area, scrolled, state)
    assert(trimmedLines(scrolled) == Seq("line1", "line2", "line3"))
    // Cursor is hidden while scrolled back into history
    assert(!scrolled.get(emu.cursor.x, emu.cursor.y).style.modifiers.hasAny(Modifiers.Reverse))

    state.scrollToBottom()
    assert(state.scrollOffset == 0)

  test("clips safely into tiny and empty areas without resizing emulator by default"):
    val emu   = TerminalEmulator(10, 4)
    emu.feed("abcdefghij\r\n1234567890")
    val state = TerminalViewState(emu)

    val empty = Buffer(Rect(0, 0, 0, 0))
    TerminalView().render(empty.area, empty, state)
    assert(emu.width == 10 && emu.height == 4)

    val tiny = Buffer(Rect(0, 0, 3, 1))
    TerminalView().render(tiny.area, tiny, state)
    assert(trimmedLines(tiny) == Seq("abc"))
    assert(emu.width == 10 && emu.height == 4)

  test("applies unfocusedStyle and hides cursor when unfocused"):
    val emu   = TerminalEmulator(6, 2)
    emu.feed("hi")
    val state = TerminalViewState(emu)
    val opts  = TerminalViewOptions(focused = false, unfocusedStyle = Style.fg(Color.BrightBlack))
    val buf   = Buffer(Rect(0, 0, 6, 2))
    TerminalView(opts).render(buf.area, buf, state)
    assert(buf.get(0, 0).style.fg.contains(Color.BrightBlack))
    assert(!buf.get(emu.cursor.x, emu.cursor.y).style.modifiers.hasAny(Modifiers.Reverse))

  test("version tracks emulator mutations and scroll clamping works"):
    val emu   = TerminalEmulator(5, 2)
    val state = TerminalViewState(emu)
    val v0    = state.version
    emu.feed("a\r\nb\r\nc")
    assert(state.version > v0)
    state.scrollOffset = 999
    assert(state.scrollOffset == 1)
    state.scrollOffset = -5
    assert(state.scrollOffset == 0)
