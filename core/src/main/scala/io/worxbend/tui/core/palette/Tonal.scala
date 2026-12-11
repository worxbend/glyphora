package io.worxbend.tui.core.palette

import io.worxbend.tui.core.Color

/** One Material tonal ramp: ten shades of a hue, from the near-white `c50` to the deep `c900`.
  *
  * The numbers are Material's own step names, not indices — 50, 100, 200 … 900 — and a step means the same visual
  * weight in every ramp, so `Material.Red.c500` and `Material.Blue.c500` sit at the same level. Pick a step once for a
  * role (a `c700` bar, a `c100` surface) and any hue swapped into that role keeps the design intact.
  *
  * Material's ramps stop at `c900`; Tailwind's [[Shades]] have a further `c950`, which is why these are two types
  * rather than one shared one. A plain immutable value with no behaviour beyond the two lookups below.
  */
final case class Tonal(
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
):

  /** All ten shades in ramp order, lightest first — for a step that is computed rather than written down, such as
    * mapping a series index onto a ramp.
    */
  def all: Seq[Color] = Seq(c50, c100, c200, c300, c400, c500, c600, c700, c800, c900)

  /** The shade named by a Material `step` (50, 100, 200 … 900), or `None` when `step` is not one of the ten.
    *
    * `None` rather than the nearest match on purpose: a step that is not in the ramp is a mistake in the caller's code,
    * and quietly painting a neighbouring colour would hide it until someone noticed the wrong shade on screen.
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
      case _   => None

object Tonal:

  /** The ten Material step names, in ramp order — the steps [[Tonal.shade]] answers. */
  val Steps: Seq[Int] = Seq(50, 100, 200, 300, 400, 500, 600, 700, 800, 900)
