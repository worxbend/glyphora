package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.scalatest.funsuite.AnyFunSuite

/** [[FrameText]]'s two readings of a buffer: full-width rows, and lines with trailing blanks stripped. */
final class FrameTextSpec extends AnyFunSuite:

  private def bufferWith(width: Int, x: Int, text: String): Buffer =
    val buffer = Buffer(Rect(0, 0, width, 1))
    buffer.setString(x, 0, text, Style.Default)
    buffer

  test("lines strips the trailing blanks of a row but keeps its interior run"):
    val interior = " " * 1000
    val buffer   = bufferWith(2002, 0, s"a${interior}b")
    assert(FrameText.lines(buffer) == Seq(s"a${interior}b"))

  test("rows keeps the trailing blanks, so every row spans the full width"):
    val buffer = bufferWith(5, 0, "ab")
    assert(FrameText.rows(buffer) == Seq("ab   "))

  test("an all-blank row reads as an empty line"):
    assert(FrameText.lines(Buffer(Rect(0, 0, 4, 2))) == Seq("", ""))

  test("a wide grapheme followed by blanks keeps the grapheme and drops the blanks"):
    val buffer = bufferWith(6, 1, "世")
    assert(FrameText.lines(buffer) == Seq(" 世"))
