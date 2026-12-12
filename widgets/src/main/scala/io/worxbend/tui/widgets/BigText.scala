package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, CharWidth, Measured, Rect, Style, Widget}

/** Large banner text drawn with block glyphs from a built-in 3x5 pixel font (A–Z, 0–9, and common punctuation) — the
  * splash-screen and header building block. Unknown characters render as blanks; lowercase maps to uppercase. Each
  * glyph pixel is one terminal cell, glyphs are separated by one blank column. A `pixel` that is not exactly one column
  * wide (an emoji, a CJK character, an empty string) would garble the glyphs and spill past the area, so it is replaced
  * by `█`.
  */
final case class BigText(
    content: String,
    style: Style = Style.Default,
    pixel: String = "█",
) extends Widget
    with Measured:

  private val pixelCell: Cell = Cell(if CharWidth.of(pixel) == 1 then pixel else "█", style)

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      var x: Long = area.x.toLong
      var index   = 0
      while index < content.length && x < area.right.toLong do
        val codePoint = content.codePointAt(index)
        index += Character.charCount(codePoint)
        if x + BigText.GlyphWidth <= area.right.toLong then
          drawGlyph(buffer, area, x.toInt, BigText.glyphFor(codePoint))
        x += BigText.GlyphWidth + 1L

  /** Paints one glyph's `#` pixels at column `x`, clipped to the area's rows. */
  private def drawGlyph(buffer: Buffer, area: Rect, x: Int, glyph: Vector[String]): Unit =
    val rows = math.min(glyph.length, area.height)
    var dy   = 0
    while dy < rows do
      val row  = glyph(dy)
      val cols = row.length
      var dx   = 0
      while dx < cols do
        if row.charAt(dx) == '#' then buffer.set(x + dx, area.y + dy, pixelCell)
        dx += 1
      dy += 1

  /** The cells this banner occupies when rendered: one glyph box per character with a blank column between them. The
    * height it is given makes no difference — a glyph is always [[BigText.GlyphHeight]] rows, clipped if there is less
    * room than that.
    */
  override def widthAt(height: Int): Option[Int] =
    val _      = height
    val glyphs = content.codePointCount(0, content.length)
    Some(if glyphs == 0 then 0 else glyphs * (BigText.GlyphWidth + 1) - 1)

  /** A [[BigText]] line is exactly [[BigText.GlyphHeight]] rows tall, whatever width it is given. */
  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(BigText.GlyphHeight)

object BigText:

  /** Columns one glyph occupies (glyphs are separated by one further blank column). */
  val GlyphWidth: Int = 3

  /** Rows one glyph occupies — the natural height of a [[BigText]] line. */
  val GlyphHeight: Int = 5

  private[widgets] val Blank: Vector[String] = Vector("...", "...", "...", "...", "...")

  /** One font glyph per code point. A supplementary character is one unknown glyph, not one per UTF-16 surrogate. */
  private def glyphFor(codePoint: Int): Vector[String] =
    val upper = Character.toUpperCase(codePoint)
    if Character.isBmpCodePoint(upper) then Font.getOrElse(upper.toChar, Blank) else Blank

  private[widgets] val Font: Map[Char, Vector[String]] = Map(
    ' ' -> Blank,
    '0' -> Vector("###", "#.#", "#.#", "#.#", "###"),
    '1' -> Vector(".#.", "##.", ".#.", ".#.", "###"),
    '2' -> Vector("###", "..#", "###", "#..", "###"),
    '3' -> Vector("###", "..#", "###", "..#", "###"),
    '4' -> Vector("#.#", "#.#", "###", "..#", "..#"),
    '5' -> Vector("###", "#..", "###", "..#", "###"),
    '6' -> Vector("###", "#..", "###", "#.#", "###"),
    '7' -> Vector("###", "..#", "..#", "..#", "..#"),
    '8' -> Vector("###", "#.#", "###", "#.#", "###"),
    '9' -> Vector("###", "#.#", "###", "..#", "###"),
    'A' -> Vector("###", "#.#", "###", "#.#", "#.#"),
    'B' -> Vector("##.", "#.#", "##.", "#.#", "##."),
    'C' -> Vector("###", "#..", "#..", "#..", "###"),
    'D' -> Vector("##.", "#.#", "#.#", "#.#", "##."),
    'E' -> Vector("###", "#..", "###", "#..", "###"),
    'F' -> Vector("###", "#..", "###", "#..", "#.."),
    'G' -> Vector("###", "#..", "#.#", "#.#", "###"),
    'H' -> Vector("#.#", "#.#", "###", "#.#", "#.#"),
    'I' -> Vector("###", ".#.", ".#.", ".#.", "###"),
    'J' -> Vector("..#", "..#", "..#", "#.#", "###"),
    'K' -> Vector("#.#", "#.#", "##.", "#.#", "#.#"),
    'L' -> Vector("#..", "#..", "#..", "#..", "###"),
    'M' -> Vector("#.#", "###", "#.#", "#.#", "#.#"),
    'N' -> Vector("##.", "#.#", "#.#", "#.#", "#.#"),
    'O' -> Vector("###", "#.#", "#.#", "#.#", "###"),
    'P' -> Vector("###", "#.#", "###", "#..", "#.."),
    'Q' -> Vector("###", "#.#", "#.#", "###", "..#"),
    'R' -> Vector("###", "#.#", "##.", "#.#", "#.#"),
    'S' -> Vector("###", "#..", "###", "..#", "###"),
    'T' -> Vector("###", ".#.", ".#.", ".#.", ".#."),
    'U' -> Vector("#.#", "#.#", "#.#", "#.#", "###"),
    'V' -> Vector("#.#", "#.#", "#.#", "#.#", ".#."),
    'W' -> Vector("#.#", "#.#", "#.#", "###", "#.#"),
    'X' -> Vector("#.#", "#.#", ".#.", "#.#", "#.#"),
    'Y' -> Vector("#.#", "#.#", ".#.", ".#.", ".#."),
    'Z' -> Vector("###", "..#", ".#.", "#..", "###"),
    '-' -> Vector("...", "...", "###", "...", "..."),
    '.' -> Vector("...", "...", "...", "...", ".#."),
    ':' -> Vector("...", ".#.", "...", ".#.", "..."),
    '!' -> Vector(".#.", ".#.", ".#.", "...", ".#."),
    '?' -> Vector("###", "..#", ".#.", "...", ".#."),
    '%' -> Vector("#.#", "..#", ".#.", "#..", "#.#"),
    '/' -> Vector("..#", "..#", ".#.", "#..", "#.."),
  )
