package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CrossAlign, Direction, Flex, Measured, Rect, Widget}

/** Lays its items out top-to-bottom using the core constraint solver and renders each into its segment.
  *
  * An item constrained `Constraint.Auto` gets the rows its widget measures through
  * [[io.worxbend.tui.core.Measured#heightAt Measured.heightAt]], and each item is placed across the column by its own
  * `align`, or by [[crossAlign]] when it sets none — see [[Row]], which this mirrors one axis over.
  *
  * Measurement: a column is as tall as its items plus the gaps between them, where an item's height is its `Length`
  * when it has one and its widget's own measurement otherwise; any item that can say neither makes the column
  * unmeasurable. It is as wide as its widest measurable item.
  */
final case class Column(
    items: Seq[LayoutItem],
    spacing: Int = 0,
    flex: Flex = Flex.Start,
    crossAlign: CrossAlign = CrossAlign.Stretch,
) extends Widget
    with Measured:
  def render(area: Rect, buffer: Buffer): Unit =
    LayoutItem.renderSplit(Direction.Vertical, items, spacing, flex, crossAlign, area, buffer)

  override def heightAt(width: Int): Option[Int] =
    LayoutItem
      .allOrNone(
        items.map(item => LayoutItem.lengthOf(item.constraint).orElse(LayoutItem.heightOf(item.widget, width)))
      )
      .map(_.sum + math.max(0, spacing) * math.max(0, items.size - 1))

  override def widthAt(height: Int): Option[Int] =
    def measuredAt(width: Int): Option[Int]                           =
      val segments =
        LayoutItem.split(Direction.Vertical, items, spacing, flex, Rect(0, 0, width, math.max(0, height)))
      items.zip(segments).foldLeft(Option(0)) { case (currentWidth, (item, segment)) =>
        val childWidth = if segment.height == 0 then Some(0) else LayoutItem.widthOf(item.widget, segment.height)
        for current <- currentWidth; child <- childWidth yield math.max(current, child)
      }
    def hasAuto(constraint: io.worxbend.tui.core.Constraint): Boolean = constraint match
      case io.worxbend.tui.core.Constraint.Auto                => true
      case io.worxbend.tui.core.Constraint.Bounded(_, _, base) => hasAuto(base)
      case _                                                   => false
    val refine                                                        = items.exists(item => hasAuto(item.constraint))
    var candidate                                                     = 1
    var result                                                        = measuredAt(candidate)
    var seen                                                          = Set(candidate)
    var rounds                                                        = 0
    while refine && result.isDefined && result.get != candidate && !seen.contains(result.get) && rounds < 16 do
      candidate = result.get
      seen += candidate
      result = measuredAt(candidate)
      rounds += 1
    if refine then result.filter(_ == candidate) else result
