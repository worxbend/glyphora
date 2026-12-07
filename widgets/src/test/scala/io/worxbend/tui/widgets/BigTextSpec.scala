package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class BigTextSpec extends AnyFunSuite:

  test("big text renders the 3x5 glyphs"):
    assert(
      trimmedLines(rendered(BigText("HI"), 8, 5)) == Seq(
        "█ █ ███",
        "█ █  █",
        "███  █",
        "█ █  █",
        "█ █ ███",
      )
    )

  test("big text maps lowercase to uppercase and skips unknown glyphs"):
    val lower = rendered(BigText("hi"), 8, 5)
    val upper = rendered(BigText("HI"), 8, 5)
    assert(upper.diff(lower).isEmpty)
    assert(trimmedLines(rendered(BigText("~"), 4, 5)).forall(_.isEmpty))

  test("BigText.widthAt matches the rendered footprint"):
    assert(BigText("HI").widthAt(BigText.GlyphHeight).contains(7))
    assert(BigText("").widthAt(BigText.GlyphHeight).contains(0))

  test("a supplementary character is one blank glyph, so the next letter stays put"):
    val rocket = new String(Character.toChars(0x1f680))
    assert(rocket.length == 2)
    assert(BigText(rocket).widthAt(1).contains(BigText.GlyphWidth))
    val buffer = rendered(BigText(rocket + "A"), 12, 5)
    assert(buffer.get(BigText.GlyphWidth + 1, 0).symbol == "█")
