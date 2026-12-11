package io.worxbend.tui.widgets

/** One [[DataTable]] row: a stable identity plus the text cells the table sorts, filters and draws.
  *
  * The key is what lets a selection survive everything the widget does to the row order: [[DataTable.render]] records
  * the selected row's key on every frame and re-anchors the highlight to the same key after a re-sort or a data
  * refresh, so a table of processes keeps its highlight on the same PID instead of on whatever row number it happened
  * to occupy. Keys are compared with `==`; give each row a key that is unique within the table — when two rows share
  * one, the first in view order is the one the selection anchors to.
  *
  * `cells` is a projection of the record into display text: the table sorts and filters on these strings exactly as it
  * always has, and the record itself never has to be parsed back out of its own formatting.
  */
final case class KeyedRow[K](key: K, cells: Seq[String])

/** Rows a [[DataTable]] asks for one at a time, for data too large or too remote to hold as a sequence: a million
  * records behind a query, a log indexed on disk. Implement `count` and `apply`; the table reads only the rows it can
  * paint — the body window, the selected row's key, the rows of the current page — so rendering costs the viewport and
  * not the data.
  *
  * A provider *is* a `Seq[KeyedRow[K]]`, so it goes wherever a row sequence went, `DataTable(columns, rows, widths)`
  * included, and a plain `Vector` of rows needs no adapter at all. Three things follow from that:
  *
  *   - `state.sort` and `state.filter` are offered to the provider first, through [[view]]: a provider over a store
  *     answers them *at the source* — `ORDER BY`, `WHERE` — with another provider, and the table reads that one a row
  *     at a time like any other. A provider that answers `None` (the default) is sorted and filtered by the table,
  *     which walks every row once per sort or filter change and memoises the result in [[DataTableState]].
  *   - The memoised view is keyed by the provider's identity, as it is for a sequence: keep one provider instance while
  *     its contents stand, replace it (or call `state.invalidate()`) when they change.
  *   - [[DataTable.selectKey]] and a selection whose row has moved since the last frame scan for the key, which is as
  *     expensive as the provider makes `apply`; a selection whose row has not moved is confirmed with one read.
  *
  * `toString` names the count rather than printing a million rows. Equality is the sequence's structural equality and
  * is never consulted by the table, which compares providers with `eq`.
  */
abstract class TableRows[K]
    extends scala.collection.immutable.AbstractSeq[KeyedRow[K]]
    with scala.collection.immutable.IndexedSeq[KeyedRow[K]]:

  /** How many rows there are; answered on every frame, so it must be cheap. */
  def count: Int

  /** Row `index`, in `0 until count`. The table calls this only for rows it is about to paint or anchor to. */
  def apply(index: Int): KeyedRow[K]

  /** These rows sorted by `sort` and keeping only the rows `filter` matches, answered at the source, or `None` to have
    * the table sort and filter them itself. Asked only when there is a sort or a filter, and once per change of either
    * (the answer is memoised like the table's own view). The table's own rules are what a source should mirror: the
    * filter keeps a row when any cell contains the text, ignoring case; the sort compares one column, numerically when
    * every cell in it is a number. Called on the render thread, so a source that has to query should answer from a
    * result it fetched ahead of time rather than block the frame.
    */
  def view(sort: Option[ColumnSort], filter: String): Option[TableRows[K]] =
    val _ = (sort, filter)
    None

  final def length: Int = count

  override def toString: String = s"TableRows(count = $count)"

object TableRows:

  /** `rows` seen as a provider — for a caller that has a provider-typed slot to fill from a sequence it already holds.
    * A `DataTable` needs no such wrapping, since it takes the sequence as it is.
    */
  def from[K](rows: Seq[KeyedRow[K]]): TableRows[K] =
    val indexed = rows.toIndexedSeq
    new TableRows[K]:
      def count: Int                     = indexed.length
      def apply(index: Int): KeyedRow[K] = indexed(index)
