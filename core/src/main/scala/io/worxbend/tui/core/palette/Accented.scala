package io.worxbend.tui.core.palette

import io.worxbend.tui.core.Color

/** A [[Tonal]] ramp plus the four saturated accent shades Material gives most of its hues.
  *
  * The accents are not further steps of the same ramp: they are deliberately more vivid than any of `c50`…`c900`, and
  * Material uses them for the one thing on a screen that has to be noticed — a selection, an alert, a call to action.
  * As a general surface or body colour they are exhausting, which is why they are named apart here rather than folded
  * into [[all]].
  */
final case class Accented(tonal: Tonal, a100: Color, a200: Color, a400: Color, a700: Color):

  /** The ten ordinary shades, lightest first — the ramp's own [[Tonal.all]]. */
  def all: Seq[Color] = tonal.all

  /** The four accent shades, in Material's order: `a100`, `a200`, `a400`, `a700`. */
  def accents: Seq[Color] = Seq(a100, a200, a400, a700)

  export tonal.{c50, c100, c200, c300, c400, c500, c600, c700, c800, c900, shade}
