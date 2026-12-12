package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Measured, Rect, Widget}

/** Lays items left to right at their natural widths and wraps onto a new line when the next one does not fit — tags,
  * chips, a bar of buttons.
  *
  * An item's width is its [[io.worxbend.tui.core.Measured#widthAt Measured.widthAt]] answer, which for text is its
  * display width through `CharWidth`, so a CJK label takes two columns per character; its height is its `heightAt` at
  * that width, or one row when it cannot say. An item that cannot say how wide it is takes a whole line of its own, and
  * an item wider than the area starts a line of its own and is clipped at the right edge. Each line is as tall as its
  * tallest item, `spacing` blank columns separate neighbours on a line and `rowSpacing` blank rows separate lines.
  *
  * Measurement replays exactly the placement render uses, so `heightAt(width)` is the rows `render` fills at that
  * width. Stateless and immutable; render-thread use only, like every widget.
  */
final case class Flow(items: Seq[Widget], spacing: Int = 1, rowSpacing: Int = 0) extends Widget with Measured:

  private val gap    = math.max(0, spacing).toLong
  private val rowGap = math.max(0, rowSpacing).toLong

  private def clampInt(value: Long): Int = math.min(Int.MaxValue.toLong, value).toInt

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      val areaRight  = area.x.toLong + area.width
      val areaBottom = area.y.toLong + area.height
      walkPlacements(area.width) { (item, at) =>
        val tx = area.x.toLong + at.x
        val ty = area.y.toLong + at.y
        if tx < areaRight && ty < areaBottom then
          val w      = math.min(at.width.toLong, areaRight - tx).toInt
          val h      = math.min(at.height.toLong, areaBottom - ty).toInt
          val target = Rect(tx.toInt, ty.toInt, w, h)
          if !target.isEmpty then item.render(target, buffer)
      }

  override def heightAt(width: Int): Option[Int] =
    var maxBottom = 0L
    walkPlacements(math.max(0, width))((_, at) => maxBottom = math.max(maxBottom, at.y.toLong + at.height))
    Some(clampInt(maxBottom))

  override def widthAt(height: Int): Option[Int] =
    val _     = height
    val it    = items.iterator
    var total = 0L
    var count = 0L
    var valid = true
    while valid && it.hasNext do
      LayoutItem.widthOf(it.next(), 1) match
        case Some(w) =>
          total += math.max(0, w)
          count += 1L
        case None    => valid = false
    if valid then Some(clampInt(total + gap.toLong * math.max(0L, count - 1L))) else None

  /** Each item with the rectangle it is drawn into, relative to the area's top-left corner, at `width` columns. */
  private[widgets] def placements(width: Int): Seq[(Widget, Rect)] =
    val placed = Vector.newBuilder[(Widget, Rect)]
    walkPlacements(width)((item, at) => placed += item -> at)
    placed.result()

  private def walkPlacements(width: Int)(onPlace: (Widget, Rect) => Unit): Unit =
    val limit      = math.max(0, width)
    var x          = 0L
    var y          = 0L
    var lineHeight = 0L
    items.foreach { item =>
      val natural = LayoutItem.widthOf(item, 1).map(math.max(0, _))
      val itemW   = natural.fold(limit)(math.min(_, limit))
      val ownLine = natural.isEmpty || natural.exists(_ > limit)
      if lineHeight > 0 && (ownLine || x + itemW > limit) then
        y += lineHeight + rowGap
        x = 0L
        lineHeight = 0L
      val itemH   = math.max(1, LayoutItem.heightOf(item, itemW).getOrElse(1))
      onPlace(item, Rect(clampInt(x), clampInt(y), itemW, itemH))
      lineHeight = math.max(lineHeight, itemH)
      x += itemW + gap
      if ownLine then
        y += lineHeight + rowGap
        x = 0L
        lineHeight = 0L
    }
