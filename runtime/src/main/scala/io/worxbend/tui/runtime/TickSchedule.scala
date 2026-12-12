package io.worxbend.tui.runtime

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

/** When the next tick is due, and how long the loop may block on input before then.
  *
  * The loop used to carry this as a `lastTick` local threaded through a `pollTimeout` helper: two places that had to
  * agree about the same instant. Here they are one object, so "a tick is owed" and "how long may I wait" are answered
  * from the same field.
  *
  * `rate` is the app's configured tick rate, `None` when it asked for no ticks at all. Confined to the render thread,
  * like the loop that owns it.
  */
private[runtime] final class TickSchedule(rate: Option[FiniteDuration], nanoTime: () => Long):

  /** How long to block on input when the app asked for no tick rate at all. */
  private val DefaultPollTimeout: FiniteDuration = 100.millis

  /** The floor for any poll: short enough to be indistinguishable from "check now", never zero. */
  private val MinPollNanos: Long = 1_000_000L

  private val MinPollTimeout: FiniteDuration = Duration.fromNanos(MinPollNanos)
  private val rateNanos: Long                = rate match
    case Some(configured) => configured.toNanos
    case None             => 0L

  private var lastTick: Long = nanoTime()

  /** Answers whether a tick is owed now, consuming it when one is: the schedule is re-stamped, so one iteration of the
    * loop must ask exactly once — asking twice would swallow the second tick.
    */
  def takeDue(): Boolean =
    rate match
      case None    => false
      case Some(_) =>
        val now = nanoTime()
        if now - lastTick >= rateNanos then
          lastTick = now
          true
        else false

  /** Block on input at most until the next tick is due (or a coarse default poll when there is no tick rate), so ticks
    * stay on schedule while input stays responsive.
    *
    * Never returns zero: [[Backend.readEvent]] treats a non-positive timeout as "block until an event arrives", so an
    * overrunning frame would otherwise wedge the loop until the user happened to press a key.
    */
  def pollTimeout: FiniteDuration =
    rate match
      case None             => DefaultPollTimeout
      case Some(configured) =>
        val remainingNanos = rateNanos - (nanoTime() - lastTick)
        val clampedNanos   = math.max(MinPollNanos, math.min(remainingNanos, rateNanos))
        if clampedNanos == MinPollNanos then MinPollTimeout
        else if clampedNanos == rateNanos then configured
        else Duration.fromNanos(clampedNanos)
