package io.worxbend.tui.core

/** Where one child sits in a [[GridLayout]]: the top-left track it starts in and how many tracks it covers each way.
  *
  * Rows and columns count from zero. A span below one is read as one, so a placement always names at least one cell.
  */
final case class GridPlacement(row: Int, col: Int, rowSpan: Int = 1, colSpan: Int = 1):

  /** The spans as the grid spends them: never below one. */
  def rows: Int = math.max(1, rowSpan)

  /** @see [[rows]] */
  def cols: Int = math.max(1, colSpan)
