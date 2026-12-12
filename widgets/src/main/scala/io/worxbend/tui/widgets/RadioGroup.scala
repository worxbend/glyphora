package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Rect, Style, Widget}

/** A vertical set of mutually exclusive options, one marked `(•)`. Stateless — selection lives with the app.
  * `highlightStyle` is layered over `style` on the selected row, so a background set on the group stays unbroken.
  */
final case class RadioGroup(
    options: Seq[String],
    selected: Int,
    style: Style = Style.Default,
    highlightStyle: Style = Style.Default.bold,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      val it    = options.iterator
      var index = 0
      while index < area.height && it.hasNext do
        val label      = it.next()
        val isSelected = index == selected
        val marker     = if isSelected then "(•) " else "( ) "
        val rowStyle   = if isSelected then style.patch(highlightStyle) else style
        buffer.setString(area.x, area.y + index, CharWidth.substringByWidth(marker + label, area.width), rowStyle)
        index += 1
