package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class SelectSpec extends AnyFunSuite:

  test("a select shows the current option between cycle arrows"):
    assert(trimmedLines(rendered(Select(Seq("red", "green"), selected = 1), 12, 1)) == Seq("◀ green ▶"))

  test("a select clamps an out-of-range index"):
    assert(trimmedLines(rendered(Select(Seq("red", "green"), selected = 9), 12, 1)) == Seq("◀ green ▶"))
    assert(trimmedLines(rendered(Select(Seq("red", "green"), selected = -3), 12, 1)) == Seq("◀ red ▶"))

  test("a select evaluates a lazy sequence only up to the selected index"):
    val options = LazyList.from(0).map(i => s"opt-$i")
    assert(trimmedLines(rendered(Select(options, selected = 2), 12, 1)) == Seq("◀ opt-2 ▶"))
    assert(trimmedLines(rendered(Select(options, selected = -1), 12, 1)) == Seq("◀ opt-0 ▶"))

  test("a select renders empty options as blank"):
    assert(trimmedLines(rendered(Select(Seq.empty, selected = 0), 12, 1)) == Seq(""))
