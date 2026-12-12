package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Measured, Rect, Style, Widget}

/** The appearance of a [[MultiProgress]]: every field keeps the default the bare widget draws with.
  *
  * @param gap
  *   blank columns between two columns of a row
  * @param style
  *   the base style of every text column
  * @param descriptionStyle
  *   the label column's style, `style` when unset
  * @param fillStyle
  *   the bar's completed part
  * @param trackStyle
  *   the bar's remaining part
  * @param fillSymbol
  *   the glyph the completed part repeats
  * @param trackSymbol
  *   the glyph the remaining part repeats
  */
final case class MultiProgressOptions(
    gap: Int = 1,
    style: Style = Style.Default,
    descriptionStyle: Option[Style] = None,
    fillStyle: Style = Style.Default,
    trackStyle: Style = Style.Default.dim,
    fillSymbol: String = "█",
    trackSymbol: String = "░",
)

/** Rich/Spectre-style multi-task progress: one row per [[ProgressTask]], each row the same [[ProgressColumn]]s.
  *
  * Text columns are as wide as the widest value any row produces (so they line up down the table), measured with
  * `CharWidth`; the flexible bars share whatever the text columns and gaps leave. A bar's filled length is the task's
  * fraction of the bar's cells rounded *down*, so a bar is never full before the work is. Rows past the area's height
  * are not drawn; columns past its width are clipped.
  *
  * Stateless: the tasks are caller-owned, and the widget only reads them.
  */
final case class MultiProgress(
    tasks: Seq[ProgressTask],
    columns: Seq[ProgressColumn] = ProgressColumn.Default,
    options: MultiProgressOptions = MultiProgressOptions(),
) extends Widget
    with Measured:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty && columns.nonEmpty then
      val cols    = columns.toIndexedSeq
      val visible = tasks.iterator.take(area.height).toIndexedSeq
      val rows    = visible.map(task => cols.map(_.textFor(task)))
      val widths  = columnWidths(cols, rows, area.width)
      var index   = 0
      while index < visible.length do
        val task   = visible(index)
        val row    = rows(index)
        val cursor = RowCursor(buffer, area.y + index, area.x, area.right)
        var c      = 0
        while c < cols.length do
          if c > 0 then cursor.skip(options.gap)
          cols(c) match
            case _: ProgressColumn.Bar => drawBar(cursor, task, widths(c))
            case column                => drawText(cursor, row(c), widths(c), column)
          c += 1
        index += 1

  /** One row per task. */
  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(tasks.size)

  private def columnWidths(
      cols: IndexedSeq[ProgressColumn],
      rows: IndexedSeq[IndexedSeq[String]],
      width: Int,
  ): Array[Int] =
    val fixed = new Array[Int](cols.length)
    var used  = math.max(0, options.gap).toLong * (cols.length - 1)
    var flex  = 0
    var c     = 0
    while c < cols.length do
      cols(c) match
        case ProgressColumn.Bar(w) =>
          w match
            case Some(barW) =>
              val clamped = math.max(0, barW)
              fixed(c) = clamped
              used += clamped
            case None       =>
              fixed(c) = -1
              flex += 1
        case column                =>
          val colWidth = rows.iterator.map(row => CharWidth.of(row(c))).foldLeft(column.minWidth)(math.max)
          fixed(c) = colWidth
          used += colWidth
      c += 1

    val left  = math.max(0L, width.toLong - used).toInt
    val share = if flex == 0 then 0 else left / flex
    var extra = if flex == 0 then 0 else left % flex
    var i     = 0
    while i < cols.length do
      if fixed(i) < 0 then
        fixed(i) = share + (if extra > 0 then 1 else 0)
        extra -= 1
      i += 1
    fixed

  private def drawText(cursor: RowCursor, text: String, width: Int, column: ProgressColumn): Unit =
    val pad   = math.max(0, width - CharWidth.of(text))
    val style = column match
      case ProgressColumn.Description => options.descriptionStyle.getOrElse(options.style)
      case _                          => options.style
    if column.alignsRight then
      cursor.skip(pad)
      cursor.write(text, style)
    else
      cursor.write(text, style)
      cursor.skip(pad)

  private def drawBar(cursor: RowCursor, task: ProgressTask, width: Int): Unit =
    val cells  = math.max(0, width)
    val glyph  = math.max(1, CharWidth.of(options.fillSymbol))
    val track  = math.max(1, CharWidth.of(options.trackSymbol))
    val ratio  = if task.isFinished then 1.0 else Fraction.clamped(task.fraction.getOrElse(0.0))
    val filled = (ratio * cells).toInt
    val start  = cursor.at
    cursor.write(options.fillSymbol * (filled / glyph), options.fillStyle)
    val drawn  = cursor.at - start
    cursor.write(options.trackSymbol * (math.max(0, cells - drawn) / track), options.trackStyle)
    cursor.skip(cells - (cursor.at - start))
