package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Modifiers, Rect, Style}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, renderedInto, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class RadioGroupSpec extends AnyFunSuite:

  private val group = RadioGroup(Seq("one", "two", "three"), selected = 1)

  private def isBold(buffer: Buffer, y: Int): Boolean =
    buffer.get(0, y).style.modifiers.hasAll(Modifiers.Bold)

  test("a radio group renders nothing into a zero-width area"):
    val buffer = Buffer(Rect(0, 0, 12, 2))
    RadioGroup(Seq("one", "two"), selected = 0).render(Rect(0, 0, 0, 2), buffer)
    assert(trimmedLines(buffer) == Seq("", ""))

  test("only the selected option carries the filled marker"):
    assert(trimmedLines(rendered(group, 12, 3)) == Seq("( ) one", "(•) two", "( ) three"))

  test("only the selected row is highlighted"):
    val buffer = rendered(group, 12, 3)
    assert(Seq(isBold(buffer, 0), isBold(buffer, 1), isBold(buffer, 2)) == Seq(false, true, false))

  test("options past the area's height are clipped"):
    val buffer = renderedInto(group, Rect(0, 0, 12, 2), 12, 3)
    assert(trimmedLines(buffer) == Seq("( ) one", "(•) two", ""))

  test("a wide label truncates without a half glyph"):
    assert(trimmedLines(rendered(RadioGroup(Seq("漢字漢字"), selected = 0), 7, 1)) == Seq("(•) 漢"))

  test("an out-of-range selection marks no option"):
    Seq(9, -1).foreach { selected =>
      val buffer = rendered(RadioGroup(Seq("one", "two"), selected), 12, 2)
      assert(trimmedLines(buffer) == Seq("( ) one", "( ) two"))
      assert(!isBold(buffer, 0) && !isBold(buffer, 1))
    }

  test("the selected row layers the highlight over the group's style instead of replacing it"):
    val buffer = rendered(RadioGroup(Seq("one", "two"), selected = 1, style = Style.Default.withBg(Color.Blue)), 12, 2)
    assert(buffer.get(0, 1).style.bg.contains(Color.Blue))
    assert(isBold(buffer, 1))
