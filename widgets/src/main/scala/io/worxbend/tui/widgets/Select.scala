package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Rect, Style, Widget}

/** A single-line option cycler (`◀ value ▶`). Stateless — the selected index lives with the application; left/right key
  * handling belongs to the caller (or the DSL wrapper).
  */
final case class Select(
    options: Seq[String],
    selected: Int,
    style: Style = Style.Default,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      selectedOption.foreach { current =>
        buffer.setString(area.x, area.y, CharWidth.substringByWidth(s"◀ $current ▶", area.width), style)
      }

  private def selectedOption: Option[String] =
    options match
      case indexed: scala.collection.IndexedSeq[?] =>
        if indexed.isEmpty then None
        else Some(options(math.max(0, math.min(selected, indexed.size - 1))))
      case _                                       =>
        val iter = options.iterator
        if !iter.hasNext then None
        else
          var current = iter.next()
          var step    = 0
          while step < selected && iter.hasNext do
            current = iter.next()
            step += 1
          Some(current)
