package io.worxbend.tui.dsl

import io.worxbend.tui.core.Constraint
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger

/** `table(rows)` hands `Table` its rows converted to lines; the conversion must stop at the rows the area can show. */
final class TableRowConversionSpec extends AnyFunSuite:

  /** One table row that counts how often its cells are walked, which is what converting it to lines does. */
  private final class CountedRow(cells: Seq[String], walks: AtomicInteger)
      extends scala.collection.immutable.AbstractSeq[String]:
    def apply(index: Int): String           = cells(index)
    def length: Int                         = cells.length
    override def iterator: Iterator[String] =
      val _ = walks.incrementAndGet()
      cells.iterator

  test("a table over ten thousand rows converts only the rows a three-row area draws"):
    val walks = AtomicInteger(0)
    val rows  = Vector.tabulate(10_000)(index => CountedRow(Seq(s"row $index"), walks))
    val frame = rendered(table(rows, Constraint.Fill(1)).widget, 12, 3)
    assert(trimmedLines(frame) == Seq("row 0", "row 1", "row 2"))
    assert(walks.get() <= 6, s"${walks.get()} rows were converted to draw three")
