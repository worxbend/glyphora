package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, CharWidth, Rect, Style, Widget}

/** A compact page indicator: dots for small totals, `page/total` otherwise. Pages are 1-based for display.
  * `highlightStyle` is layered over `style` on the current dot, so a background set on the indicator stays unbroken.
  */
final case class Paginator(
    current: Int,
    total: Int,
    style: Style = Style.Default,
    highlightStyle: Style = Style.Default.bold,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty && total > 0 then
      val clamped = math.max(0, math.min(current, total - 1))
      if total <= Paginator.MaxDotPages && total * Paginator.DotStride - 1 <= area.width then
        var x = area.x
        (0 until total).foreach { page =>
          val (symbol, pageStyle) = if page == clamped then ("●", style.patch(highlightStyle)) else ("○", style)
          buffer.set(x, area.y, Cell(symbol, pageStyle))
          x += Paginator.DotStride
        }
      else
        val text = s"${clamped + 1}/$total"
        buffer.setString(area.x, area.y, CharWidth.substringByWidth(text, area.width), style)

object Paginator:

  /** The most pages drawn as dots; past this a row of dots is harder to read than the `page/total` counter. */
  private val MaxDotPages: Int = 10

  /** Columns one page takes in the dot row: the dot plus the gap before the next. */
  private val DotStride: Int = 2
