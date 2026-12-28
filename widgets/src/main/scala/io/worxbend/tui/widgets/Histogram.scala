package io.worxbend.tui.widgets

import java.util.Locale

import io.worxbend.tui.core.{Buffer, Direction, Rect, Style, Widget}

/** One bin of a [[Histogram]]: the half-open interval `[lower, upper)` (closed on the final bucket) and its count. */
final case class HistogramBucket(lower: Double, upper: Double, count: Long):

  /** Human-readable range label formatted for compact axis display, e.g. `"0-10"` or `"1.5-2.0"`. */
  def label: String = s"${Histogram.formatBound(lower)}-${Histogram.formatBound(upper)}"

/** Display configuration for a [[Histogram]].
  *
  * @param direction
  *   `Vertical` (default) draws upright bars with range labels beneath; `Horizontal` draws bars rightwards with range
  *   labels in a left gutter.
  * @param showCounts
  *   shows each bucket's integer count beside its bar when there is room.
  * @param barGap
  *   blank columns (or rows, horizontally) between adjacent bars.
  * @param barStyle
  *   style of the filled bars.
  * @param labelStyle
  *   style of the bucket range labels.
  * @param countStyle
  *   style of the bucket counts when `showCounts` is enabled.
  * @param barSet
  *   glyph ladder used to draw partial-cell bar fills.
  */
final case class HistogramOptions(
    direction: Direction = Direction.Vertical,
    showCounts: Boolean = true,
    barGap: Int = 1,
    barStyle: Style = Style.Default,
    labelStyle: Style = Style.Default,
    countStyle: Style = Style.Default,
    barSet: BarSet = BarSet.Eighths,
)

/** Distribution bar chart over pre-binned [[HistogramBucket]]s, delegating rendering to [[BarChart]].
  *
  * Build buckets from raw numeric samples with [[Histogram.fromValues]].
  */
final case class Histogram(
    buckets: Seq[HistogramBucket],
    options: HistogramOptions = HistogramOptions(),
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty && buckets.nonEmpty then
      val data   = buckets.map(bucket => bucket.label -> bucket.count)
      val barGap = math.max(0, options.barGap)
      options.direction match
        case Direction.Vertical   => renderVertical(area, buffer, data, barGap)
        case Direction.Horizontal => renderHorizontal(area, buffer, data, barGap)

  private def renderVertical(area: Rect, buffer: Buffer, data: Seq[(String, Long)], barGap: Int): Unit =
    val count     = buckets.size.toLong
    val totalGap  = barGap.toLong * math.max(0L, count - 1L)
    val available = area.width.toLong - totalGap
    val barWidth  = math.max(1L, math.min(area.width.toLong, available / count)).toInt
    BarChart(
      data,
      BarChartOptions(
        direction = Direction.Vertical,
        barHeight = 1,
        barWidth = barWidth,
        barGap = barGap,
        showValues = options.showCounts,
        barStyle = options.barStyle,
        labelStyle = options.labelStyle,
        valueStyle = options.countStyle,
        barSet = options.barSet,
      ),
    ).render(area, buffer)

  private def renderHorizontal(area: Rect, buffer: Buffer, data: Seq[(String, Long)], barGap: Int): Unit =
    val countWidth  = buckets.iterator.map(_.count.toString.length).maxOption.getOrElse(0)
    val countGutter = if options.showCounts && area.width > countWidth + 2 then countWidth + 1 else 0
    val barArea     = area.copy(width = area.width - countGutter)
    BarChart(
      data,
      BarChartOptions(
        direction = Direction.Horizontal,
        barHeight = 1,
        barWidth = 1,
        barGap = barGap,
        showValues = false,
        barStyle = options.barStyle,
        labelStyle = options.labelStyle,
        valueStyle = options.countStyle,
        barSet = options.barSet,
      ),
    ).render(barArea, buffer)
    if countGutter > 0 then
      val stride = RowChart.stride(1, barGap)
      val startX = area.right - countWidth
      buckets.iterator.zipWithIndex.foreach { (bucket, index) =>
        val y = RowChart.barTopAt(area, index, stride)
        if RowChart.fits(area, y, 1) then
          val text = bucket.count.toString
          val pad  = countWidth - text.length
          val _    = buffer.setString(startX + pad, y.toInt, text, options.countStyle, countWidth)
      }

object Histogram:

  /** Maximum allowed number of buckets accepted by [[fromValues]] to prevent unbounded array allocation. */
  val MaxBuckets: Int = 65_536

  /** Bins finite values from `values` into `bucketCount` equal-width buckets.
    *
    * Non-finite values (`NaN`, `Infinity`, `-Infinity`) are ignored. Returns an empty sequence when there are no finite
    * values or when `bucketCount <= 0`. Throws `IllegalArgumentException` when `bucketCount > MaxBuckets`. When all
    * finite values are identical, returns a single bucket spanning `[v, v]` with the total count. Safe against extreme
    * finite ranges whose `max - min` overflows `Double`.
    */
  def fromValues(values: Iterable[Double], bucketCount: Int = 8): Seq[HistogramBucket] =
    if bucketCount <= 0 then Vector.empty
    else
      require(
        bucketCount <= MaxBuckets,
        s"Histogram bucketCount ($bucketCount) exceeds maximum ($MaxBuckets)",
      )
      val finite = values.iterator.filter(java.lang.Double.isFinite).toVector
      if finite.isEmpty then Vector.empty
      else
        val min = finite.min
        val max = finite.max
        if min == max then Vector(HistogramBucket(min, max, finite.size.toLong))
        else
          val span       = max - min
          val scaledMin  = min / bucketCount
          val scaledSpan = (max / bucketCount) - scaledMin
          val counts     = new Array[Long](bucketCount)
          finite.foreach { value =>
            val raw =
              if span.isFinite then ((value - min) / span * bucketCount).toInt
              else (((value / bucketCount) - scaledMin) / scaledSpan * bucketCount).toInt
            val idx = math.max(0, math.min(bucketCount - 1, raw))
            counts(idx) += 1L
          }
          Vector.tabulate(bucketCount) { i =>
            val lower =
              if i == 0 then min
              else if span.isFinite then min + (i.toDouble / bucketCount) * span
              else (scaledMin + (i.toDouble / bucketCount) * scaledSpan) * bucketCount
            val upper =
              if i == bucketCount - 1 then max
              else if span.isFinite then min + ((i + 1).toDouble / bucketCount) * span
              else (scaledMin + ((i + 1).toDouble / bucketCount) * scaledSpan) * bucketCount
            HistogramBucket(lower, upper, counts(i))
          }

  private[widgets] def formatBound(value: Double): String =
    val clean = if value == 0.0 then 0.0 else value
    if !clean.isFinite then clean.toString
    else if math.abs(clean) >= 1e9 || (clean != 0.0 && math.abs(clean) < 1e-2) then
      String.format(Locale.ROOT, "%.1e", Double.box(clean))
    else if clean == math.rint(clean) then String.format(Locale.ROOT, "%.0f", Double.box(clean))
    else String.format(Locale.ROOT, "%.1f", Double.box(clean))
