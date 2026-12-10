package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect, Style, Widget}

/** Which end of the area the series is anchored to when it has more points than the area has columns.
  *
  * [[SparkDirection.LeftToRight]] keeps the *oldest* points: the first data point sits in the leftmost column and
  * anything past the right edge is dropped. That is right for a fixed series you want to read from its start.
  *
  * [[SparkDirection.RightToLeft]] keeps the *newest* points: the last data point sits in the rightmost column and the
  * oldest history scrolls off the left. That is what a live metric wants, because the column the reader watches — the
  * latest reading — never moves.
  */
enum SparkDirection:
  case LeftToRight, RightToLeft

/** A compact bar-per-column chart using the eight block-element glyphs, scaled over the full area height.
  *
  * Each data point maps to one column. `direction` decides which end of the series survives when there are more points
  * than columns (see [[SparkDirection]]); the default, `LeftToRight`, keeps the oldest points and clips the newest off
  * the right. `max` overrides the scale ceiling (defaults to the data's maximum).
  *
  * The ceiling is taken from the *whole* series, not from the columns that happen to be visible, so a `RightToLeft`
  * trace does not silently rescale itself as points leave the left edge.
  *
  * `barSet` swaps the glyphs the columns are drawn from — [[BarSet.Ascii]] for a terminal with no block elements,
  * [[BarSet.Solid]] for blunt whole-cell columns, or a set of your own. Its `empty` glyph, if it has one, also fills
  * the cells above each column, which is how the sparkline gets a visible track instead of showing whatever was already
  * on the screen behind it.
  *
  * `absentColumns` names the positions in `data` that carry no reading at all — a sensor that was offline, a minute the
  * metric was not collected. A column named there is drawn as [[absentSymbol]] rather than as a bar, so a hole in the
  * series reads as a hole. Without it the only way to plot a missing reading is to pass a zero, and a zero is a
  * measurement: "the queue was empty" and "nobody looked at the queue" would draw the same picture. Build the set with
  * [[Sparkline.ofReadings]] rather than counting indices by hand.
  *
  * @param absentColumns
  *   indices into `data` — not into the visible columns — that hold no reading. An index outside `data` is ignored, and
  *   the value stored in `data` at an absent index is never read, so a caller may leave any placeholder there.
  * @param absentSymbol
  *   what to draw down an absent column. `None`, the default, leaves those cells exactly as they were, which shows the
  *   gap as a hole in the trace and lets the sparkline be drawn over an existing background. A glyph such as `"·"`
  *   marks the gap explicitly, which is the clearer choice when the trace has a visible track behind it.
  * @param absentStyle
  *   the style of that glyph, layered over `style`
  *
  * `styleFor` restyles individual columns — `(_, value) => Option.when(value > limit)(Style.Default.withFg(Color.Red))`
  * paints a threshold breach red and leaves everything else alone. It is handed the point's index in `data` (not its
  * screen column, which differs from it whenever a `RightToLeft` trace has scrolled) and the value, and what it returns
  * is patched over the sparkline's own `style`, so an override setting only a colour keeps the rest. See
  * [[BarStyling]].
  */
final case class Sparkline(
    data: Seq[Long],
    max: Option[Long] = None,
    direction: SparkDirection = SparkDirection.LeftToRight,
    absentColumns: Set[Int] = Set.empty,
    style: Style = Style.Default,
    styleFor: (Int, Long) => Option[Style] = BarStyling.NoOverride,
    absentStyle: Style = Style.Default,
    barSet: BarSet = BarSet.Eighths,
    absentSymbol: Option[String] = None,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty && data.nonEmpty then
      val ceiling              = math.max(1L, max.getOrElse(largestReading))
      // A series shorter than the area still hugs the edge it is anchored to: LeftToRight starts at index 0,
      // RightToLeft starts windowSize points from the end so its last point lands in the last column. The window is
      // walked by plain index, because which points are absent and what `styleFor` is asked are both stated in terms of
      // positions in `data` — a `takeRight` would renumber them, and with `RightToLeft` the screen column and the data
      // index are not the same number.
      val windowSize           = math.min(area.width, data.size)
      val (firstIndex, offset) = direction match
        case SparkDirection.LeftToRight => (0, 0)
        case SparkDirection.RightToLeft => (data.size - windowSize, area.width - windowSize)
      // copied out once (at most `area.width` points), so each column reads in constant time even from a List
      val window               = data.iterator.slice(firstIndex, firstIndex + windowSize).toIndexedSeq
      var column               = 0
      while column < windowSize do
        val index = firstIndex + column
        val value = window(column)
        val x     = area.x + offset + column
        if absentColumns.contains(index) then drawAbsent(buffer, x, area)
        else
          // one terminal column per data point, filled over the full area height
          BlockLadder.fillColumn(
            buffer,
            x = x,
            columns = 1,
            bottom = area.bottom - 1,
            top = area.y,
            value = value,
            ceiling = ceiling,
            style = BarStyling.styleAt(style, styleFor, index, value),
            set = barSet,
          )
        column += 1

  /** The largest value in `data` that is a reading, or `0` when none is.
    *
    * The scale ignores absent points: whatever placeholder sits in `data` at an absent index is not a reading, and
    * letting it set the ceiling would rescale the whole trace around a number nobody measured. One pass, no tuples: the
    * index is counted alongside the iterator rather than zipped in. Only called with a non-empty `data`.
    */
  private def largestReading: Long =
    if absentColumns.isEmpty then data.max
    else
      val values  = data.iterator
      var index   = 0
      var found   = false
      var largest = 0L
      while values.hasNext do
        val value = values.next()
        if !absentColumns.contains(index) && (!found || value > largest) then
          largest = value
          found = true
        index += 1
      largest

  /** Draws the whole of column `x` as the absent glyph, or leaves it untouched when there is none.
    *
    * The column is painted top to bottom rather than only where a bar would have reached, because there is no bar: the
    * point of the glyph is to say the reading is missing, and half a column of it would read as a value.
    */
  private def drawAbsent(buffer: Buffer, x: Int, area: Rect): Unit =
    absentSymbol.foreach { glyph =>
      var y = area.y
      while y < area.bottom do
        buffer.set(x, y, Cell(glyph, style.patch(absentStyle)))
        y += 1
    }

object Sparkline:

  /** A sparkline over readings that may be missing, which is the shape a series of samples usually arrives in.
    *
    * `None` marks a point with no reading: it is stored as a zero in `data` — a placeholder the widget never reads —
    * and its position is recorded in `absentColumns`, so the column is drawn as a gap rather than as a bar of height
    * zero. Working the indices out here rather than at the call site is the point: counting them by hand is the kind of
    * arithmetic that goes wrong quietly and plots the wrong column as missing.
    *
    * Every other parameter means exactly what it does on the constructor.
    */
  def ofReadings(
      readings: Seq[Option[Long]],
      max: Option[Long] = None,
      direction: SparkDirection = SparkDirection.LeftToRight,
      style: Style = Style.Default,
      barSet: BarSet = BarSet.Eighths,
      absentSymbol: Option[String] = None,
      absentStyle: Style = Style.Default,
  ): Sparkline =
    Sparkline(
      data = readings.map(_.getOrElse(0L)),
      max = max,
      direction = direction,
      style = style,
      barSet = barSet,
      absentColumns = readings.zipWithIndex.collect { case (None, index) => index }.toSet,
      absentSymbol = absentSymbol,
      absentStyle = absentStyle,
    )
