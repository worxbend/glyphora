package io.worxbend.tui.dsl

import io.worxbend.tui.macros.{TableColumnSpec, TableSpec, deriveTable}
import io.worxbend.tui.testsupport.{FuzzGen, FuzzHarness}

import org.scalatest.funsuite.AnyFunSuite

final class TableDerivationFuzzSpec extends AnyFunSuite:

  private final case class EdgeRow(
      score: Double,
      count: Int,
      label: String,
      optScore: Option[Double],
      optCount: Option[Int],
      optLabel: Option[String],
  )

  private val spec: TableSpec[EdgeRow] = deriveTable[EdgeRow]

  private val edgeInts: IndexedSeq[Int] =
    IndexedSeq(Int.MinValue, Int.MinValue + 1, -1000, -1, 0, 1, 1000, Int.MaxValue - 1, Int.MaxValue)

  private def nextEdgeInt(gen: FuzzGen): Int =
    if gen.nextBoolean() then gen.choose(edgeInts) else gen.nextInt()

  private def nextEdgeString(gen: FuzzGen): String =
    gen.nextInt(4) match
      case 0 => ""
      case 1 => gen.nextAsciiString(12)
      case 2 => gen.nextUnicodeString(10)
      case _ => gen.choose(IndexedSeq("a", "A", "z", "Z", "0", "9", " ", "\t", "é", "É"))

  private def nextEdgeRow(gen: FuzzGen): EdgeRow =
    EdgeRow(
      score = gen.nextDoubleSpecial(),
      count = nextEdgeInt(gen),
      label = nextEdgeString(gen),
      optScore = if gen.nextInt(4) == 0 then None else Some(gen.nextDoubleSpecial()),
      optCount = if gen.nextInt(4) == 0 then None else Some(nextEdgeInt(gen)),
      optLabel = if gen.nextInt(4) == 0 then None else Some(nextEdgeString(gen)),
    )

  private def checkTotalOrderLaws(col: TableColumnSpec[EdgeRow], a: EdgeRow, b: EdgeRow, c: EdgeRow): Unit =
    assert(col.compare(a, a) == 0, s"${col.fieldName}: reflexivity failed for ${col.format(a)}")
    assert(col.compare(b, b) == 0, s"${col.fieldName}: reflexivity failed for ${col.format(b)}")
    assert(col.compare(c, c) == 0, s"${col.fieldName}: reflexivity failed for ${col.format(c)}")

    val ab = Integer.signum(col.compare(a, b))
    val ba = Integer.signum(col.compare(b, a))
    assert(ab == -ba, s"${col.fieldName}: antisymmetry failed for (${col.format(a)}, ${col.format(b)})")

    val bc = Integer.signum(col.compare(b, c))
    val ac = Integer.signum(col.compare(a, c))
    if ab <= 0 && bc <= 0 then
      assert(
        ac <= 0,
        s"${col.fieldName}: transitivity failed for (${col.format(a)}, ${col.format(b)}, ${col.format(c)})",
      )
    if ab == 0 && bc == 0 then
      assert(
        ac == 0,
        s"${col.fieldName}: equivalence transitivity failed for (${col.format(a)}, ${col.format(b)}, ${col.format(c)})",
      )

  test("fuzz deriveTable column comparators obey reflexivity, antisymmetry, and transitivity on edge values"):
    FuzzHarness.check("TableSpec.totalOrder", iterations = 500) { gen =>
      val a = nextEdgeRow(gen)
      val b = nextEdgeRow(gen)
      val c = nextEdgeRow(gen)
      spec.columns.foreach { col =>
        val _ = col.format(a)
        checkTotalOrderLaws(col, a, b, c)
      }
    }

  test("fuzz dataTableOf sorting preserves row count and total order across ascending and descending sorts"):
    FuzzHarness.check("TableSpec.dataTableOfSort", iterations = 200) { gen =>
      val count = gen.nextIntBetween(0, 24)
      val rows  = Vector.fill(count)(nextEdgeRow(gen))
      val colIx = gen.nextInt(spec.columns.size)
      val col   = spec.columns(colIx)
      val state = DataTableState()

      // Ascending
      state.sortBy(colIx)
      val ascElem = dataTableOf(rows, state, spec)
      val ascRows = ascElem.table.visibleRows(state)
      assert(ascRows.length == count)
      ascRows.sliding(2).foreach { pair =>
        if pair.size == 2 then
          val left  = rows(pair(0).key)
          val right = rows(pair(1).key)
          assert(col.compare(left, right) <= 0, s"${col.fieldName} asc order violated")
      }

      // Descending
      state.sortBy(colIx)
      val descElem = dataTableOf(rows, state, spec)
      val descRows = descElem.table.visibleRows(state)
      assert(descRows.length == count)
      descRows.sliding(2).foreach { pair =>
        if pair.size == 2 then
          val left  = rows(pair(0).key)
          val right = rows(pair(1).key)
          assert(col.compare(left, right) >= 0, s"${col.fieldName} desc order violated")
      }
    }
