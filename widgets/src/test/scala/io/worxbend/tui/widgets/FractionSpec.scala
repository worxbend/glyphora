package io.worxbend.tui.widgets

import org.scalatest.funsuite.AnyFunSuite

final class FractionSpec extends AnyFunSuite:

  test("clamped reads NaN as no progress"):
    assert(Fraction.clamped(Double.NaN) == 0.0)

  test("clamped raises a negative value to zero"):
    assert(Fraction.clamped(-0.5) == 0.0)

  test("clamped raises negative infinity to zero"):
    assert(Fraction.clamped(Double.NegativeInfinity) == 0.0)

  test("clamped lowers a value above one to one"):
    assert(Fraction.clamped(1.5) == 1.0)

  test("clamped lowers positive infinity to one"):
    assert(Fraction.clamped(Double.PositiveInfinity) == 1.0)

  test("clamped keeps an in-range value"):
    assert(Fraction.clamped(0.25) == 0.25)

  test("ratio over a zero total reads as no progress"):
    assert(Fraction.ratio(3, 0) == 0.0)

  test("ratio over a negative total reads as no progress"):
    assert(Fraction.ratio(3, -4) == 0.0)

  test("ratio leaves an overshoot unclamped"):
    assert(Fraction.ratio(15, 10) == 1.5)

  test("ratio leaves a negative current unclamped"):
    assert(Fraction.ratio(-2, 10) == -0.2)
