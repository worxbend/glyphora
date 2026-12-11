package io.worxbend.tui.core

/** Which colours an SGR sequence may carry, and how a [[Style]]'s colours are reduced to them — the colour policy every
  * ANSI encoder in glyphora writes through.
  *
  * `emitsColor` false drops every foreground, background and underline colour code while keeping text attributes (the
  * `NO_COLOR` rung). `legible` adjusts a whole style before encoding (a two-tone terminal flips a foreground that would
  * vanish into its background), and `downsample` reduces one colour to what the device can show.
  * [[AnsiColors.TrueColor]] is the identity policy: every colour in its own spelling. `tui-terminal`'s
  * `ColorDepth.ansiColors` answers the policy for each rung of its ladder; that is where a caller who has a colour
  * depth gets one.
  *
  * Immutable and pure; safe to share between threads.
  */
final class AnsiColors(
    val emitsColor: Boolean,
    legibleStyle: Style => Style,
    downsampleColor: Color => Color,
):

  /** `style` adjusted so its colours stay distinguishable under this policy. */
  def legible(style: Style): Style = legibleStyle(style)

  /** `color` reduced to what this policy can write. */
  def downsample(color: Color): Color = downsampleColor(color)

object AnsiColors:

  /** Every colour written in its own natural spelling: named, indexed and RGB colours pass through untouched. */
  val TrueColor: AnsiColors = AnsiColors(emitsColor = true, identity, identity)
