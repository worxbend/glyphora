package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, Symbols}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class HeatmapSpec extends AnyFunSuite:

  test("a heatmap maps values onto the shade ramp"):
    val buffer = rendered(Heatmap(Seq(Seq(0.0, 0.5, 1.0))), 3, 1)
    assert(buffer.get(0, 0).symbol == " ")
    assert(buffer.get(1, 0).symbol == "▒")
    assert(buffer.get(2, 0).symbol == "█")

  test("heatmap rows clip to the area"):
    val buffer = Buffer(Rect(0, 0, 1, 2))
    Heatmap(Seq(Seq(1.0), Seq(1.0), Seq(1.0))).render(buffer.area, buffer)
    assert(trimmedLines(buffer) == Seq("█", "█"))

  test("a positive-infinity cell draws full shade and finite cells scale against the largest finite value"):
    val buffer = rendered(Heatmap(Seq(Seq(1.0, Double.PositiveInfinity))), 2, 1)
    assert(buffer.get(0, 0).symbol == "█")
    assert(buffer.get(1, 0).symbol == "█")

  test("a NaN cell draws the empty shade"):
    val buffer = rendered(Heatmap(Seq(Seq(Double.NaN, 1.0))), 2, 1)
    assert(buffer.get(0, 0).symbol == " ")
    assert(buffer.get(1, 0).symbol == "█")

  test("colorRamp renders solid blocks colored by normalized ramp value"):
    val ramp   = ColorRamp.Heat
    val buffer = rendered(Heatmap(Seq(Seq(0.0, 0.5, 1.0)), HeatmapOptions(colorRamp = Some(ramp))), 3, 1)
    assert(buffer.get(0, 0).symbol == Symbols.Block.Full)
    assert(buffer.get(1, 0).symbol == Symbols.Block.Full)
    assert(buffer.get(2, 0).symbol == Symbols.Block.Full)
    assert(buffer.get(0, 0).style.fg == Some(ramp.at(0.0)))
    assert(buffer.get(1, 0).style.fg == Some(ramp.at(0.5)))
    assert(buffer.get(2, 0).style.fg == Some(ramp.at(1.0)))

  test("rowLabels, columnLabels, and showLegend render around the grid"):
    val heatmap = Heatmap(
      values = Seq(Seq(0.0, 5.0, 10.0), Seq(10.0, 5.0, 0.0)),
      options = HeatmapOptions(
        colorRamp = Some(ColorRamp.Traffic),
        rowLabels = Seq("r1", "r2"),
        columnLabels = Seq("A", "B", "C"),
        showLegend = true,
      ),
    )
    val buffer  = rendered(heatmap, width = 20, height = 4)
    val lines   = trimmedLines(buffer)
    assert(lines.size == 4)
    assert(lines(0).contains("ABC"))
    assert(lines(1).startsWith("r1"))
    assert(lines(2).startsWith("r2"))
    assert(lines(3).contains("0 "))
    assert(lines(3).contains("10"))
