package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect, Style}

/** The one-row track shared by [[Slider]] and [[RangeSlider]]: `├`/`┤` end caps around a light `─` track, heavy `━`
  * strictly between two columns, and the value-to-column mapping both sliders place their thumbs with.
  *
  * Callers guard `area.width >= 3 && !area.isEmpty` first; below three columns there is no track to draw.
  */
private[widgets] object SliderTrack:

  private val Light: String = "─"
  private val Heavy: String = "━"

  /** Draws the caps and the track on `area`'s first row, heavy in `heavyStyle` for columns strictly between `from` and
    * `until` (absolute x; `from >= until - 1` draws no heavy cell).
    */
  def draw(buffer: Buffer, area: Rect, style: Style, heavyStyle: Style, from: Int, until: Int): Unit =
    buffer.set(area.x, area.y, Cell("├", style))
    buffer.set(area.right - 1, area.y, Cell("┤", style))
    val light = Cell(Light, style)
    val heavy = Cell(Heavy, heavyStyle)
    var x     = area.x + 1
    while x < area.right - 1 do
      buffer.set(x, area.y, if x > from && x < until then heavy else light)
      x += 1

  /** The absolute column of a thumb for `value`, clamped onto the track between the caps. */
  def thumbX(area: Rect, range: SliderRange, value: Int): Int =
    area.x + 1 + range.positionOf(value, area.width - 3)
