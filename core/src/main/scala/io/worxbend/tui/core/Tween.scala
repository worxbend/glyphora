package io.worxbend.tui.core

import scala.concurrent.duration.FiniteDuration

/** A value animated from `from` to `to` over `duration` with an easing curve — for animating gauge ratios, offsets, and
  * the like from `onTick` state. A non-positive `duration` is already at `to`: [[Progress.normalized]] reads a zero
  * total as finished, and a computed zero is not a defect to throw on.
  */
final case class Tween(
    from: Double,
    to: Double,
    duration: FiniteDuration,
    easing: Easing = Easing.QuadOut,
):

  def at(elapsed: FiniteDuration): Double =
    // a negative total is not the zero [[Progress.normalized]] special-cases, and dividing by it would not land on `to`
    val progress = if duration.toNanos <= 0L then 1.0 else Progress.normalized(elapsed, duration)
    from + (to - from) * easing(progress)

  def isDone(elapsed: FiniteDuration): Boolean =
    elapsed >= duration
