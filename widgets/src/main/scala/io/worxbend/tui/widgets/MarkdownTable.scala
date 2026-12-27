package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Alignment, Line, Span, Style}

/** Lays a GFM table out to a width: the one owner of column measurement, shrinking and cell overflow for [[Markdown]].
  *
  * Columns are separated by ` │ ` and the header from the body by a `─┼─` rule, both in `tableBorder`. Every width is
  * measured through `CharWidth` (via `Line.width`), so a CJK or emoji cell takes the columns it draws in. When the
  * natural widths do not fit, the currently widest column gives up a column at a time until the table fits or every
  * column is down to one; each produced line is then at most `width` columns, so the paragraph that draws the document
  * never re-wraps a table row. Pure functions over the values passed in.
  */
private[widgets] object MarkdownTable:

  private val Separator = " │ "

  def lines(
      header: Seq[Line],
      alignments: Seq[Alignment],
      rows: Seq[Seq[Line]],
      width: Int,
      theme: MarkdownTheme,
      overflow: TableOverflow,
  ): Seq[Line] =
    val columns = header.size
    if columns == 0 || width <= 0 then Seq.empty
    else
      val headerIndexed     = header.toIndexedSeq
      val alignmentsIndexed = alignments.toIndexedSeq
      val normalizedRows    = rows.map(normalizeRow(_, columns))
      val maxWidths         = Array.fill(columns)(1)
      recordWidths(headerIndexed, maxWidths)
      normalizedRows.foreach(recordWidths(_, maxWidths))
      val widths            = shrunk(maxWidths, width.toLong - Separator.length.toLong * (columns.toLong - 1L))
      // Slice to columns that start within `width` before wrapping cells so off-screen columns cannot amplify work.
      var visibleColumns    = 0
      var usedWidth         = 0L
      while visibleColumns < widths.size && usedWidth < width.toLong do
        val step = widths(visibleColumns).toLong + (if visibleColumns > 0 then Separator.length.toLong else 0L)
        visibleColumns += 1
        usedWidth += step
      val visibleWidths     = widths.take(visibleColumns)
      val visibleAlignments = alignmentsIndexed.take(visibleColumns)
      val border            = theme.tableBorder
      val styled            = headerIndexed.take(visibleColumns).map(_.under(theme.tableHeader))
      val rule              = Line(Seq(Span(visibleWidths.map("─" * _).mkString("─┼─"), border)))
      val rendered          = tableRow(styled, visibleWidths, visibleAlignments, border, overflow) ++ Seq(rule) ++
        normalizedRows.flatMap(row =>
          tableRow(row.take(visibleColumns), visibleWidths, visibleAlignments, border, overflow)
        )
      rendered.map(line => truncated(line, width, ellipsis = false))

  private def recordWidths(cells: IndexedSeq[Line], maxWidths: Array[Int]): Unit =
    val count = math.min(cells.size, maxWidths.length)
    var i     = 0
    while i < count do
      val w = cells(i).width
      if w > maxWidths(i) then maxWidths(i) = w
      i += 1

  /** Takes columns from the widest column until the widths fit `budget` or every column is one wide.
    *
    * Uses `O(columns * log(maxWidth))` water-filling in `Long` arithmetic with identical left-to-right tie breaking so
    * wide tables with long cells cannot hang the render thread or overflow 32-bit sums.
    */
  private def shrunk(natural: Array[Int], budget: Long): IndexedSeq[Int] =
    var total = 0L
    var maxW  = 1
    var i     = 0
    while i < natural.length do
      val w = natural(i)
      total += w.toLong
      if w > maxW then maxW = w
      i += 1
    if total <= budget then natural.toIndexedSeq
    else if budget <= natural.length.toLong then Vector.fill(natural.length)(1)
    else
      def sumCapped(cap: Int): Long =
        var s = 0L
        var j = 0
        while j < natural.length do
          s += math.min(natural(j), cap).toLong
          j += 1
        s

      var low  = 1
      var high = maxW
      while low < high do
        val mid = low + (high - low + 1) / 2
        if sumCapped(mid) <= budget then low = mid else high = mid - 1

      val cap    = low
      var extra  = (budget - sumCapped(cap)).toInt
      val result = new Array[Int](natural.length)
      var idx    = natural.length - 1
      while idx >= 0 do
        val w = natural(idx)
        if w > cap && extra > 0 then
          result(idx) = cap + 1
          extra -= 1
        else result(idx) = math.min(w, cap)
        idx -= 1
      result.toIndexedSeq

  private def normalizeRow(cells: Seq[Line], columns: Int): IndexedSeq[Line] =
    val indexed = cells.toIndexedSeq
    if indexed.size == columns then indexed
    else if indexed.size > columns then indexed.take(columns)
    else indexed.padTo(columns, Line(Seq.empty))

  /** One source row as however many screen rows its tallest wrapped cell needs. */
  private def tableRow(
      cells: IndexedSeq[Line],
      widths: IndexedSeq[Int],
      alignments: IndexedSeq[Alignment],
      border: Style,
      overflow: TableOverflow,
  ): Seq[Line] =
    if widths.isEmpty then Seq.empty
    else
      val normalized = normalizeRow(cells, widths.size)
      val fitted     = widths.indices.map { column =>
        val cell        = normalized(column)
        val columnWidth = widths(column)
        overflow match
          case TableOverflow.Wrap     => Paragraph.wrapLine(cell, columnWidth).toIndexedSeq
          case TableOverflow.Truncate => Vector(truncated(cell, columnWidth, ellipsis = true))
      }
      val height     = fitted.iterator.map(_.size).maxOption.getOrElse(0)
      (0 until height).map { row =>
        val parts = fitted.indices.map { column =>
          val line = fitted(column).lift(row).getOrElse(Line(Seq.empty))
          padded(line, widths(column), alignments.lift(column).getOrElse(Alignment.Left))
        }
        joinRow(parts, border)
      }

  private def joinRow(parts: IndexedSeq[Line], border: Style): Line =
    if parts.isEmpty then Line(Seq.empty)
    else
      val separator = Span(Separator, border)
      val spans     = Seq.newBuilder[Span]
      parts.indices.foreach { index =>
        if index > 0 then spans += separator
        spans ++= parts(index).spans
      }
      Line(spans.result())

  private def padded(line: Line, columnWidth: Int, alignment: Alignment): Line =
    // A two-column cluster cannot occupy a one-column allocation. Leave that cell blank rather
    // than shifting every later separator; Paragraph intentionally preserves oversized clusters.
    val fitted = truncated(line, columnWidth, ellipsis = false)
    val extra  = math.max(0, columnWidth - fitted.width)
    val before = alignment match
      case Alignment.Left   => 0
      case Alignment.Center => extra / 2
      case Alignment.Right  => extra
    val after  = extra - before
    Line(
      (Option.when(before > 0)(Span.raw(" " * before)) ++ fitted.spans ++ Option.when(after > 0)(
        Span.raw(" " * after)
      )).toSeq
    )

  /** `line` cut to `width` columns, whole grapheme clusters only, ending in `…` when `ellipsis` is set. */
  private[widgets] def truncated(line: Line, width: Int, ellipsis: Boolean): Line =
    if line.width <= width then line
    else if width <= 0 then Line(Seq.empty)
    else
      val budget = if ellipsis then width - 1 else width
      val spans  = Seq.newBuilder[Span]
      var used   = 0
      var last   = Style.Default
      val kept   = line.styledGraphemes(Style.Default).takeWhile { grapheme =>
        val fits = used + grapheme.width <= budget
        if fits then used += grapheme.width
        fits
      }
      // a cut that lands just after a blank would leave `one …`; the ellipsis belongs against the last word
      val words  = kept.toVector
      val shown  = if ellipsis then words.reverse.dropWhile(_.cluster.isBlank).reverse else words
      shown.foreach { grapheme =>
        spans += Span(grapheme.cluster, grapheme.style)
        last = grapheme.style
      }
      val cut    = spans.result()
      Line(if ellipsis then cut :+ Span("…", last) else cut)
