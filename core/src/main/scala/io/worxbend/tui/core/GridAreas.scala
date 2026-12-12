package io.worxbend.tui.core

/** Named grid areas from a text template, the way CSS `grid-template-areas` spells them.
  *
  * Each string is one row; whitespace separates its cells; a name repeated across neighbouring cells makes that name's
  * area span them, and a `.` leaves a cell unnamed. `GridAreas.parse("top top", "main side")` names a two-column top
  * bar over two single cells.
  */
object GridAreas:

  /** The placement each name covers, or why the template is not a grid: rows of different lengths, or a name whose
    * cells do not form one filled rectangle.
    */
  def parse(rows: String*): Either[String, Map[String, GridPlacement]] =
    parseRows(rows).flatMap(collectAreas)

  private def parseRows(rows: Seq[String]): Either[String, Array[Array[String]]] =
    val parsedRows = new Array[Array[String]](rows.size)
    var expected   = -1
    var mismatch   = false
    var r          = 0
    val it         = rows.iterator
    while it.hasNext && !mismatch do
      val trimmed = it.next().trim
      val cells   = if trimmed.isEmpty then Array.empty[String] else trimmed.split("\\s+")
      if expected < 0 then expected = cells.length
      else if cells.length != expected then mismatch = true
      parsedRows(r) = cells
      r += 1
    if mismatch then Left(s"every template row must have $expected cells: ${rows.mkString(" / ")}")
    else Right(parsedRows)

  private def collectAreas(parsedRows: Array[Array[String]]): Either[String, Map[String, GridPlacement]] =
    val areas = scala.collection.mutable.LinkedHashMap.empty[String, AreaBounds]
    var r     = 0
    while r < parsedRows.length do
      val row = parsedRows(r)
      var c   = 0
      while c < row.length do
        val name = row(c)
        if name != "." then
          areas.get(name) match
            case Some(bounds) => bounds.include(r, c)
            case None         => areas.put(name, AreaBounds(r, c))
        c += 1
      r += 1

    var badArea: Option[String] = None
    val builder                 = Map.newBuilder[String, GridPlacement]
    val areaIt                  = areas.iterator
    while areaIt.hasNext && badArea.isEmpty do
      val (name, bounds) = areaIt.next()
      if bounds.isRectangle then builder += (name -> bounds.toPlacement)
      else badArea = Some(name)

    badArea match
      case Some(name) => Left(s"grid area '$name' is not a rectangle")
      case None       => Right(builder.result())

  private final class AreaBounds(row: Int, col: Int):
    private var minRow: Int = row
    private var minCol: Int = col
    private var maxRow: Int = row
    private var maxCol: Int = col
    private var count: Int  = 1

    def include(row: Int, col: Int): Unit =
      if row < minRow then minRow = row
      if col < minCol then minCol = col
      if row > maxRow then maxRow = row
      if col > maxCol then maxCol = col
      count += 1

    private def height: Int = maxRow - minRow + 1
    private def width: Int  = maxCol - minCol + 1

    def isRectangle: Boolean       = count.toLong == height.toLong * width
    def toPlacement: GridPlacement = GridPlacement(minRow, minCol, height, width)
