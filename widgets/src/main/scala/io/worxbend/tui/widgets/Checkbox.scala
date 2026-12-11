package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Measured, Rect, Style, Widget}

/** A labeled checkbox. Stateless — the checked flag lives with the application (typically in a `Signal`). Measures one
  * row and the display width of its current symbol plus label, so a [[Flow]] packs checkboxes side by side.
  */
final case class Checkbox(
    label: String,
    checked: Boolean,
    style: Style = Style.Default,
    checkedSymbol: String = "[x] ",
    uncheckedSymbol: String = "[ ] ",
) extends Widget
    with Measured:

  override def widthAt(height: Int): Option[Int] =
    val _ = height
    Some(CharWidth.of(content))

  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(1)

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then buffer.setString(area.x, area.y, CharWidth.substringByWidth(content, area.width), style)

  /** The one line this checkbox draws: the symbol for its current state, then the label. */
  private def content: String = (if checked then checkedSymbol else uncheckedSymbol) + label
