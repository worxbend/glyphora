package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, GlyphSupport, Rect}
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
