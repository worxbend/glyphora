package io.worxbend.tui.terminal

import org.scalatest.funsuite.AnyFunSuite

final class AnsiSequencesSpec extends AnyFunSuite:

  private val Esc = ""

  test("moveTo converts zero-based coordinates to one-based ANSI"):
    assert(AnsiSequences.moveTo(0, 0) == s"$Esc[1;1H")
    assert(AnsiSequences.moveTo(9, 4) == s"$Esc[5;10H")

  test("moveTo clamps a negative coordinate to the first row or column instead of writing a minus sign"):
    // `-` is a CSI intermediate byte, so `ESC[1;-4H` is malformed and the caret never moves
    assert(AnsiSequences.moveTo(-5, -1) == s"$Esc[1;1H")

  test("moveTo avoids 32-bit Int overflow at Int.MaxValue"):
    assert(AnsiSequences.moveTo(Int.MaxValue, 0) == s"$Esc[1;2147483648H")
    assert(AnsiSequences.moveTo(0, Int.MaxValue) == s"$Esc[2147483648;1H")

  test("setScrollRegion clamps negative coordinates and avoids Int.MaxValue overflow"):
    assert(AnsiSequences.setScrollRegion(-3, -1) == s"$Esc[1;1r")
    assert(AnsiSequences.setScrollRegion(0, Int.MaxValue) == s"$Esc[1;2147483648r")
    assert(AnsiSequences.setScrollRegion(Int.MaxValue, Int.MaxValue) == s"$Esc[2147483648;2147483648r")
