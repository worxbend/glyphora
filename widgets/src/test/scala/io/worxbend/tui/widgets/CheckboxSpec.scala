package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class CheckboxSpec extends AnyFunSuite:

  test("a checkbox renders its box state and label"):
    assert(trimmedLines(rendered(Checkbox("ship it", checked = false), 12, 1)) == Seq("[ ] ship it"))
    assert(trimmedLines(rendered(Checkbox("ship it", checked = true), 12, 1)) == Seq("[x] ship it"))

  test("a checkbox measures one row"):
    assert(Checkbox("ship it", checked = false).heightAt(40).contains(1))

  test("a checkbox measures the display width of its current symbol and label"):
    assert(Checkbox("漢字", checked = true, checkedSymbol = "[✓] ").widthAt(1).contains(8))
    assert(Checkbox("ship it", checked = false).widthAt(1).contains(11))

  test("checkboxes in a flow pack side by side instead of a line each"):
    val flow = Flow(Seq(Checkbox("a", checked = true), Checkbox("b", checked = false)), spacing = 1)
    assert(trimmedLines(rendered(flow, 12, 2)) == Seq("[x] a [ ] b", ""))
