package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, GlyphSupport, KeyCode, KeyEvent, KeyModifiers, Rect}
import io.worxbend.tui.testsupport.FuzzHarness

import org.scalatest.funsuite.AnyFunSuite

final class WidgetsFuzzSpec extends AnyFunSuite:

  test("fuzz MarkdownParser parse and layout on arbitrary Markdown/Unicode/ANSI text"):
    FuzzHarness.check("MarkdownParser", iterations = 300) { gen =>
      val input   = if gen.nextBoolean() then gen.nextUnicodeString(48) else gen.nextAnsiString(32)
      val width   = gen.nextIntBetween(0, 80)
      val options = MarkdownOptions()
      val _       = MarkdownParser.parse(input, MarkdownTheme(), options, width)
    }

  test("fuzz Histogram.fromValues on NaN, Infinity, -0.0, and extreme values"):
    FuzzHarness.check("Histogram.fromValues", iterations = 400) { gen =>
      val count   = gen.nextIntBetween(0, 32)
      val values  = Vector.fill(count)(gen.nextDoubleSpecial())
      val buckets = gen.nextIntBetween(1, 20)
      val result  = Histogram.fromValues(values, buckets)
      assert(result.forall(_.count >= 0))
    }

  test("fuzz SubCellBlitter across blitters, glyph floors, and edge rects"):
    val blitters = IndexedSeq(
      ImageBlitter.Auto,
      ImageBlitter.HalfBlock,
      ImageBlitter.Quadrant,
      ImageBlitter.Sextant,
      ImageBlitter.Octant,
    )
    val floors   = IndexedSeq(GlyphSupport.Ascii, GlyphSupport.BoxDrawing, GlyphSupport.Full)
    FuzzHarness.check("SubCellBlitter", iterations = 250) { gen =>
      val img  = gen.nextRgbaImage(maxDim = 16)
      val area = gen.nextRect(maxCoord = 4, maxDim = 16)
      val buf  = Buffer(Rect(0, 0, area.x + area.width + 1, area.y + area.height + 1))
      SubCellBlitter.render(
        img,
        area,
        buf,
        gen.choose(blitters),
        gen.choose(floors),
      )
    }

  private def assertValidTextAreaState(state: TextAreaState): Unit =
    val lines   = state.value.split("\n", -1)
    assert(state.lineCount == lines.length, s"lineCount ${state.lineCount} != split length ${lines.length}")
    assert(state.caret.line >= 0 && state.caret.line < state.lineCount, s"caret line out of bounds: ${state.caret}")
    val lineLen = GraphemeEdit.clustersOf(lines(state.caret.line)).size
    assert(
      state.caret.column >= 0 && state.caret.column <= lineLen,
      s"caret column ${state.caret.column} out of [0, $lineLen] on line ${state.caret.line}",
    )
    state.selection.foreach { range =>
      assert(range.start.line >= 0 && range.start.line < state.lineCount)
      assert(range.end.line >= 0 && range.end.line < state.lineCount)
      val startLen = GraphemeEdit.clustersOf(lines(range.start.line)).size
      val endLen   = GraphemeEdit.clustersOf(lines(range.end.line)).size
      assert(range.start.column >= 0 && range.start.column <= startLen)
      assert(range.end.column >= 0 && range.end.column <= endLen)
    }

  test("fuzz TextArea Vim modal transitions maintain valid caret, selection, and mode invariants"):
    val vimKeys  = IndexedSeq(
      'i', 'a', 'o', 'O', 'v', 'd', 'y', 'p', 'u', 'x', 'h', 'j', 'k', 'l', 'w', 'b', '0', '$', 'g', 'G', 'q',
    )
    val navCodes = IndexedSeq(
      KeyCode.Escape,
      KeyCode.Left,
      KeyCode.Right,
      KeyCode.Up,
      KeyCode.Down,
      KeyCode.Home,
      KeyCode.End,
      KeyCode.Enter,
    )
    FuzzHarness.check("TextArea.vimModal", iterations = 300) { gen =>
      val lineCount = gen.nextIntBetween(1, 8)
      val initial = Vector.fill(lineCount)(if gen.nextInt(4) == 0 then "" else gen.nextUnicodeString(12)).mkString("\n")
      val state   = TextAreaState(initial)
      val editable = gen.nextBoolean()
      val steps    = gen.nextIntBetween(1, 40)
      var s        = 0
      while s < steps do
        val event  = gen.nextInt(5) match
          case 0 => KeyEvent(gen.choose(navCodes), KeyModifiers.None)
          case 1 => KeyEvent(KeyCode.Char(gen.choose(vimKeys).toInt), KeyModifiers.Ctrl)
          case _ => KeyEvent(KeyCode.Char(gen.choose(vimKeys).toInt), KeyModifiers.None)
        val before = state.value
        val prev   = state.vimMode
        val used   = state.handleVimKey(event, autoIndent = gen.nextBoolean(), editable = editable)
        if !editable then assert(state.value == before, s"read-only Vim mutated text on $event")
        if prev == VimMode.Insert && event.code == KeyCode.Escape then
          assert(used && state.vimMode == VimMode.Normal, "Escape in Insert mode must return to Normal")
        if prev == VimMode.Visual && (
            event.code == KeyCode.Escape ||
              (event.code == KeyCode.Char('v'.toInt) && event.modifiers == KeyModifiers.None)
          )
        then assert(used && state.vimMode == VimMode.Normal && state.selection.isEmpty)
        if prev == VimMode.Insert && !used && editable then
          event.code match
            case KeyCode.Char(c) if !event.modifiers.hasAny(KeyModifiers.Ctrl) => state.insert(c.toChar.toString)
            case KeyCode.Enter                                                 => state.newline()
            case _                                                             => ()
        assertValidTextAreaState(state)
        s += 1
    }

  test("fuzz TextArea.findMatchingBracket preserves bounds, pair validity, symmetry, and maxScan"):
    val alphabet = IndexedSeq("(", ")", "[", "]", "{", "}", "a", " ", "漢", "😀")
    val matching = Map('(' -> ')', '[' -> ']', '{' -> '}')
    FuzzHarness.check("TextArea.findMatchingBracket", iterations = 400) { gen =>
      val lineCount = gen.nextIntBetween(1, 8)
      val lines     = Vector.fill(lineCount) {
        val len = gen.nextIntBetween(0, 20)
        Vector.fill(len)(gen.choose(alphabet))
      }
      val caretLine = gen.nextIntBetween(-1, lineCount)
      val maxCol    = if caretLine >= 0 && caretLine < lineCount then lines(caretLine).size + 1 else 2
      val caretCol  = gen.nextIntBetween(-1, maxCol)
      val caret     = TextPosition(caretLine, caretCol)
      val maxScan   = gen.nextInt(5) match
        case 0 => 0
        case 1 => -gen.nextIntBetween(1, 10)
        case 2 => gen.nextIntBetween(1, 12)
        case _ => TextArea.MaxBracketScan

      val result = TextArea.findMatchingBracket(lines, caret, maxScan)
      if maxScan <= 0 then assert(result.isEmpty, s"maxScan=$maxScan must return None")
      result.foreach { case (openPos, closePos) =>
        assert(openPos.line >= 0 && openPos.line < lines.size)
        assert(closePos.line >= 0 && closePos.line < lines.size)
        assert(openPos.column >= 0 && openPos.column < lines(openPos.line).size)
        assert(closePos.column >= 0 && closePos.column < lines(closePos.line).size)
        val openBeforeClose =
          openPos.line < closePos.line || (openPos.line == closePos.line && openPos.column < closePos.column)
        assert(openBeforeClose, s"pair not in document order: ($openPos, $closePos)")
        val openCh          = lines(openPos.line)(openPos.column)
        val closeCh         = lines(closePos.line)(closePos.column)
        assert(openCh.length == 1 && matching.get(openCh.charAt(0)).contains(closeCh.charAt(0)))
        val adjacent        =
          openPos == caret || closePos == caret ||
            (openPos.line == caret.line && openPos.column == caret.column - 1) ||
            (closePos.line == caret.line && closePos.column == caret.column - 1)
        assert(adjacent, s"matched pair ($openPos, $closePos) not adjacent to caret $caret")
        // Symmetry: placing caret directly on openPos must recover the exact same pair.
        assert(TextArea.findMatchingBracket(lines, openPos, maxScan).contains((openPos, closePos)))
      }

      // Bounded scan guarantee: pair separated by more than scanLimit chars returns None.
      val scanLimit = gen.nextIntBetween(1, 64)
      val farText   = "(" + ("x" * (scanLimit + 2)) + ")"
      val farLines  = Vector(GraphemeEdit.clustersOf(farText))
      assert(TextArea.findMatchingBracket(farLines, TextPosition(0, 0), scanLimit).isEmpty)
    }

  test("fuzz TextAreaState.toggleLineComment maintains caret bounds and restores exact text on undo"):
    val prefixes = IndexedSeq("// ", "# ", "-- ", ";", "")
    FuzzHarness.check("TextArea.toggleLineComment", iterations = 300) { gen =>
      val lineCount = gen.nextIntBetween(1, 10)
      val lines     = Vector.fill(lineCount) {
        gen.nextInt(5) match
          case 0 => ""
          case 1 => " " * gen.nextIntBetween(1, 4)
          case 2 => (" " * gen.nextIntBetween(0, 4)) + "// " + gen.nextAsciiString(8)
          case _ => (" " * gen.nextIntBetween(0, 4)) + gen.nextUnicodeString(8)
      }
      val state     = TextAreaState(lines.mkString("\n"))
      val prefix    = gen.choose(prefixes)
      val stored    = state.value.split("\n", -1)
      val before    = state.value

      val l1 = gen.nextIntBetween(0, stored.length - 1)
      val c1 = gen.nextIntBetween(0, GraphemeEdit.clustersOf(stored(l1)).size)
      state.moveTo(TextPosition(l1, c1), select = false)
      if gen.nextBoolean() then
        val l2 = gen.nextIntBetween(0, stored.length - 1)
        val c2 = gen.nextIntBetween(0, GraphemeEdit.clustersOf(stored(l2)).size)
        state.moveTo(TextPosition(l2, c2), select = true)

      val hadSelection = state.selection.isDefined
      state.toggleLineComment(prefix)
      assertValidTextAreaState(state)
      if prefix.isEmpty then assert(state.value == before, "empty prefix must be a no-op")
      else if state.value != before then
        state.undo()
        assertValidTextAreaState(state)
        assert(state.value == before, s"undo did not restore original text after toggleLineComment('$prefix')")
      else if hadSelection then assertValidTextAreaState(state)
    }
