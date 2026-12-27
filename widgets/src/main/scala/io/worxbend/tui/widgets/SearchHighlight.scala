package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Color, Modifiers, Rect, Style}

import java.text.Normalizer
import java.util.Locale

/** The one search matcher and highlighter behind every searched view — [[Log]], [[ScrollView]], [[Searchable]] and
  * [[TextAreaState]]'s incremental search.
  *
  * Matching works on grapheme clusters, never on `char`s: a needle of `n` clusters matches `n` consecutive clusters of
  * a row, compared after NFC normalisation (so `é` matches `e` + combining acute) and, unless the query holds a capital
  * letter, after lower-casing. Matches do not overlap. Columns come from [[CharWidth]], so a match over wide CJK text
  * or an emoji spans the columns the terminal draws.
  */
private[widgets] object SearchHighlight:

  /** The highlight of a match that is not current. */
  val DefaultMatchStyle: Style = Style.of(Color.Black, Color.Yellow)

  /** The highlight of the current match. */
  val DefaultCurrentStyle: Style = Style.of(Color.Black, Color.BrightRed).bold

  /** One drawn cluster of a row: where it starts and how many columns it covers. */
  final case class Glyph(cluster: String, column: Int, width: Int)

  /** The non-overlapping `[start, end)` cluster ranges of `clusters` that match `query`. */
  def clusterMatches(clusters: IndexedSeq[String], query: String): Vector[(Int, Int)] =
    val sensitive = query.exists(_.isUpper)
    val needle    = needleOf(query, sensitive)
    clusterMatchesPrepared(clusters, needle, sensitive)

  private def clusterMatchesPrepared(
      clusters: IndexedSeq[String],
      needle: Vector[String],
      sensitive: Boolean,
  ): Vector[(Int, Int)] =
    if needle.isEmpty || clusters.size < needle.size then Vector.empty
    else
      val lps   = prefixTable(needle)
      val found = Vector.newBuilder[(Int, Int)]
      var idx   = 0
      var j     = 0
      while idx < clusters.size do
        val current = fold(clusters(idx), sensitive)
        while j > 0 && current != needle(j) do j = lps(j - 1)
        if current == needle(j) then j += 1
        if j == needle.size then
          val end = idx + 1
          found += ((end - needle.size, end))
          j = 0
        idx += 1
      found.result()

  private def prefixTable(needle: Vector[String]): Array[Int] =
    val lps = new Array[Int](needle.size)
    var len = 0
    var i   = 1
    while i < needle.size do
      while len > 0 && needle(i) != needle(len) do len = lps(len - 1)
      if needle(i) == needle(len) then
        len += 1
        lps(i) = len
      i += 1
    lps

  /** Every match of `query` over `rows`, row `i` of the result being row `i` of the input. */
  def find(rows: IndexedSeq[IndexedSeq[Glyph]], query: String): Vector[SearchMatch] =
    if query.isEmpty then Vector.empty
    else
      val sensitive = query.exists(_.isUpper)
      val needle    = needleOf(query, sensitive)
      if needle.isEmpty then Vector.empty
      else
        rows.indices.iterator.flatMap { row =>
          val glyphs = rows(row)
          if glyphs.size < needle.size then Iterator.empty
          else
            clusterMatchesPrepared(glyphs.map(_.cluster), needle, sensitive).iterator.map { (from, until) =>
              val first = glyphs(from)
              val last  = glyphs(until - 1)
              SearchMatch(row, first.column, last.column + last.width - first.column)
            }
        }.toVector

  /** The clusters `text` draws as, with their columns — zero-width clusters are not drawn, so they take no column. */
  def glyphsOf(text: String): IndexedSeq[Glyph] =
    val glyphs = IndexedSeq.newBuilder[Glyph]
    var column = 0
    CharWidth.graphemeClusters(CharWidth.withoutControls(text)).foreach { cluster =>
      val width = CharWidth.of(cluster)
      if width > 0 then
        glyphs += Glyph(cluster, column, width)
        column += width
    }
    glyphs.result()

  /** The rows of `region` as they were drawn into `buffer`, columns counted from `region.x`; rows outside the buffer
    * come back empty.
    */
  def glyphsIn(buffer: Buffer, region: Rect): IndexedSeq[IndexedSeq[Glyph]] =
    val drawn = region.intersection(buffer.area)
    (region.y until region.bottom).map { y =>
      if y < drawn.y || y >= drawn.bottom then IndexedSeq.empty
      else
        (drawn.x until drawn.right).iterator
          .filterNot(x => buffer.isContinuation(x, y))
          .map { x =>
            val cell   = buffer.get(x, y)
            val symbol = if cell.style.modifiers.hasAny(Modifiers.Hidden) then " " else cell.symbol
            Glyph(symbol, x - region.x, math.max(1, CharWidth.of(symbol)))
          }
          .toIndexedSeq
    }

  /** Patches the match styles over every match of `state`, a match at content `(row, column)` landing at
    * `(originX + rowShift(row) + column, originY + row)`; nothing is painted outside `clip`. `rowShift` is how far a
    * row's own alignment moved it right of `originX` — zero for left-aligned content — and is asked only about rows
    * that land inside `clip`.
    */
  def paint(
      buffer: Buffer,
      clip: Rect,
      originX: Int,
      originY: Int,
      state: SearchState,
      matchStyle: Style,
      currentStyle: Style,
      rowShift: Int => Int = _ => 0,
  ): Unit =
    val current = state.current
    state.matches.iterator.zipWithIndex.foreach { (hit, index) =>
      val y      = originY + hit.row
      val region =
        if y < clip.y || y >= clip.bottom then Rect(0, 0, 0, 0)
        else Rect(originX + rowShift(hit.row) + hit.column, y, hit.width, 1).intersection(clip)
      if !region.isEmpty then
        val style = if current.contains(index) then currentStyle else matchStyle
        buffer.mapStyle(region)(_.patch(style))
    }

  private def needleOf(query: String, sensitive: Boolean): Vector[String] =
    CharWidth.graphemeClusters(Normalizer.normalize(query, Normalizer.Form.NFC)).map(fold(_, sensitive)).toVector

  private def fold(cluster: String, sensitive: Boolean): String =
    if cluster.length == 1 && cluster.charAt(0) < 0x80 then
      if sensitive then cluster else cluster.toLowerCase(Locale.ROOT)
    else
      val composed = Normalizer.normalize(cluster, Normalizer.Form.NFC)
      if sensitive then composed else composed.toLowerCase(Locale.ROOT)
