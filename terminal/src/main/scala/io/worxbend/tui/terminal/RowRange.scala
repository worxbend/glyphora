package io.worxbend.tui.terminal

/** An inclusive, zero-based band of terminal rows — the unit [[Backend.scrollRegionUp]] operates on.
  *
  * Rows only, and deliberately not a [[io.worxbend.tui.core.Rect]]: a `Rect` carries columns, and the terminal's own
  * scroll region has no column margins on the emulators this library targets. Handing one over would promise a
  * horizontal bound that the sequence then quietly ignores, moving the full width of every row inside the band.
  *
  * `bottom` is inclusive because that is how DECSTBM reads and how every reference for it is written; an exclusive
  * bound here would put an off-by-one between this type and the specification it exists to express.
  */
final case class RowRange(top: Int, bottom: Int):
  require(top >= 0, s"a row range starts at or after row 0, got $top")
  require(bottom >= top, s"a row range ends at or after it starts, got $top..$bottom")

  /** How many rows the band covers — at least one, since `bottom` is inclusive. */
  def height: Int = bottom - top + 1
