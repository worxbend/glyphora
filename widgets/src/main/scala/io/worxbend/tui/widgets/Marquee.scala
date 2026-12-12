package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Rect, Style, Widget}

import scala.concurrent.duration.FiniteDuration

/** Text scrolling horizontally through the area (news-ticker style); the text wraps around with a gap between
  * repetitions.
  *
  * `cellsPerSecond` is a reading speed rather than a step count, so the same marquee scrolls at the same rate whatever
  * the app's tick rate. Around 8 cells per second is comfortable to read.
  */
final case class Marquee(
    content: String,
    elapsed: FiniteDuration,
    style: Style = Style.Default,
    gap: Int = 4,
    cellsPerSecond: Double = 8.0,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    val inBufferRow = area.y.toLong >= buffer.area.y.toLong && area.y.toLong < buffer.area.y.toLong + buffer.area.height
    if !area.isEmpty && content.nonEmpty && inBufferRow then
      val clusters  = CharWidth.graphemeClusters(content).toVector ++ Vector.fill(gap)(" ")
      val offset    = Animation.stepAtRate(elapsed, cellsPerSecond, clusters.size)
      val areaRight = area.x.toLong + area.width
      val endX      = math.min(areaRight, buffer.area.x.toLong + buffer.area.width)
      val putRight  = math.min(areaRight, Int.MaxValue.toLong).toInt
      var x         = area.x.toLong
      var index     = math.floorMod(offset, clusters.size)
      while x < endX do
        val cluster = clusters(index)
        val width   = ClusterRow.renderedWidth(cluster)
        if x + width <= areaRight && x <= Int.MaxValue.toLong then
          val _ = ClusterRow.put(buffer, x.toInt, area.y, cluster, style, putRight)
        x += width
        index = if index + 1 >= clusters.size then 0 else index + 1
