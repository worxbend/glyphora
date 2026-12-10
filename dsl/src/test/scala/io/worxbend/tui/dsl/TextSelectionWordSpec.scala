package io.worxbend.tui.dsl

import org.scalatest.funsuite.AnyFunSuite

/** `TextSelection.wordColumns`: the cell span a double click selects, on rows of one grapheme per cell. */
final class TextSelectionWordSpec extends AnyFunSuite:

  private val ascii = Vector("a", "b", " ", "c")

  test("a click inside an ASCII word selects the whole word"):
    assert(TextSelection.wordColumns(ascii, 0) == Some((0, 1)))

  test("a click on whitespace selects just that cell"):
    assert(TextSelection.wordColumns(ascii, 2) == Some((2, 2)))

  test("a column left of the row is None"):
    assert(TextSelection.wordColumns(ascii, -1) == None)

  test("a column past the row's end is None"):
    assert(TextSelection.wordColumns(ascii, 4) == None)

  test("an empty row is None"):
    assert(TextSelection.wordColumns(Vector.empty, 0) == None)

  test("a row of only continuation cells has no text to select"):
    assert(TextSelection.wordColumns(Vector(""), 0) == None)

  test("a click on the trailing half of a wide character selects the word it belongs to, continuation cells included"):
    val wide = Vector("日", "", "本", "", " ", "x")
    assert(TextSelection.wordColumns(wide, 1) == TextSelection.wordColumns(wide, 0))

  test("a word ending in a wide character extends over its continuation cell"):
    assert(TextSelection.wordColumns(Vector("日", "", " "), 0) == Some((0, 1)))

  test("a combining cluster counts as one cell of its word"):
    assert(TextSelection.wordColumns(Vector("é", "t"), 0) == Some((0, 1)))

  test("punctuation between words is not part of either word"):
    assert(TextSelection.wordColumns(Vector("a", ",", "b"), 0) == Some((0, 0)))
