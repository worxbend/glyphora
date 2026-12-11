package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

final class IndeterminateBarSpec extends AnyFunSuite:

  test("it measures exactly one row whatever the width"):
    assert(IndeterminateBar(0.millis).heightAt(40).contains(1))

  /** One `period` is the whole round trip, so the segment is at the left edge at 0, at the far edge halfway through,
    * and back where it started after a full period — whatever the app's tick rate.
    */
  test("an indeterminate bar bounces its segment between the edges"):
    val period   = 1600.millis
    val atStart  = trimmedLines(rendered(IndeterminateBar(0.millis), 12, 1)).head
    assert(atStart.startsWith("━"))
    val halfway  = trimmedLines(rendered(IndeterminateBar(period / 2), 12, 1)).head
    assert(halfway.endsWith("━"), s"halfway through the bar should be at the far edge, got '$halfway'")
    val returned = trimmedLines(rendered(IndeterminateBar(period), 12, 1)).head
    assert(returned == atStart, s"a full period should return to the start, got '$returned'")

  /** A segment as wide as the track has nowhere to travel, so it must stay put rather than step one cell right on the
    * return half of the period and leave the first cell dark.
    */
  test("a bouncing segment as wide as the track stays fully lit on the return half"):
    val line = trimmedLines(rendered(IndeterminateBar(1200.millis, segmentWidth = Some(10)), 10, 1)).head
    assert(line == "━" * 10)

  test("a two-column default bounce stays fully lit across the period"):
    val lines = Seq(0.millis, 1200.millis).map(t => trimmedLines(rendered(IndeterminateBar(t), 2, 1)).head)
    assert(lines == Seq("━━", "━━"))
