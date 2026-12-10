package io.worxbend.tui.dsl

import io.worxbend.tui.core.Rect

import org.scalatest.funsuite.AnyFunSuite

/** `SpatialNavigation.nearest`: which painted control a directional move lands on. */
final class SpatialNavigationSpec extends AnyFunSuite:

  private val origin = Rect(0, 0, 2, 1)

  test("no candidates means nowhere to go"):
    assert(SpatialNavigation.nearest(origin, Seq.empty, SpatialDirection.Right) == None)

  test("two candidates with the same score go to the earlier one in tab order"):
    val candidates = Seq(3 -> Rect(4, 1, 2, 1), 1 -> Rect(4, -1, 2, 1))
    assert(SpatialNavigation.nearest(origin, candidates, SpatialDirection.Right) == Some(1))

  test("the control straight across beats a diagonal one that is closer along the axis"):
    // doubled centres: straight is primary 8 / sideways 0; diagonal is primary 4 / sideways 4, scored 4 + 2 * 4
    val candidates = Seq(0 -> Rect(4, 0, 2, 1), 1 -> Rect(2, 2, 2, 1))
    assert(SpatialNavigation.nearest(origin, candidates, SpatialDirection.Right) == Some(0))

  test("a candidate whose centre equals the current one's lies in no direction"):
    val sameCentre = Seq(0 -> Rect(0, 0, 2, 1))
    SpatialDirection.values.foreach { direction =>
      assert(SpatialNavigation.nearest(origin, sameCentre, direction) == None, direction)
    }

  test("a candidate behind the move is never chosen"):
    val behind = Seq(0 -> Rect(-4, 0, 2, 1))
    assert(SpatialNavigation.nearest(origin, behind, SpatialDirection.Right) == None)

  test("Left mirrors Right"):
    assert(SpatialNavigation.nearest(origin, Seq(0 -> Rect(-4, 0, 2, 1)), SpatialDirection.Left) == Some(0))

  test("Down picks the control below"):
    val candidates = Seq(0 -> Rect(0, -2, 2, 1), 1 -> Rect(0, 2, 2, 1))
    assert(SpatialNavigation.nearest(origin, candidates, SpatialDirection.Down) == Some(1))

  test("Up picks the control above"):
    val candidates = Seq(0 -> Rect(0, -2, 2, 1), 1 -> Rect(0, 2, 2, 1))
    assert(SpatialNavigation.nearest(origin, candidates, SpatialDirection.Up) == Some(0))

  test("rects near Int.MaxValue score without overflowing"):
    val far        = Rect(Int.MaxValue - 10, 0, 10, 1)
    val candidates = Seq(0 -> Rect(Int.MaxValue - 4, 0, 4, 1), 1 -> Rect(Int.MinValue, 0, 4, 1))
    assert(SpatialNavigation.nearest(far, candidates, SpatialDirection.Right) == Some(0))
