package io.worxbend.tui.core

/** The column and row tracks one [[GridLayout]] solved for one area — see [[GridLayout.tracks]]. */
final case class GridTracks(columns: Seq[Rect], rows: Seq[Rect])

/** A two-axis layout: a list of column [[Constraint]]s and a list of row constraints, each solved by the same
  * [[LayoutSolver]] a one-axis [[Layout]] uses, with a gap between neighbouring tracks.
  *
  * The grid owns geometry only. It says where track `i` runs ([[tracks]]) and which rectangle a [[GridPlacement]]
  * covers ([[cell]]): a span covers its tracks *and* the gaps between them, so a top bar spanning two columns is one
  * rectangle wide enough to reach the far edge. Which child goes where is the caller's — explicit placements,
  * [[GridLayout.autoFlow]] for children that did not say, or a template of named areas parsed by [[GridAreas]].
  *
  * Columns are solved first and do not depend on the rows, so a caller measuring an `Auto` row can ask for the widths
  * the columns came out at before it decides the row heights.
  *
  * Immutable and safe to share between threads; a `final class` with builders, like [[Layout]], so a new field is not a
  * breaking change.
  */
final class GridLayout private (
    val columns: Seq[Constraint],
    val rows: Seq[Constraint],
    val columnGap: Int,
    val rowGap: Int,
):

  /** The solved tracks with no content measured: `Auto` tracks are laid out as `Fill(1)`. */
  def tracks(area: Rect): GridTracks = tracks(area, _ => None, _ => None)

  /** The solved tracks, with `columnSizes(i)` / `rowSizes(j)` answering how much an `Auto` column / row needs. Column
    * tracks span the area's full height and row tracks its full width; a cell is their intersection.
    */
  def tracks(area: Rect, columnSizes: Int => Option[Int], rowSizes: Int => Option[Int]): GridTracks =
    GridTracks(
      Layout(Direction.Horizontal, columns, columnGap).split(area, columnSizes),
      Layout(Direction.Vertical, rows, rowGap).split(area, rowSizes),
    )

  /** The rectangle `placement` covers in `area` with no content measured. */
  def cell(area: Rect, placement: GridPlacement): Rect = cell(tracks(area), placement)

  /** The rectangle `placement` covers given already-solved `tracks`: from the near edge of its first track to the far
    * edge of its last on each axis. Spans running past the grid are clipped to the tracks that exist; a placement that
    * starts outside the grid covers nothing.
    */
  def cell(tracks: GridTracks, placement: GridPlacement): Rect =
    val cols = covered(tracks.columns, placement.col, placement.cols)
    val rows = covered(tracks.rows, placement.row, placement.rows)
    (cols, rows) match
      case (Some((first, last)), Some((top, bottom))) =>
        Rect(first.x, top.y, math.max(0, last.right - first.x), math.max(0, bottom.bottom - top.y))
      case _                                          => Rect.Zero

  /** The first and last of `count` tracks from `start`, clipped to the tracks there are. */
  private def covered(tracks: Seq[Rect], start: Int, count: Int): Option[(Rect, Rect)] =
    if start < 0 || start >= tracks.size then None
    else Some((tracks(start), tracks(math.min(tracks.size.toLong, start.toLong + count).toInt - 1)))

  /** This grid with `columnGap` blank columns between column tracks and `rowGap` blank rows between row tracks. */
  def withGap(columnGap: Int, rowGap: Int): GridLayout = new GridLayout(columns, rows, columnGap, rowGap)

  override def equals(other: Any): Boolean =
    other match
      case that: GridLayout =>
        columns == that.columns && rows == that.rows && columnGap == that.columnGap && rowGap == that.rowGap
      case _                => false

  override def hashCode(): Int = ((columns.hashCode() * 31 + rows.hashCode()) * 31 + columnGap) * 31 + rowGap

  override def toString: String = s"GridLayout($columns, $rows, columnGap=$columnGap, rowGap=$rowGap)"

object GridLayout:

  /** A grid of `columns` x `rows` tracks with no gap; add one with [[GridLayout.withGap]]. */
  def apply(columns: Seq[Constraint], rows: Seq[Constraint]): GridLayout = new GridLayout(columns, rows, 0, 0)

  /** Resolves every item to a placement on a grid `columns` wide, in the order given.
    *
    * Fixed items are placed first, where they asked to be, so a flowed item never lands on top of one. Each flowed item
    * then takes the first run of free cells, in reading order, that its spans fit into, starting the search where the
    * previous flowed item ended — CSS grid's "sparse" auto-placement, so the flow never goes back to fill an earlier
    * hole. A column span wider than the grid is narrowed to the grid. Rows grow as far as the items need; the caller
    * decides how many row tracks to solve.
    */
  def autoFlow(columns: Int, items: Seq[GridItem]): Seq[GridPlacement] =
    val width = math.max(1, columns)
    // Keep occupied rectangles sorted by column so `nextSlot` can scan them without per-row sorting or filtering.
    val taken = scala.collection.mutable.ArrayBuffer.empty[GridPlacement]
    items.foreach { item =>
      item.position.foreach { cell =>
        taken += GridPlacement(cell.row, cell.col, item.rowSpan, item.colSpan)
      }
    }
    if taken.length > 1 then taken.sortInPlaceBy(_.col)

    val placements = Vector.newBuilder[GridPlacement]
    placements.sizeHint(items)
    var cursor     = 0L
    val it         = items.iterator
    while it.hasNext do
      val item = it.next()
      item.position match
        case Some(cell) =>
          placements += GridPlacement(cell.row, cell.col, item.rowSpan, item.colSpan)
        case None       =>
          val cols       = math.min(width, math.max(1, item.colSpan))
          val rows       = math.max(1, item.rowSpan)
          val (row, col) = nextSlot(width, rows, cols, cursor, taken)
          // Coordinates beyond the public Int domain are unpaintable, rather than wrapping into an earlier row.
          val placement  = GridPlacement(math.min(row, Int.MaxValue.toLong).toInt, col, rows, cols)
          insertSortedByCol(taken, placement)
          cursor = row * width + col + cols
          placements += placement
    placements.result()

  private def insertSortedByCol(
      taken: scala.collection.mutable.ArrayBuffer[GridPlacement],
      placement: GridPlacement,
  ): Unit =
    var idx = taken.length
    while idx > 0 && taken(idx - 1).col > placement.col do idx -= 1
    taken.insert(idx, placement)

  /** Finds a sparse slot without reserving it. The row stays widened even beyond paintable Int coordinates so the
    * caller advances its cursor from the searched row, not the saturated public placement.
    */
  private def nextSlot(
      width: Int,
      rows: Int,
      cols: Int,
      cursor: Long,
      taken: scala.collection.Seq[GridPlacement],
  ): (Long, Int) =
    var row   = cursor / width
    var from  = (cursor % width).toInt
    var found = false
    var col   = 0
    while !found && row <= Int.MaxValue do
      var candidate       = from.toLong
      var prefixCandidate = 0L
      var minEndRow       = Long.MaxValue
      val rowEnd          = row + rows
      var i               = 0
      val len             = taken.length
      while i < len do
        val p    = taken(i)
        val pEnd = p.row.toLong + p.rows
        if p.row.toLong < rowEnd && pEnd > row then
          if pEnd < minEndRow then minEndRow = pEnd
          val pCol   = p.col.toLong
          val pRight = pCol + p.cols
          if pCol < candidate + cols && pRight > candidate then candidate = pRight
          if from > 0 && pCol < prefixCandidate + cols && pRight > prefixCandidate then prefixCandidate = pRight
        i += 1

      if candidate + cols <= width then
        col = candidate.toInt
        found = true
      else
        // A sparse cursor can leave a usable prefix behind; it is available again on the very next row.
        val next =
          if from > 0 && prefixCandidate + cols <= width then row + 1
          else if minEndRow < Long.MaxValue then minEndRow
          else row + 1
        row = next
        from = 0
    (row, col)
