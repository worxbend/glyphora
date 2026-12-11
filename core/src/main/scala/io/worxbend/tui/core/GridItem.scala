package io.worxbend.tui.core

/** One child's request to [[GridLayout.autoFlow]]: a fixed position, or none and let the flow choose, plus its spans.
  */
final case class GridItem(position: Option[GridCell], rowSpan: Int, colSpan: Int)

/** A zero-based row and column in a grid. Immutable geometry, safe to share between threads. */
final case class GridCell(row: Int, col: Int)

object GridItem:

  /** The next free cell in reading order, one track each way. */
  val auto: GridItem = GridItem(None, 1, 1)

  /** The next free run of cells that fits `rowSpan` x `colSpan`. */
  def span(rowSpan: Int, colSpan: Int): GridItem = GridItem(None, rowSpan, colSpan)

  /** Exactly at `(row, col)`, covering `rowSpan` x `colSpan` tracks. */
  def at(row: Int, col: Int, rowSpan: Int = 1, colSpan: Int = 1): GridItem =
    GridItem(Some(GridCell(row, col)), rowSpan, colSpan)
