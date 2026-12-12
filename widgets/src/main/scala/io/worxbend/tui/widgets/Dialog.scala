package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Alignment, Buffer, CharWidth, Line, Position, Rect, Style, Text, Widget}

/** A modal-style dialog drawn over existing content: clears a centered box, borders it, renders the message and a row
  * of buttons with one highlighted.
  *
  * The widget owns no state and manages no stack of its own — it paints over whatever was drawn into the buffer before
  * it, so rendering it last in the view is what makes it modal-looking. The DSL's `Screen` stack (`TuiApp.pushScreen`)
  * builds on exactly that.
  */
final case class Dialog(
    title: String,
    message: Text,
    buttons: Seq[String] = Seq("OK"),
    selectedButton: Int = 0,
    style: Style = Style.Default,
    highlightStyle: Style = Style.Default.reverse,
    borderType: BorderType = BorderType.Double,
) extends Widget:

  /** The centered box actually painted in `area`; empty when there is no room for its chrome. */
  def boxIn(area: Rect): Rect =
    val wanted = math.max(math.max(message.width + PopupChrome.ExtraWidth, buttonsWidth + 2), 20)
    val box    = area.centered(math.min(area.width, wanted), message.height + 4)
    if box.width >= 4 && box.height >= 4 then box else Rect.Zero

  /** The button visibly painted under `position`, never the currently selected button by default. */
  def buttonAt(position: Position, area: Rect): Option[Int] =
    val box = boxIn(area)
    if box.isEmpty then None
    else buttonPlacements(box.inset(1)).collectFirst { case (index, _, rect) if rect.contains(position) => index }

  def render(area: Rect, buffer: Buffer): Unit =
    // the button row needs its own width plus the two border columns; a box sized from the message alone dropped the
    // last button whenever the labels outgrew the message — the usual case once they are translated
    val box = boxIn(area)
    if !box.isEmpty then
      Clear(style).render(box, buffer)
      Block(Seq(BlockTitle.top(Line.styled(title, style))), borderStyle = style, borderType = borderType)
        .render(box, buffer)
      val inner = box.inset(1)
      Paragraph(message, alignment = Alignment.Center, style = style).render(
        Rect(inner.x, inner.y, inner.width, inner.height - 1),
        buffer,
      )
      renderButtons(inner, buffer)

  private def measuredLabels: Seq[(String, Int)] =
    buttons.map { button =>
      val label = s"[ $button ]"
      (label, CharWidth.of(label))
    }

  private def widthForRow(widths: Iterator[Int], count: Int): Int =
    widths.sum + math.max(0, count - 1)

  private def buttonsWidth: Int =
    widthForRow(buttons.iterator.map(button => CharWidth.of(s"[ $button ]")), buttons.size)

  private def renderButtons(inner: Rect, buffer: Buffer): Unit =
    buttonPlacements(inner).foreach { (index, label, rect) =>
      val buttonStyle = if index == selectedButton then style.patch(highlightStyle) else style
      buffer.setString(rect.x, rect.y, label, buttonStyle)
    }

  private def buttonPlacements(inner: Rect): Seq[(Int, String, Rect)] =
    val measured   = measuredLabels
    val totalWidth = widthForRow(measured.iterator.map((_, width) => width), measured.size)
    val startX     = Alignment.Center.originAt(inner.x, inner.width, totalWidth)
    val y          = inner.bottom - 1
    val starts     = measured.scanLeft(startX) { case (x, (_, width)) => x + width + 1 }
    measured.zip(starts).zipWithIndex.collect {
      case (((label, width), x), index) if x >= inner.x && x + width <= inner.right =>
        (index, label, Rect(x, y, width, 1))
    }
