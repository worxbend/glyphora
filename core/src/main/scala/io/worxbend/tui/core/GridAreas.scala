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
    val cells = rows.map(_.trim.split("\\s+").toVector.filter(_.nonEmpty)).toVector
    val width = cells.headOption.map(_.size).getOrElse(0)
    if cells.exists(_.size != width) then Left(s"every template row must have $width cells: ${rows.mkString(" / ")}")
    else
      val named   = for
        (row, r)  <- cells.zipWithIndex
        (name, c) <- row.zipWithIndex
        if name != "."
      yield (name, (r, c))
      val grouped = named.groupMap(_._1)(_._2)
      val areas   = grouped.map { (name, positions) =>
        val top    = positions.map(_._1).min
        val left   = positions.map(_._2).min
        val height = positions.map(_._1).max - top + 1
        val width  = positions.map(_._2).max - left + 1
        name -> (GridPlacement(top, left, height, width), positions.size == height * width)
      }
      areas.collectFirst { case (name, (_, false)) => name } match
        case Some(name) => Left(s"grid area '$name' is not a rectangle")
        case None       => Right(areas.map((name, area) => name -> area._1))
