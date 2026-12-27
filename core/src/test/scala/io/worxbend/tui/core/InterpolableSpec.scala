package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

final class InterpolableSpec extends AnyFunSuite:

  test("Double interpolates endpoints, midpoints, and overshoot without losing exact target"):
    val interp = summon[Interpolable[Double]]
    assert(interp.interpolate(0.0, 100.0, 0.0) == 0.0)
    assert(interp.interpolate(0.0, 100.0, 0.5) == 50.0)
    assert(interp.interpolate(0.0, 100.0, 1.0) == 100.0)
    assert(interp.interpolate(0.0, 10.0, 1.25) == 12.5)
    assert(interp.interpolate(0.0, 10.0, -0.25) == -2.5)
    // 0.7 + (0.1 - 0.7) * 1.0 rounds off 0.1 in IEEE-754
    assert(interp.interpolate(0.7, 0.1, 1.0) == 0.1)
    assert(interp.interpolate(Double.NaN, 1.0, 1.0) == 1.0)
    assert(interp.interpolate(2.5, 9.0, Double.NaN) == 2.5)
    assert(interp.interpolate(-1e308, 1e308, 0.5) == 0.0)

  test("Int rounds half up and saturates at Int bounds on overshoot or infinity"):
    val interp = summon[Interpolable[Int]]
    assert(interp.interpolate(0, 10, 0.0) == 0)
    assert(interp.interpolate(0, 10, 0.25) == 3) // 2.5 rounds half up
    assert(interp.interpolate(0, 10, 0.5) == 5)
    assert(interp.interpolate(0, 10, 1.0) == 10)
    assert(interp.interpolate(0, 10, Double.NaN) == 0)
    assert(interp.interpolate(0, Int.MaxValue, 1.2) == Int.MaxValue)
    assert(interp.interpolate(0, Int.MinValue, 1.2) == Int.MinValue)
    assert(interp.interpolate(Int.MinValue, Int.MaxValue, 0.5) == 0)
    assert(interp.interpolate(0, 1, Double.PositiveInfinity) == Int.MaxValue)
    assert(interp.interpolate(0, 1, Double.NegativeInfinity) == Int.MinValue)

  test("Color mixes via Color.mix inside (0, 1) and preserves exact endpoints outside"):
    val interp = summon[Interpolable[Color]]
    val from   = Color.Red
    val to     = Color.Blue
    assert(interp.interpolate(from, to, 0.0) == from)
    assert(interp.interpolate(from, to, -0.5) == from)
    assert(interp.interpolate(from, to, Double.NaN) == from)
    assert(interp.interpolate(from, to, 1.0) == to)
    assert(interp.interpolate(from, to, 1.5) == to)
    assert(interp.interpolate(from, to, 0.5) == Color.mix(from, to, 0.5))
    assert(interp.interpolate(Color.Indexed(42), Color.Rgb(10, 20, 30), 0.0) == Color.Indexed(42))
    assert(interp.interpolate(Color.Indexed(42), Color.Rgb(10, 20, 30), 1.0) == Color.Rgb(10, 20, 30))

  test("Position rounds both axes and handles overshoot and NaN"):
    val interp = summon[Interpolable[Position]]
    val from   = Position(0, 2)
    val to     = Position(10, 6)
    assert(interp.interpolate(from, to, 0.0) == from)
    assert(interp.interpolate(from, to, 0.25) == Position(3, 3))
    assert(interp.interpolate(from, to, 1.0) == to)
    assert(interp.interpolate(from, to, 1.5) == Position(15, 8))
    assert(interp.interpolate(from, to, Double.NaN) == from)

  test("Rect rounds origin and extent while clamping width and height non-negative"):
    val interp = summon[Interpolable[Rect]]
    val from   = Rect(0, 0, 10, 8)
    val to     = Rect(10, 4, 0, 0)
    assert(interp.interpolate(from, to, 0.0) == from)
    assert(interp.interpolate(from, to, 0.5) == Rect(5, 2, 5, 4))
    assert(interp.interpolate(from, to, 1.0) == to)
    // Overshoot past 0 extent must clamp width and height at 0
    assert(interp.interpolate(from, to, 1.5) == Rect(15, 6, 0, 0))
    assert(interp.interpolate(from, to, -0.5) == Rect(-5, -2, 15, 12))
    assert(interp.interpolate(from, to, Double.NaN) == from)

  test("Interpolable supports custom SAM instances"):
    final case class Pair(a: Double, b: Int)
    given Interpolable[Pair] = (from, to, t) =>
      Pair(
        summon[Interpolable[Double]].interpolate(from.a, to.a, t),
        summon[Interpolable[Int]].interpolate(from.b, to.b, t),
      )
    val interp               = summon[Interpolable[Pair]]
    assert(interp.interpolate(Pair(0.0, 0), Pair(10.0, 4), 0.5) == Pair(5.0, 2))
