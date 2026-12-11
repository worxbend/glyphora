package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect, Style, Widget}

/** A one-row value slider: `├───●──────┤` proportional to `value` within `range`.
  *
  * A value outside the range is clamped rather than drawn off the track. `range.step` is not a rendering input — the
  * widget never reads it — but it travels with the bounds because the DSL's slider needs all three to handle a key
  * press, and the three only make sense together.
  */
final case class Slider(
    value: Int,
    range: SliderRange = SliderRange.Percent,
    style: Style = Style.Default,
    knobStyle: Style = Style.Default.bold,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if area.width >= 3 && !area.isEmpty then
      SliderTrack.draw(buffer, area, style, style, area.x, area.x)
      buffer.set(SliderTrack.thumbX(area, range, value), area.y, Cell("●", knobStyle))
