package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Rect, Style}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class PieChartSpec extends AnyFunSuite:

  test("a pie chart fills a disc and renders the legend with percentages"):
    val text = trimmedLines(rendered(PieChart(Seq(("a", 3.0), ("b", 1.0))), 30, 9)).mkString("\n")
    assert(text.contains("█"))
    assert(text.contains("■ a 75%"))
    assert(text.contains("■ b 25%"))

  test("pie sectors use distinct palette styles"):
    val buffer = rendered(PieChart(Seq(("a", 1.0), ("b", 1.0)), showLegend = false), 12, 7)
    val colors = (for
      y <- 0 until 7
      x <- 0 until 12
      cell = buffer.get(x, y)
      if cell.symbol == "█"
    yield cell.style.fg).distinct
    assert(colors.size == 2)

  test("a pie legend stays inside the area when it is wider than the widget"):
    val pie    = PieChart(Seq(("a-very-long-series-label", 1.0)))
    val buffer = Buffer(Rect(0, 0, 20, 3))
    pie.render(Rect(10, 0, 10, 3), buffer)
    // the legend cannot fit next to a disc, but it must not paint to the left of x = 10 either
    assert(trimmedLines(buffer).forall(line => line.take(10).isBlank))

  test("a NaN slice leaves later sectors in their own colours"):
    val data   = Seq(("a", 1.0), ("b", Double.NaN), ("c", 1.0), ("d", 1.0))
    val buffer = rendered(PieChart(data, showLegend = false), 12, 7)
    val colors = (for
      y <- 0 until 7
      x <- 0 until 12
      cell = buffer.get(x, y)
      if cell.symbol == "█"
    yield cell.style.fg).distinct
    assert(colors.size == 3)

  test("a negative slice reads 0% in the legend"):
    val lines = trimmedLines(rendered(PieChart(Seq(("a", 3.0), ("b", -1.0))), 30, 9))
    assert(lines.exists(_.endsWith("■ b 0%")))

  test("pie chart cycles a List palette identically to a Vector palette"):
    val styles = List(Style.Default.withFg(Color.Yellow), Style.Default.withFg(Color.Magenta))
    val data   = Seq(("a", 1.0), ("b", 1.0), ("c", 1.0))
    assert(
      rendered(PieChart(data, styles = styles), 24, 7) ==
        rendered(PieChart(data, styles = styles.toVector), 24, 7)
    )
