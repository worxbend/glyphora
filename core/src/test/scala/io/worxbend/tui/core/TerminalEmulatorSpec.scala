package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

final class TerminalEmulatorSpec extends AnyFunSuite:

  private val Esc = "\u001b"

  private def renderLines(emu: TerminalEmulator, scrollOffset: Int = 0, showCursor: Boolean = false): Seq[String] =
    val buffer = Buffer(Rect(0, 0, emu.width, emu.height))
    emu.renderTo(buffer.area, buffer, scrollOffset = scrollOffset, showCursor = showCursor)
    (0 until emu.height).map { y =>
      val sb = StringBuilder()
      var x  = 0
      while x < emu.width do
        if !buffer.isContinuation(x, y) then sb.append(buffer.get(x, y).symbol)
        x += 1
      sb.result().stripTrailing()
    }

  test("clamps initial dimensions and scrollback safely"):
    val tiny = TerminalEmulator(0, -5, maxScrollback = -10)
    assert(tiny.width == TerminalEmulator.MinDimension)
    assert(tiny.height == TerminalEmulator.MinDimension)
    assert(tiny.maxScrollback == 0)

    val huge = TerminalEmulator(9999, 9999, maxScrollback = 999_999)
    assert(huge.width == TerminalEmulator.MaxDimension)
    assert(huge.height == TerminalEmulator.MaxDimension)
    assert(huge.maxScrollback == TerminalEmulator.MaxScrollbackLimit)

  test("basic text, C0 controls, and deferred auto-wrap"):
    val emu = TerminalEmulator(5, 3)
    emu.feed("abcde")
    // Deferred wrap keeps cursor on last column until next printable char arrives
    assert(emu.cursor == Position(4, 0))
    emu.feed("f")
    assert(emu.cursor == Position(1, 1))
    emu.feed("\rZ\bY\u000cW\u000bV")
    // Row 0 ("abcde") scrolls into scrollback when VT (\u000b) feeds past row 2; Z\bY overwrites 'f'
    assert(emu.scrollbackSize == 1)
    assert(renderLines(emu) == Seq("Y", " W", "  V"))

  test("tab stops advance to multiples of 8 clamped to width"):
    val emu = TerminalEmulator(12, 1)
    emu.feed("a\tb\tc")
    assert(emu.cursor == Position(11, 0))
    assert(renderLines(emu) == Seq("a       b  c"))

  test("CUP/HVP, relative cursor moves, CNL, CPL, CHA, and VPA"):
    val emu = TerminalEmulator(10, 5)
    emu.feed(s"$Esc[3;4H1$Esc[2;6f2$Esc[2B3$Esc[1A4$Esc[2D5$Esc[1C6")
    assert(emu.cellAt(3, 2).symbol == "1")
    assert(emu.cellAt(5, 1).symbol == "2")
    assert(emu.cellAt(6, 3).symbol == "3")
    assert(emu.cellAt(7, 2).symbol == "4")
    assert(emu.cellAt(6, 2).symbol == "5")
    assert(emu.cellAt(8, 2).symbol == "6")
    emu.feed(s"$Esc[1EA$Esc[2FB$Esc[5GC$Esc[5dD")
    assert(emu.cellAt(0, 3).symbol == "A")
    assert(emu.cellAt(0, 1).symbol == "B")
    assert(emu.cellAt(4, 1).symbol == "C")
    assert(emu.cellAt(5, 4).symbol == "D")

  test("ED 0/1/2/3 and EL 0/1/2 erase properly"):
    val emu = TerminalEmulator(5, 3)
    emu.feed("11111\r\n22222\r\n33333\r\n44444")
    assert(emu.scrollbackSize == 1)

    // Visible screen is ["22222", "33333", "44444"]; EL 0/1/2
    emu.feed(s"$Esc[2;3H$Esc[0K")
    assert(renderLines(emu)(1) == "33")
    emu.feed(s"$Esc[1;2H$Esc[1K")
    assert(renderLines(emu)(0) == "  222")
    emu.feed(s"$Esc[3;2H$Esc[2K")
    assert(renderLines(emu)(2) == "")

    // ED 0 from row 2 col 2
    emu.feed(s"$Esc[1;1H11111\r\n22222\r\n33333")
    emu.feed(s"$Esc[2;3H$Esc[0J")
    assert(renderLines(emu) == Seq("11111", "22", ""))

    // ED 1 through row 2 col 2
    emu.feed(s"$Esc[1;1H11111\r\n22222\r\n33333")
    emu.feed(s"$Esc[2;2H$Esc[1J")
    assert(renderLines(emu) == Seq("", "  222", "33333"))

    // ED 3 clears scrollback only
    assert(emu.scrollbackSize > 0)
    emu.feed(s"$Esc[3J")
    assert(emu.scrollbackSize == 0)
    assert(renderLines(emu) == Seq("", "  222", "33333"))

    // ED 2 clears screen without moving cursor
    emu.feed(s"$Esc[2;4H$Esc[2J")
    assert(emu.cursor == Position(3, 1))
    assert(renderLines(emu) == Seq("", "", ""))

  test("IL, DL, ICH, DCH, ECH, SU, SD, RI, IND, NEL"):
    val emu = TerminalEmulator(6, 4)
    emu.feed("aaaaaa\r\nbbbbbb\r\ncccccc\r\ndddddd")
    emu.feed(s"$Esc[2;1H$Esc[1L")
    assert(renderLines(emu) == Seq("aaaaaa", "", "bbbbbb", "cccccc"))
    emu.feed(s"$Esc[2;1H$Esc[1M")
    assert(renderLines(emu) == Seq("aaaaaa", "bbbbbb", "cccccc", ""))

    emu.feed(s"$Esc[1;2H$Esc[2@")
    assert(renderLines(emu).head == "a  aaa")
    emu.feed(s"$Esc[1;2H$Esc[2P")
    assert(renderLines(emu).head == "aaaa")
    emu.feed(s"$Esc[1;2H$Esc[2X")
    assert(renderLines(emu).head == "a  a")

    emu.feed(s"$Esc[1S")
    assert(renderLines(emu).head == "bbbbbb")
    emu.feed(s"$Esc[1T")
    assert(renderLines(emu).head == "")

    emu.feed(s"$Esc[1;1H${Esc}M")
    assert(renderLines(emu).head == "")
    emu.feed(s"top${Esc}Ebot${Esc}D")
    assert(emu.cursor == Position(6 - 1, 2) || emu.cursor.y == 2)

  test("DECSTBM confines scrolling to margins and skips scrollback when scrollTop > 0"):
    val emu = TerminalEmulator(6, 5)
    emu.feed("head\r\nrow1\r\nrow2\r\nrow3\r\nfoot")
    emu.feed(s"$Esc[2;4r") // 1-based rows 2..4 -> 0-based 1..3
    assert(emu.cursor == Position(0, 0))
    emu.feed(s"$Esc[4;1H\nrow4")
    assert(emu.scrollbackSize == 0)
    assert(renderLines(emu) == Seq("head", "row2", "row3", "row4", "foot"))

    // Reverse index at top margin scrolls region down without affecting header/footer
    emu.feed(s"$Esc[2;1H${Esc}M")
    assert(renderLines(emu) == Seq("head", "", "row2", "row3", "foot"))

  test("saved cursor via ESC 7/8 and CSI s/u"):
    val emu = TerminalEmulator(10, 5)
    emu.feed(s"$Esc[2;5H$Esc[31m${Esc}7$Esc[4;1H$Esc[0m${Esc}8X")
    assert(emu.cellAt(4, 1).symbol == "X")
    assert(emu.cellAt(4, 1).style.fg.contains(Color.Red))

    emu.feed(s"$Esc[3;3H${Esc}[s$Esc[1;1H${Esc}[uY")
    assert(emu.cellAt(2, 2).symbol == "Y")

  test("alternate screen 1049 saves/restores primary screen and cursor without polluting scrollback"):
    val emu          = TerminalEmulator(8, 3)
    emu.feed("p1\r\np2\r\np3")
    emu.feed(s"$Esc[2;3H")
    val beforeCursor = emu.cursor
    emu.feed(s"$Esc[?1049h")
    assert(emu.alternateScreen)
    assert(renderLines(emu) == Seq("", "", ""))
    emu.feed("alt1\r\nalt2\r\nalt3\r\nalt4")
    assert(emu.scrollbackSize == 0)
    emu.feed(s"$Esc[?1049l")
    assert(!emu.alternateScreen)
    assert(emu.cursor == beforeCursor)
    assert(renderLines(emu) == Seq("p1", "p2", "p3"))

  test("modes 47 and 1047 switch alternate screen"):
    val emu = TerminalEmulator(6, 2)
    emu.feed("main")
    emu.feed(s"$Esc[?47hALT$Esc[?47l")
    assert(renderLines(emu).head == "main")
    emu.feed(s"$Esc[?1047h")
    assert(renderLines(emu).head == "")
    emu.feed("hi")
    emu.feed(s"$Esc[?1047l")
    assert(renderLines(emu).head == "main")

  test("scrollback ring buffer evicts oldest lines and renderTo respects scrollOffset"):
    val emu = TerminalEmulator(6, 2, maxScrollback = 3)
    (1 to 6).foreach { i =>
      if i > 1 then emu.feed("\r\n")
      emu.feed(s"L$i")
    }
    assert(emu.scrollbackSize == 3)
    assert(renderLines(emu, scrollOffset = 0) == Seq("L5", "L6"))
    assert(renderLines(emu, scrollOffset = 1) == Seq("L4", "L5"))
    assert(renderLines(emu, scrollOffset = 3) == Seq("L2", "L3"))
    assert(renderLines(emu, scrollOffset = 99) == Seq("L2", "L3"))

  test("DEC private modes ?1, ?7, ?25, and ?2004"):
    val emu = TerminalEmulator(5, 2)
    assert(emu.autoWrap)
    assert(emu.cursorVisible)
    assert(!emu.bracketedPaste)
    assert(!emu.applicationCursor)

    emu.feed(s"$Esc[?1;2004h$Esc[?7;25l")
    assert(emu.applicationCursor)
    assert(emu.bracketedPaste)
    assert(!emu.autoWrap)
    assert(!emu.cursorVisible)

    // With autoWrap off, writing past width overwrites last column
    emu.feed("abcdef")
    assert(renderLines(emu) == Seq("abcdf", ""))

    emu.feed(s"$Esc[?1;2004l$Esc[?7;25h")
    assert(!emu.applicationCursor)
    assert(!emu.bracketedPaste)
    assert(emu.autoWrap)
    assert(emu.cursorVisible)

  test("SGR 16/256/24-bit colors, modifiers, 4:n underlines, and SGR 58"):
    val emu = TerminalEmulator(20, 2)
    emu.feed(s"$Esc[1;31;48;5;200;4:3;58:2::10:20:30mA$Esc[0;38;2;1;2;3mB")
    val a   = emu.cellAt(0, 0).style
    assert(a.modifiers.hasAny(Modifiers.Bold))
    assert(a.fg.contains(Color.Red))
    assert(a.bg.contains(Color.Indexed(200)))
    assert(a.underlineStyle == UnderlineStyle.Curly)
    assert(a.underlineColor.contains(Color.Rgb(10, 20, 30)))

    val b = emu.cellAt(1, 0).style
    assert(!b.modifiers.hasAny(Modifiers.Bold))
    assert(b.fg.contains(Color.Rgb(1, 2, 3)))
    assert(b.bg.isEmpty)
    assert(b.underlineStyle == UnderlineStyle.None)
    assert(b.underlineColor.isEmpty)

  test("OSC 8 allows http/https/mailto, strips controls/bidi, and drops unsafe schemes"):
    val emu = TerminalEmulator(20, 2)
    emu.feed(s"$Esc]8;;https://example.com\u0007A$Esc[0mB$Esc]8;;$Esc\\C")
    assert(emu.cellAt(0, 0).style.link.contains("https://example.com"))
    assert(emu.cellAt(1, 0).style.link.contains("https://example.com"))
    assert(emu.cellAt(2, 0).style.link.isEmpty)

    emu.feed(s"$Esc]8;;mailto:a@b.example$Esc\\M")
    assert(emu.cellAt(3, 0).style.link.contains("mailto:a@b.example"))

    emu.feed(s"$Esc]8;;https://ok.example/\u202e\tfoo$Esc\\S")
    assert(emu.cellAt(4, 0).style.link.contains("https://ok.example/foo"))

    for bad <- Seq("javascript:alert(1)", "JAVASCRIPT:void(0)", "file:///etc/passwd", "data:text/html,hi") do
      emu.feed(s"$Esc]8;;$bad$Esc\\X")
      assert(emu.cellAt(emu.cursor.x - 1, emu.cursor.y).style.link.isEmpty, s"must reject $bad")

  test("OSC 0/2 window title is sanitized and capped"):
    val emu = TerminalEmulator(10, 2)
    emu.feed(s"$Esc]0;hi\u202e\u0009there\u0007")
    assert(emu.title == "hithere")
    emu.feed(s"$Esc]2;" + "x" * 1000 + s"$Esc\\")
    assert(emu.title.length == TerminalEmulator.MaxTitleLength)

  test("wide graphemes, continuation release, and split UTF-16 surrogate pairs"):
    val emu = TerminalEmulator(6, 2)
    emu.feed("漢字x")
    assert(emu.cellAt(0, 0).symbol == "漢")
    assert(emu.cellAt(2, 0).symbol == "字")
    assert(emu.cellAt(4, 0).symbol == "x")

    // Overwriting second column of wide glyph blanks its left half
    emu.feed(s"$Esc[1;2H!")
    assert(emu.cellAt(0, 0).symbol == " ")
    assert(emu.cellAt(1, 0).symbol == "!")

    // Split surrogate pair for 😀 across chunks
    val emoji = "😀"
    val emu2  = TerminalEmulator(6, 1)
    emu2.feed(emoji.take(1))
    emu2.feed(emoji.drop(1))
    assert(emu2.cellAt(0, 0).symbol == emoji)
    assert(emu2.cursor == Position(2, 0))

  test("resize preserves content, pushes overflow to scrollback, and releases clipped wide char"):
    val emu = TerminalEmulator(6, 4)
    emu.feed("ab漢字\r\nr2\r\nr3\r\nr4")
    emu.resize(3, 2)
    assert(emu.width == 3)
    assert(emu.height == 2)
    assert(emu.scrollbackSize == 2)
    assert(renderLines(emu) == Seq("r3", "r4"))
    assert(renderLines(emu, scrollOffset = 2) == Seq("ab", "r2"))

  test("oversized CSI, OSC, DCS, and APC sequences are dropped without hang or OOM"):
    val emu = TerminalEmulator(10, 2)
    for opener <- Seq(s"$Esc[", s"$Esc]", s"${Esc}P", s"${Esc}_") do
      emu.reset()
      emu.feed(opener + "1" * (TerminalEmulator.MaxSequence + 500) + "OK")
      assert(renderLines(emu).exists(_.contains("OK")), s"did not recover after oversized $opener")

    // Huge count parameters clamp safely
    emu.feed(s"$Esc[999999999@$Esc[999999999L$Esc[999999999S")
    assert(emu.cursor.x >= 0 && emu.cursor.x < emu.width)
    assert(emu.cursor.y >= 0 && emu.cursor.y < emu.height)

  test("bidi controls are stripped from printed text"):
    val emu = TerminalEmulator(10, 1)
    emu.feed("a\u202eb\u2066c\u200fd")
    assert(renderLines(emu) == Seq("abcd"))

  test("RIS (ESC c) and reset() restore initial state"):
    val emu    = TerminalEmulator(8, 3)
    emu.feed(s"$Esc]2;Title\u0007$Esc[?1;2004h$Esc[?25lhello\r\nworld\r\n3\r\n4")
    val before = emu.version
    emu.feed(s"${Esc}c")
    assert(emu.version > before)
    assert(emu.title.isEmpty)
    assert(!emu.applicationCursor)
    assert(!emu.bracketedPaste)
    assert(emu.cursorVisible)
    assert(emu.scrollbackSize == 0)
    assert(emu.cursor == Position.Origin)
    assert(renderLines(emu) == Seq("", "", ""))

  test("encodeKey handles navigation, function keys, Ctrl, Alt, Shift+Tab, and application cursor"):
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Up)) == s"$Esc[A")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Up), applicationCursor = true) == s"${Esc}OA")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Down), applicationCursor = true) == s"${Esc}OB")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Right)) == s"$Esc[C")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Left)) == s"$Esc[D")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Home)) == s"$Esc[H")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Home), applicationCursor = true) == s"${Esc}OH")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.End), applicationCursor = true) == s"${Esc}OF")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Insert)) == s"$Esc[2~")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Delete)) == s"$Esc[3~")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.PageUp)) == s"$Esc[5~")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.PageDown)) == s"$Esc[6~")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Backspace)) == "\u007f")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Enter)) == "\r")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.Tab)) == "\t")
    assert(TerminalEmulator.encodeKey(KeyEvent(KeyCode.Tab, KeyModifiers.Shift)) == s"$Esc[Z")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.F(1))) == s"${Esc}OP")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.F(5))) == s"$Esc[15~")
    assert(TerminalEmulator.encodeKey(KeyEvent.of(KeyCode.F(12))) == s"$Esc[24~")
    assert(TerminalEmulator.encodeKey(KeyEvent(KeyCode.Char('a'), KeyModifiers.Ctrl)) == "\u0001")
    assert(TerminalEmulator.encodeKey(KeyEvent(KeyCode.Char('c'), KeyModifiers.Ctrl)) == "\u0003")
    assert(TerminalEmulator.encodeKey(KeyEvent(KeyCode.Char('z'), KeyModifiers.Ctrl)) == "\u001a")
    assert(TerminalEmulator.encodeKey(KeyEvent(KeyCode.Char('x'), KeyModifiers.Alt)) == s"${Esc}x")
    assert(TerminalEmulator.encodeKey(KeyEvent.char('q')) == "q")

  test("encodePaste passes through unbracketed text and strips breakout sequences when bracketed"):
    assert(TerminalEmulator.encodePaste(s"a$Esc[201~b", bracketed = false) == s"a$Esc[201~b")
    assert(TerminalEmulator.encodePaste("hello", bracketed = true) == s"$Esc[200~hello$Esc[201~")
    assert(TerminalEmulator.encodePaste(s"a$Esc[201~b", bracketed = true) == s"$Esc[200~ab$Esc[201~")
    // Nested breakout attempt: ESC[20 + ESC[201~ + 1~
    assert(
      TerminalEmulator.encodePaste(s"x$Esc[20$Esc[201~1~y", bracketed = true) == s"$Esc[200~xy$Esc[201~"
    )
    // 8-bit C1 CSI, leading-zero, parameterized, and nested hybrid breakouts
    assert(TerminalEmulator.encodePaste("a\u009b201~b", bracketed = true) == s"$Esc[200~ab$Esc[201~")
    assert(TerminalEmulator.encodePaste(s"a$Esc[0201~b", bracketed = true) == s"$Esc[200~ab$Esc[201~")
    assert(TerminalEmulator.encodePaste(s"a$Esc[201;1~b", bracketed = true) == s"$Esc[200~ab$Esc[201~")
    assert(TerminalEmulator.encodePaste(s"a\u009b0201;2~b", bracketed = true) == s"$Esc[200~ab$Esc[201~")
    assert(TerminalEmulator.encodePaste(s"x\u009b20$Esc[201~1~y", bracketed = true) == s"$Esc[200~xy$Esc[201~")
    // Stray ESC and C1 controls are stripped in bracketed paste
    assert(TerminalEmulator.encodePaste(s"a\u009b31m${Esc}b", bracketed = true) == s"$Esc[200~a31mb$Esc[201~")
    // Enforces MaxPasteLength bound
    val huge = "x" * (TerminalEmulator.MaxPasteLength + 100)
    val enc  = TerminalEmulator.encodePaste(huge, bracketed = true)
    assert(enc.length == s"$Esc[200~".length + TerminalEmulator.MaxPasteLength + s"$Esc[201~".length)

  test("wide glyph at narrow render area right edge is blanked without leaking into neighbor"):
    val emu    = TerminalEmulator(6, 1)
    emu.feed("ab漢cd")
    val buffer = Buffer(Rect(0, 0, 8, 1))
    buffer.setString(0, 0, "ZZZZZZZZ", Style.Default)
    // area width 3 cuts the wide glyph starting at dx = 2 (columns 2..3)
    emu.renderTo(Rect(0, 0, 3, 1), buffer, showCursor = false)
    assert(buffer.get(0, 0).symbol == "a")
    assert(buffer.get(1, 0).symbol == "b")
    assert(buffer.get(2, 0).symbol == " ")
    assert(!buffer.isContinuation(3, 0))
    assert(buffer.get(3, 0).symbol == "Z")

  test("widening resize with visible scrollback does not throw and clears trailing cells"):
    val emu    = TerminalEmulator(4, 2)
    emu.feed("1111\r\n2222\r\n3333")
    assert(emu.scrollbackSize == 1)
    emu.resize(8, 2)
    val buffer = Buffer(Rect(0, 0, 8, 2))
    buffer.setString(0, 0, "XXXXXXXX", Style.Default)
    buffer.setString(0, 1, "YYYYYYYY", Style.Default)
    emu.renderTo(buffer.area, buffer, scrollOffset = 1, showCursor = false)
    assert(buffer.get(0, 0).symbol == "1")
    assert(buffer.get(3, 0).symbol == "1")
    assert(buffer.get(4, 0).symbol == " ")
    assert(buffer.get(7, 0).symbol == " ")

  test("renderTo handles rects near Int.MaxValue without Int overflow"):
    val emu    = TerminalEmulator(4, 2)
    emu.feed("hi")
    val buffer = Buffer(Rect(0, 0, 4, 2))
    emu.renderTo(Rect(Int.MaxValue - 1, Int.MaxValue - 1, 4, 2), buffer, showCursor = true)
    assert(buffer.get(0, 0).symbol == " ")

  test("malformed or repeated CSI private prefixes are dropped instead of toggling DEC modes"):
    val emu = TerminalEmulator(10, 2)
    emu.feed(s"$Esc[25?l")
    assert(emu.cursorVisible)
    emu.feed(s"$Esc[>1?1049h")
    assert(!emu.alternateScreen)
    emu.feed(s"$Esc[??2004h")
    assert(!emu.bracketedPaste)
    emu.feed(s"$Esc[?1?7l")
    assert(emu.autoWrap)
    assert(!emu.applicationCursor)

  test("ICH and DCH preserve wide-glyph invariants at shift boundaries"):
    // ICH pushes left half of wide glyph into cols - 1 -> blanks cols - 1
    val emu1 = TerminalEmulator(6, 1)
    emu1.feed("abcd漢")
    emu1.feed(s"$Esc[1;1H$Esc[1@")
    assert(emu1.cellAt(5, 0).symbol == " ")
    assert(renderLines(emu1).head == " abcd")

    // ICH at the left half of an intact wide glyph shifts both halves right intact
    val emu2 = TerminalEmulator(6, 1)
    emu2.feed("漢x")
    emu2.feed(s"$Esc[1;1H$Esc[1@")
    assert(emu2.cellAt(0, 0).symbol == " ")
    assert(emu2.cellAt(1, 0).symbol == "漢")
    assert(emu2.cellAt(3, 0).symbol == "x")
    assert(renderLines(emu2).head == " 漢x")

    // DCH where at + n is the left half of an intact wide glyph shifts both halves left intact
    val emu3 = TerminalEmulator(6, 1)
    emu3.feed("a漢x")
    emu3.feed(s"$Esc[1;1H$Esc[1P")
    assert(emu3.cellAt(0, 0).symbol == "漢")
    assert(emu3.cellAt(2, 0).symbol == "x")
    assert(renderLines(emu3).head == "漢x")

    // DCH splitting a wide glyph clears the orphaned continuation cell cleanly
    val emu4 = TerminalEmulator(6, 1)
    emu4.feed("漢x")
    emu4.feed(s"$Esc[1;1H$Esc[1P")
    assert(emu4.cellAt(0, 0).symbol == " ")
    assert(emu4.cellAt(1, 0).symbol == "x")

  test("recycled rows after scrollRegionUp keep primary scrollback rows completely isolated"):
    val emu   = TerminalEmulator(8, 4, maxScrollback = 10)
    emu.feed(s"$Esc[31m漢A$Esc[0m\r\n")
    emu.feed(s"$Esc[32m字B$Esc[0m\r\n")
    emu.feed(s"$Esc[33mrow3$Esc[0m\r\n")
    emu.feed(s"$Esc[34mrow4$Esc[0m")
    // Scroll up 1 row, then 2 rows, then overwrite newly exposed screen rows heavily
    emu.feed(s"$Esc[1S")
    emu.feed(s"$Esc[4;1H$Esc[44mNEW1____$Esc[0m")
    emu.feed(s"$Esc[2S")
    emu.feed(s"$Esc[3;1H$Esc[45mNEW2____$Esc[0m")
    emu.feed(s"$Esc[4;1H$Esc[46mNEW3____$Esc[0m")
    assert(emu.scrollbackSize == 3)
    assert(renderLines(emu, scrollOffset = 3).take(3) == Seq("漢A", "字B", "row3"))
    val sbBuf = Buffer(Rect(0, 0, 8, 3))
    emu.renderTo(sbBuf.area, sbBuf, scrollOffset = 3, showCursor = false)
    assert(sbBuf.get(0, 0).symbol == "漢")
    assert(sbBuf.get(0, 0).style.fg.contains(Color.Red))
    assert(sbBuf.isContinuation(1, 0))
    assert(sbBuf.get(0, 1).symbol == "字")
    assert(sbBuf.get(0, 1).style.fg.contains(Color.Green))
    assert(sbBuf.get(0, 2).style.fg.contains(Color.Yellow))
    assert(sbBuf.get(0, 0).style.bg.isEmpty)

  test("recycled rows clear cleanly on alternate screen, DECSTBM regions, and zero scrollback"):
    // Alternate screen: single, multi-row, and full-region SU/SD with wide glyphs and bg style
    val alt = TerminalEmulator(6, 4, maxScrollback = 10)
    alt.feed(s"$Esc[?1049h")
    alt.feed("漢1\r\n字2\r\n33\r\n44")
    alt.feed(s"$Esc[41m$Esc[2S$Esc[0m")
    assert(alt.scrollbackSize == 0)
    assert(renderLines(alt) == Seq("33", "44", "", ""))
    assert(alt.cellAt(0, 2).style.bg.contains(Color.Red))
    assert(alt.cellAt(1, 2).symbol == " ")
    alt.feed(s"$Esc[42m$Esc[2T$Esc[0m")
    assert(renderLines(alt) == Seq("", "", "33", "44"))
    assert(alt.cellAt(0, 0).style.bg.contains(Color.Green))
    alt.feed(s"$Esc[9S")
    assert(renderLines(alt) == Seq("", "", "", ""))

    // DECSTBM inner margin: multi-row SU/SD/IL/DL keep header/footer and do not push scrollback
    val margin = TerminalEmulator(6, 5, maxScrollback = 10)
    margin.feed("HEAD\r\n漢a\r\n字b\r\ncc\r\nFOOT")
    margin.feed(s"$Esc[2;4r")
    margin.feed(s"$Esc[2S")
    assert(margin.scrollbackSize == 0)
    assert(renderLines(margin) == Seq("HEAD", "cc", "", "", "FOOT"))
    margin.feed(s"$Esc[2;1HNEW1\r\nNEW2")
    margin.feed(s"$Esc[2T")
    assert(renderLines(margin) == Seq("HEAD", "", "", "NEW1", "FOOT"))
    margin.feed(s"$Esc[2;1H$Esc[1M")
    assert(renderLines(margin) == Seq("HEAD", "", "NEW1", "", "FOOT"))
    margin.feed(s"$Esc[2;1H$Esc[2L")
    assert(renderLines(margin) == Seq("HEAD", "", "", "", "FOOT"))

    // maxScrollback == 0 on primary screen: recycles without retaining history
    val noSb = TerminalEmulator(6, 4, maxScrollback = 0)
    noSb.feed("漢a\r\n字b\r\ncc\r\ndd")
    noSb.feed(s"$Esc[2S")
    assert(noSb.scrollbackSize == 0)
    assert(renderLines(noSb) == Seq("cc", "dd", "", ""))
    noSb.feed(s"$Esc[1T")
    assert(renderLines(noSb) == Seq("", "cc", "dd", ""))
