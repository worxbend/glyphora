package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect, Style, Symbols, Widget}

/** A value grid rendered as shade intensity: each cell maps its value (against the grid's max) onto a shade ramp — rows
  * are y (top first), columns are x.
  */
final case class Heatmap(
    values: Seq[Seq[Double]],
    style: Style = Style.Default,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    val ceiling = Heatmap.ceilingOf(values)
    if !area.isEmpty && ceiling > 0 then
      values.take(area.height).zipWithIndex.foreach { (row, y) =>
        row.take(area.width).zipWithIndex.foreach { (value, x) =>
          val normalized = Fraction.clamped(value / ceiling)
          val level      = math.round(normalized * (Heatmap.Ramp.size - 1)).toInt
          buffer.set(area.x + x, area.y + y, Cell(Heatmap.Ramp(level), style))
        }
      }

object Heatmap:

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
