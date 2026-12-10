package io.worxbend.tui.runtime

import org.scalatest.funsuite.AnyFunSuite

/** `Cleanup` keeps the first failure primary, except that a fatal error is never hidden behind a non-fatal one. */
final class CleanupSpec extends AnyFunSuite:

  test("the first non-fatal failure stays primary and later ones are suppressed on it"):
    val first  = IllegalStateException("first")
    val second = IllegalArgumentException("second")
    val thrown = intercept[IllegalStateException](Cleanup.all(() => throw first, () => throw second))
    assert(thrown eq first)
    assert(thrown.getSuppressed.toSeq == Seq(second))

  test("i2-34 a fatal failure after a non-fatal one escapes, carrying the non-fatal one as suppressed"):
    val first  = IllegalStateException("first")
    val fatal  = StackOverflowError("fatal")
    val thrown = intercept[StackOverflowError](Cleanup.all(() => throw first, () => throw fatal))
    assert(thrown eq fatal)
    assert(thrown.getSuppressed.toSeq == Seq(first))

  test("i2-34 a later fatal failure does not replace an earlier fatal primary"):
    val first  = StackOverflowError("first")
    val second = StackOverflowError("second")
    val thrown = intercept[StackOverflowError](Cleanup.all(() => throw first, () => throw second))
    assert(thrown eq first)
    assert(thrown.getSuppressed.toSeq == Seq(second))
