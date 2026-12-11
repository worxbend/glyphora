package io.worxbend.tui.core.palette

import io.worxbend.tui.core.Color

/** One Tailwind hue ramp: eleven shades of the same colour, from the near-white `c50` to the near-black `c950`.
  *
  * The numbers are Tailwind's own step names, not indices — they run 50, 100, 200 … 900, 950 — and they mean the same
  * thing in every ramp, so `Tailwind.Blue.c500` and `Tailwind.Red.c500` sit at the same visual weight. That is what a
  * ramp is for: pick the step once for a role (a `c600` border, a `c100` surface) and every hue swapped into that role
  * keeps the design intact.
  *
  * A plain immutable value with no behaviour beyond the two lookups below, so it costs nothing to hold in a theme or
  * carry through a render pass.
  */
final case class Shades(
    c50: Color,
    c100: Color,
    c200: Color,
    c300: Color,
    c400: Color,
    c500: Color,
    c600: Color,
    c700: Color,
    c800: Color,
    c900: Color,
    c950: Color,
):

  /** All eleven shades in ramp order, lightest first. Use this when the step is computed rather than written down —
    * mapping a series index onto a ramp, say, or building a heat scale.
    */
  def all: Seq[Color] = Seq(c50, c100, c200, c300, c400, c500, c600, c700, c800, c900, c950)

  /** The shade named by a Tailwind `step` (50, 100, 200 … 900, 950), or `None` when `step` is not one of the eleven.
    *
    * `None` rather than a nearest match on purpose: a step that is not in the ramp is a mistake in the caller's code,
    * and quietly painting the nearest colour would hide it until someone noticed the wrong shade on screen.
    */
  def shade(step: Int): Option[Color] =
    step match
      case 50  => Some(c50)
      case 100 => Some(c100)
      case 200 => Some(c200)
      case 300 => Some(c300)
      case 400 => Some(c400)
      case 500 => Some(c500)
      case 600 => Some(c600)
      case 700 => Some(c700)
      case 800 => Some(c800)
      case 900 => Some(c900)
      case 950 => Some(c950)
      case _   => None

object Shades:

  /** The eleven Tailwind step names, in ramp order — the steps [[Shades.shade]] answers. */
  val Steps: Seq[Int] = Seq(50, 100, 200, 300, 400, 500, 600, 700, 800, 900, 950)
