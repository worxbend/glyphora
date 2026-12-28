package io.worxbend.tui.widgets

import java.util.Locale

import io.worxbend.tui.core.{Alignment, Buffer, Cell, CharWidth, Line, Rect, Style, Symbols, Widget}

/** Display options for a [[Heatmap]]: optional multi-color ramp, axis labels, legend, and styling.
  *
  * @param colorRamp
  *   when `Some(ramp)`, draws solid cells colored via `ramp.at(normalized)`; when `None` (default), preserves the
  *   monochrome shade-character ramp (`" "`, `░`, `▒`, `▓`, `█`).
  * @param rowLabels
  *   optional labels shown in a left gutter aligned with each visible row.
  * @param columnLabels
  *   optional labels shown on the top row above each column (overlapping labels are skipped).
  * @param showLegend
  *   when `true`, draws a `0 [ramp] max` legend along the bottom row when height allows.
  * @param style
  *   base cell style for the grid.
  * @param labelStyle
  *   style used for row labels, column labels, and legend endpoints.
  */
final case class HeatmapOptions(
    colorRamp: Option[ColorRamp] = None,
    rowLabels: Seq[String] = Seq.empty,
    columnLabels: Seq[String] = Seq.empty,
    showLegend: Boolean = false,
    style: Style = Style.Default,
    labelStyle: Style = Style.Default,
)

/** A value grid rendered as shade intensity or multi-color ramp intensity — rows are y (top first), columns are x. */
final case class Heatmap(
    values: Seq[Seq[Double]],
    options: HeatmapOptions = HeatmapOptions(),
) extends Widget:

  import options.*

  def render(area: Rect, buffer: Buffer): Unit =
    val ceiling = Heatmap.ceilingOf(values)
    if !area.isEmpty && ceiling > 0 then
      val rowGutter  =
        if rowLabels.isEmpty then 0
        else math.min(area.width / 2, rowLabels.iterator.map(CharWidth.of).maxOption.getOrElse(0) + 1)
      val headerRows = if columnLabels.nonEmpty && area.height > 1 then 1 else 0
      val legendRows = if showLegend && area.height - headerRows > 1 then 1 else 0
      val gridX      = area.x + rowGutter
      val gridY      = area.y + headerRows
      val gridWidth  = math.max(0, area.width - rowGutter)
      val gridHeight = math.max(0, area.height - headerRows - legendRows)

      if headerRows == 1 && gridWidth > 0 then renderColumnLabels(buffer, gridX, area.y, gridWidth)
      if gridWidth > 0 && gridHeight > 0 then
        values.take(gridHeight).zipWithIndex.foreach { (row, y) =>
          if rowGutter > 1 then
            rowLabels.lift(y).foreach { label =>
              val labelWidth = rowGutter - 1
              val _          = LineRenderer.render(
                buffer,
                area.x,
                gridY + y,
                Line.styled(label, labelStyle),
                labelWidth,
                Style.Default,
                Alignment.Right,
              )
            }
          row.take(gridWidth).zipWithIndex.foreach { (value, x) =>
            val normalized = Fraction.clamped(value / ceiling)
            val cell       = colorRamp match
              case Some(ramp) => Cell(Symbols.Block.Full, style.withFg(ramp.at(normalized)))
              case None       =>
                val level = math.round(normalized * (Heatmap.Ramp.size - 1)).toInt
                Cell(Heatmap.Ramp(level), style)
            buffer.set(gridX + x, gridY + y, cell)
          }
        }
      if legendRows == 1 then renderLegend(buffer, gridX, area.bottom - 1, gridWidth, ceiling)

  private def renderColumnLabels(buffer: Buffer, startX: Int, y: Int, width: Int): Unit =
    val right    = startX + width
    var nextFree = startX
    columnLabels.take(width).zipWithIndex.foreach { (label, offset) =>
      val x = startX + offset
      if label.nonEmpty && x >= nextFree && x < right then
        val drawnWidth = CharWidth.of(label)
        val available  = right - x
        if drawnWidth <= available then
          val _ = buffer.setString(x, y, label, labelStyle, available)
          nextFree = x + drawnWidth
    }

  private def renderLegend(buffer: Buffer, startX: Int, y: Int, width: Int, ceiling: Double): Unit =
    if width > 0 then
      val minText    = "0 "
      val maxText    = " " + Heatmap.formatCeiling(ceiling)
      val fixedWidth = CharWidth.of(minText) + CharWidth.of(maxText)
      val swatchMax  = math.min(Heatmap.LegendSwatchWidth, width - fixedWidth)
      if swatchMax > 0 then
        val _     = buffer.setString(startX, y, minText, labelStyle, width)
        var x     = startX + CharWidth.of(minText)
        val denom = math.max(1, swatchMax - 1)
        var step  = 0
        while step < swatchMax do
          val normalized = step.toDouble / denom
          val cell       = colorRamp match
            case Some(ramp) => Cell(Symbols.Block.Full, style.withFg(ramp.at(normalized)))
            case None       =>
              val level = math.round(normalized * (Heatmap.Ramp.size - 1)).toInt
              Cell(Heatmap.Ramp(level), style)
          buffer.set(x, y, cell)
          x += 1
          step += 1
        val _     = buffer.setString(x, y, maxText, labelStyle, startX + width - x)

object Heatmap:

  /** Maximum number of swatch cells in the rendered legend bar. */
  private val LegendSwatchWidth: Int = 8

  /** The shade ramp a cell's value is mapped onto, empty to full. The shared vocabulary in `core.Symbols` rather than
    * four literals here, so a heat map, a loading placeholder and a progress track all step through the same glyphs.
    */
  private val Ramp: Vector[String] = Symbols.Shade.Ramp

  /** The value that maps to full shade: the largest finite positive value. An infinite one cannot be the scale — every
    * finite cell would divide down to zero and `Inf / Inf` to `NaN` — so it is left out and clamps to full shade on its
    * own; a grid whose only positive values are infinite scales against 1. Zero means nothing positive to draw.
    */
  private def ceilingOf(values: Seq[Seq[Double]]): Double =
    val positive           = values.iterator.flatMap(_.iterator).filter(_ > 0)
    val (finite, infinite) = positive.partition(!_.isInfinite)
    finite.maxOption.getOrElse(if infinite.hasNext then 1.0 else 0.0)

  private def formatCeiling(value: Double): String =
    if value == math.rint(value) then String.format(Locale.ROOT, "%.0f", Double.box(value))
    else String.format(Locale.ROOT, "%.1f", Double.box(value))
