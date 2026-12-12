package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect}
import io.worxbend.tui.testsupport.BufferAssertions.{line, rendered}

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

final class MarqueeSpec extends AnyFunSuite:

  test("at rest the content is followed by the gap and then its next repetition"):
    assert(line(rendered(Marquee("news", 0.millis), 10, 1), 0) == "news    ne")

  test("one cell's worth of time scrolls the content one cell left"):
    assert(line(rendered(Marquee("news", 125.millis), 6, 1), 0) == "ews   ")

  test("a phase equal to content plus gap wraps back to the start"):
    assert(line(rendered(Marquee("news", 1000.millis), 6, 1), 0) == "news  ")

  test("the gap sets the blank run between repetitions"):
    assert(line(rendered(Marquee("news", 0.millis, gap = 1), 10, 1), 0) == "news news ")

  test("a zero speed parks the content at offset zero"):
    assert(line(rendered(Marquee("news", 5.seconds, cellsPerSecond = 0.0), 6, 1), 0) == "news  ")

  test("a NaN speed parks the content at offset zero"):
    assert(line(rendered(Marquee("news", 5.seconds, cellsPerSecond = Double.NaN), 6, 1), 0) == "news  ")

  test("empty content leaves the row blank"):
    assert(line(rendered(Marquee("", 0.millis), 6, 1), 0) == "      ")

  test("oversized rect does not overflow index or spin beyond buffer bounds"):
    val buffer = Buffer(Rect(0, 0, 10, 1))
    Marquee("a", 250.millis).render(Rect(0, 0, Int.MaxValue, 1), buffer)
    assert(line(buffer, 0) == "   a    a ")

  test("wide cluster near Int.MaxValue does not overflow x or loop"):
    val area   = Rect(Int.MaxValue - 1, 0, 1, 1)
    val buffer = Buffer(area)
    Marquee("漢", 0.millis, gap = 0).render(area, buffer)
    assert(buffer.get(Int.MaxValue - 1, 0) == Cell.Empty)
