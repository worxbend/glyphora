package io.worxbend.tui.widgets

import org.scalatest.funsuite.AnyFunSuite

final class BoundsSpec extends AnyFunSuite:

  test("contains includes finite endpoints and interior values"):
    val bounds = Bounds(0.0, 10.0)
    assert(bounds.contains(0.0))
    assert(bounds.contains(5.0))
    assert(bounds.contains(10.0))
    assert(!bounds.contains(-0.1))
    assert(!bounds.contains(10.1))

  test("contains rejects non-finite values even against infinite bounds"):
    val halfOpenPositive = Bounds(0.0, Double.PositiveInfinity)
    val halfOpenNegative = Bounds(Double.NegativeInfinity, 0.0)
    val unbounded        = Bounds(Double.NegativeInfinity, Double.PositiveInfinity)

    assert(halfOpenPositive.contains(0.0))
    assert(halfOpenPositive.contains(1e308))
    assert(!halfOpenPositive.contains(Double.PositiveInfinity))
    assert(!halfOpenPositive.contains(Double.NegativeInfinity))
    assert(!halfOpenPositive.contains(Double.NaN))

    assert(!halfOpenNegative.contains(Double.NegativeInfinity))
    assert(!halfOpenNegative.contains(Double.PositiveInfinity))
    assert(!halfOpenNegative.contains(Double.NaN))

    assert(unbounded.contains(0.0))
    assert(!unbounded.contains(Double.PositiveInfinity))
    assert(!unbounded.contains(Double.NegativeInfinity))
    assert(!unbounded.contains(Double.NaN))
