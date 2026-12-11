package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Color, Style}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class LineGaugeSpec extends AnyFunSuite:

  test("it measures exactly one row whatever the width"):
    assert(LineGauge(0.5).heightAt(40).contains(1))

  test("renders the label then filled and unfilled line segments"):
    val buffer = rendered(LineGauge(0.5), 12, 1)
    assert(trimmedLines(buffer) == Seq("50% ━━━━────"))

  test("zero and full ratios fill nothing and everything"):
    assert(trimmedLines(rendered(LineGauge(0.0), 8, 1)) == Seq("0% ─────"))
    assert(trimmedLines(rendered(LineGauge(1.0), 9, 1)) == Seq("100% ━━━━"))

  test("a NaN ratio reads as no progress"):
    assert(trimmedLines(rendered(LineGauge(Double.NaN), 8, 1)) == Seq("0% ─────"))

  test("a negative ratio clamps to empty"):
    assert(trimmedLines(rendered(LineGauge(-0.3), 8, 1)) == Seq("0% ─────"))

  test("a ratio above one clamps to full"):
    assert(trimmedLines(rendered(LineGauge(1.7), 9, 1)) == Seq("100% ━━━━"))

  test("a NaN ratio paints no cell in the filled style"):
    val gauge  = LineGauge(Double.NaN, label = ProgressLabel.Hidden, filledStyle = Style.Default.withFg(Color.Magenta))
    val buffer = rendered(gauge, 8, 1)
    assert((0 until 8).forall(x => !buffer.get(x, 0).style.fg.contains(Color.Magenta)))
