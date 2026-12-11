package io.worxbend.tui.dsl

import io.worxbend.tui.testsupport.BufferAssertions.{cellDifferences, rendered}

import org.scalatest.funsuite.AnyFunSuite

/** The factories that take a widget's options bundle: with the default bundle they draw exactly what the bare call
  * draws, and a knob in the bundle reaches the widget.
  */
final class OptionsBundleFactorySpec extends AnyFunSuite:

  private val load = Seq(("a", 2L), ("b", 8L), ("c", 5L))

  test("barChart with BarChartOptions() draws the same buffer as the bare call"):
    val bare    = rendered(barChart(load).widget, 12, 6)
    val bundled = rendered(barChart(load, BarChartOptions()).widget, 12, 6)
    assert(cellDifferences(bundled, bare).isEmpty)

  test("barChart hands its options bundle to the widget"):
    val buffer = rendered(barChart(Seq(("a", 8L)), BarChartOptions(barWidth = 1)).widget, 3, 4)
    assert(buffer.get(0, 0).symbol == "█", "the bar's first column")
    assert(buffer.get(1, 0).symbol == " ", "the bar is one column wide, not the default three")

  test("calendar with CalendarOptions() draws the same buffer as the bare call"):
    val bare    = rendered(calendar(2026, 7, Some(14)).widget, 20, 8)
    val bundled = rendered(calendar(2026, 7, Some(14), CalendarOptions()).widget, 20, 8)
    assert(cellDifferences(bundled, bare).isEmpty)

  test("calendar hands its options bundle to the widget"):
    val buffer = rendered(calendar(2026, 7, None, CalendarOptions(showTitle = false)).widget, 20, 8)
    assert(buffer.get(0, 0).symbol == "M", "with the title off the weekday header takes the first row")
