package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Color, Rect, Style}

import org.scalatest.funsuite.AnyFunSuite

final class LinearDotsSpec extends AnyFunSuite:

  private val Head = Style.Default.withFg(Color.Yellow)
  private val Rail = Style.Default.withFg(Color.Blue)

  private def drawn(intensities: Double*): Cell =
    val buffer = Buffer(Rect(0, 0, 1, 1))
    LinearDots(Rect(0, 0, 1, 1), LinearAxis.Horizontal, CanvasResolution.Braille, "•")
      .render(intensities.toArray, buffer, i => if i >= 1.0 then Head else Rail)
    buffer.get(0, 0)

  test("a full left slot draws the left half-cell head"):
    assert(drawn(1.0, 0.0).symbol == "⡇")

  test("a full right slot draws the right half-cell head"):
    assert(drawn(0.0, 1.0).symbol == "⢸")

  test("two full slots fill the whole cell"):
    assert(drawn(1.0, 1.0).symbol == "⣿")

  test("two quarter slots light only the floor row"):
    assert(drawn(0.25, 0.25).symbol == "⣀")

  test("two dark slots leave the cell untouched"):
    assert(drawn(0.0, 0.0) == Cell.Empty)

  test("a NaN slot reads as unlit and leaves the cell untouched"):
    assert(drawn(Double.NaN, 0.0) == Cell.Empty)

  test("a cell takes the style of its brightest slot"):
    assert(drawn(1.0, 0.25).style == Head)

  test("oversized rects do not overflow slots or throw ArrayIndexOutOfBoundsException"):
    val verticalBuffer = Buffer(Rect(0, 0, 1, 2))
    val verticalDots   =
      LinearDots(Rect(0, 0, 1, 1_073_741_825), LinearAxis.Vertical, CanvasResolution.Braille, "•")
    assert(verticalDots.slots == 0)
    verticalDots.render(Array(1.0, 1.0, 1.0, 1.0), verticalBuffer, _ => Head)
    assert(verticalBuffer.get(0, 0) == Cell.Empty)

    val horizontalBuffer = Buffer(Rect(0, 0, 2, 1))
    val horizontalDots   =
      LinearDots(Rect(0, 0, Int.MaxValue, 1), LinearAxis.Horizontal, CanvasResolution.Braille, "•")
    assert(horizontalDots.slots == 0)
    horizontalDots.render(Array(1.0, 1.0), horizontalBuffer, _ => Head)
    assert(horizontalBuffer.get(0, 0) == Cell.Empty)
