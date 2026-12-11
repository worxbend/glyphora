package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

final class SkeletonSpec extends AnyFunSuite:

  test("the band sits where elapsed places it on every row"):
    // band = max(2, 10 / 5) = 2, cycle = 12, step = 300 * 12 / 1200 = 3, so the band starts at column 1
    assert(trimmedLines(rendered(Skeleton(300.millis), 10, 2)) == Seq("░▒▒░░░░░░░", "░▒▒░░░░░░░"))

  test("at time zero the band starts off the left edge"):
    assert(trimmedLines(rendered(Skeleton(0.millis), 10, 1)) == Seq("░░░░░░░░░░"))

  test("a zero band width is clamped to one cell"):
    // band = 1, cycle = 11, step = 300 * 11 / 1200 = 2, so the band starts at column 1
    assert(trimmedLines(rendered(Skeleton(300.millis, bandWidth = Some(0)), 10, 1)) == Seq("░▒░░░░░░░░"))

  test("band cells carry the band style and base cells the base style"):
    val skeleton = Skeleton(300.millis)
    val buffer   = rendered(skeleton, 10, 1)
    assert(buffer.get(1, 0).style == skeleton.bandStyle)
    assert(buffer.get(0, 0).style == skeleton.style)

  test("the frame at one full period equals the frame at time zero"):
    assert(trimmedLines(rendered(Skeleton(1200.millis), 10, 1)) == trimmedLines(rendered(Skeleton(0.millis), 10, 1)))
