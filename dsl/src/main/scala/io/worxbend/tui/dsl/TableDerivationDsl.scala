package io.worxbend.tui.dsl

import java.util.Locale

import io.worxbend.tui.core.{Alignment, Constraint}
import io.worxbend.tui.macros.{TableColumnAlign, TableSpec}
import io.worxbend.tui.widgets as w

/** Bridges a compile-time-derived [[TableSpec]] to [[dataTable]] with typed column headers, alignments, and sort
  * comparators.
  *
  * Sorting delegates to `spec.columns(col).compare` through [[io.worxbend.tui.widgets.TableRows.view TableRows.view]],
  * so custom domain types, `Duration`, `BigDecimal`, and `Option` values sort by their true Scala ordering rather than
  * by string heuristics. Filtering matches any formatted cell case-insensitively (`Locale.ROOT`), matching `DataTable`.
  *
  * When `options.alignments` is empty, alignments are populated from `spec`; an explicit `options.alignments` wins.
  */
def dataTableOf[A](
    rows: Seq[A],
    state: w.DataTableState[Int],
    spec: TableSpec[A],
    widths: Seq[Constraint] = Seq.empty,
    options: w.DataTableOptions = w.DataTableOptions(),
): DataTableElement[Int] =
  val columns    = spec.columns.toVector
  val headers    = columns.map(_.header)
  val alignments =
    if options.alignments.nonEmpty then options.alignments
    else
      columns.map { col =>
        col.align match
          case TableColumnAlign.Left   => Alignment.Left
          case TableColumnAlign.Center => Alignment.Center
          case TableColumnAlign.Right  => Alignment.Right
      }
  val indexed    = rows.iterator.zipWithIndex.map { case (value, index) =>
    val cells = columns.map(_.format(value))
    (value, w.KeyedRow(index, cells))
  }.toVector

  val provider = new w.TableRows[Int]:
    def count: Int                         = indexed.length
    def apply(index: Int): w.KeyedRow[Int] = indexed(index)._2

    override def view(sort: Option[w.ColumnSort], filter: String): Option[w.TableRows[Int]] =
      val filtered =
        if filter.isEmpty then indexed
        else
          val needle = filter.toLowerCase(Locale.ROOT)
          indexed.filter(_._2.cells.exists(_.toLowerCase(Locale.ROOT).contains(needle)))
      val ordered  = sort match
        case None                            => filtered
        case Some(w.ColumnSort(colIdx, dir)) =>
          columns.lift(colIdx) match
            case None         => filtered
            case Some(column) =>
              val sorted = filtered.sortWith((a, b) => column.compare(a._1, b._1) < 0)
              dir match
                case w.SortDirection.Ascending  => sorted
                case w.SortDirection.Descending => sorted.reverse
      Some(w.TableRows.from(ordered.map(_._2)))

  dataTable(w.DataTable(headers, provider, widths, options.copy(alignments = alignments)), state)
