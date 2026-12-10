package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Measured, Rect, Style, Widget}

/** A one-row progress meter: a caption followed by a filled/unfilled line.
  *
  * The glyphs come from a [[ProgressPreset]], so a bar can step whole cells or move smoothly with sub-cell partials
  * without this widget knowing which. `ratio` is clamped to `[0, 1]` and `NaN` reads as no progress.
  *
  * `fillRamp` colors the fill by how far along it is. It overrides `filledStyle`'s foreground and nothing else, so the
  * modifiers set there still apply.
  */
final case class LineGauge(
    ratio: Double,
    label: ProgressLabel = ProgressLabel.Percentage,
    style: Style = Style.Default,
    filledStyle: Style = Style.Default,
    preset: ProgressPreset = ProgressPreset.Line,
    fillRamp: Option[ColorRamp] = None,
) extends Widget
    with Measured:

  /** One row, whatever `width`: the widget draws only the first row of its area. */
  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(1)

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      val clamped   = Fraction.clamped(ratio)
      val caption   = label.render(clamped)
      // a hidden or empty caption must not leave its separator column behind as a stray blank
      val cursor    = RowCursor(buffer, area.y, area.x, area.right)
      cursor.write(if caption.isEmpty then "" else caption + " ", style)
      val lineStart = cursor.at
      val lineWidth = cursor.remaining
      if lineWidth > 0 then
        val glyphs = preset.glyphs(clamped, lineWidth)
        val filled = preset.filledCellsInclusiveOfBoundary(clamped, lineWidth)
        val fill   = fillRamp.fold(filledStyle)(ramp => filledStyle.withFg(ramp.at(clamped)))
        glyphs.zipWithIndex.foreach: (glyph, index) =>
          buffer.set(lineStart + index, area.y, Cell(glyph, if index < filled then fill else style))

object LineGauge:

  /** Convenience for out-of-`[0,1]` progress values: `LineGauge.of(3, 10)` is a 30% meter. */
  def of(current: Int, total: Int, label: ProgressLabel = ProgressLabel.Percentage): LineGauge =
    LineGauge(Fraction.ratio(current, total), label)
