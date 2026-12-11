package io.worxbend.tui.core

import scala.concurrent.duration.FiniteDuration

/** A value animated from `from` to `to` over `duration` with an easing curve — for animating gauge ratios, offsets, and
  * the like from `onTick` state. A non-positive `duration` is already at `to`: [[Progress.normalized]] reads a zero or
  * negative total as finished, and a computed zero is not a defect to throw on.
  */
final case class Tween(
    from: Double,
    to: Double,
    duration: FiniteDuration,
    easing: Easing = Easing.QuadOut,
):

  def at(elapsed: FiniteDuration): Double =
    val progress = Progress.normalized(elapsed, duration)
    from + (to - from) * easing(progress)

  /** Whether the tween has reached `to` at `elapsed`; always true for a non-positive `duration`, as [[at]] reads it. */
  def isDone(elapsed: FiniteDuration): Boolean =
    duration.toNanos <= 0L || elapsed >= duration
