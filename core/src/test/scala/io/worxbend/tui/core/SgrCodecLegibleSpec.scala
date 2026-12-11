package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

/** Pins that both paths of [[SgrCodec]] encode the policy's legible style, attributes included, not the raw one. */
final class SgrCodecLegibleSpec extends AnyFunSuite:

  private val Esc = "\u001b"

  /** A policy whose `legible` adds bold and a double underline, so a raw-style read is visible in the output. */
  private val Emphasising: AnsiColors = AnsiColors(emitsColor = true, _.bold.doubleUnderline, identity)

  test("absolute writes the modifiers of the legible style"):
    assert(SgrCodec.absolute(Style.Default, Emphasising) == s"$Esc[0;1;4:2m")

  test("absolute and delta paint the same attributes for a style the policy adjusts"):
    val to = Style.Default.withFg(Color.Red)
    assert(SgrCodec.delta(Style.Default, to, Emphasising) == s"$Esc[31m")
    assert(SgrCodec.absolute(to, Emphasising) == s"$Esc[0;31;1;4:2m")
