package io.worxbend.tui.widgets

import org.scalatest.funsuite.AnyFunSuite

final class KillRingSpec extends AnyFunSuite:

  private def ringOf(capacity: Int, texts: String*): KillRing =
    val ring = KillRing(capacity)
    texts.foreach(ring.push)
    ring

  test("pushing past capacity drops the oldest entry"):
    val ring = ringOf(2, "a", "b", "c")
    assert(ring.size == 2)
    assert(ring.newest.contains("c"))
    assert(ring.entry(1).contains("b"))

  test("entry wraps forward past the oldest back to the newest"):
    assert(ringOf(2, "b", "c").entry(2).contains("c"))

  test("a negative entry step wraps backward to the oldest"):
    assert(ringOf(2, "b", "c").entry(-1).contains("b"))

  test("an empty ring has no newest entry and no entry at any step"):
    val ring = KillRing()
    assert(ring.newest.isEmpty)
    assert(ring.entry(0).isEmpty)

  test("pushing empty text adds no entry"):
    val ring = ringOf(4, "a")
    ring.push("")
    assert(ring.size == 1)

  test("a capacity below one is rejected with the offending value"):
    val error = intercept[IllegalArgumentException](KillRing(0))
    assert(error.getMessage.contains("got capacity 0"))
