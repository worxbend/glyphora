package io.worxbend.tui.core

import scala.concurrent.duration.FiniteDuration

import Spring.State

/** A damped-spring integrator (à la Charm's Harmonica) for physical, non-linear motion — scrolling, progress fills,
  * layout transitions.
  *
  * Unlike an [[Easing]], a spring has no fixed duration: call [[step]] each tick with the current
  * [[io.worxbend.tui.core.Spring.State State]] and it eases toward `target`, overshooting or settling per `frequency`
  * (stiffness) and `damping` (`< 1` bouncy, `1` critically damped, `> 1` sluggish). Integrated semi-implicitly.
  *
  * `deltaTime` must be positive: a spring with a non-positive step can never advance, so the documented
  * `while !settled(state, target) do state = step(state, target)` loop would hang. `frequency` and `damping` must be
  * positive and finite for the same reason: a zero frequency never pulls toward `target`, zero damping oscillates
  * forever, and a negative or non-finite value diverges, so none of them ever settles. A defect in the caller, hence a
  * construction-time throw. (`> 0` also rejects `NaN`.)
  *
  * The semi-implicit Euler step is itself only stable while `h * (h + 4 * damping) < 4`, where `h = frequency *
  * deltaTime`; past that each step overshoots further than the last and the loop never ends. A tick too long for the
  * stiffness (`Spring(deltaTime = 0.25)`), a very stiff spring (`frequency = 200` at 60 Hz) and a heavily overdamped
  * one (`damping = 50` at 60 Hz) all cross it, so it is checked at construction too: shorten `deltaTime` to fix it.
  */
final case class Spring(frequency: Double = 6.0, damping: Double = 0.7, deltaTime: Double = 1.0 / 60):

  require(deltaTime > 0, s"a spring needs a positive time step, got $deltaTime")
  require(frequency > 0 && !frequency.isInfinite, s"a spring needs a positive finite frequency, got $frequency")
  require(damping > 0 && !damping.isInfinite, s"a spring needs positive finite damping, got $damping")

  // `frequency * deltaTime`, the dimensionless step the integrator's stability depends on; an infinite one fails `< 4`
  private val stepSize: Double = frequency * deltaTime
  require(
    stepSize * (stepSize + 4 * damping) < 4,
    s"a spring with frequency $frequency, damping $damping and deltaTime $deltaTime is numerically unstable and " +
      "never settles; shorten deltaTime",
  )

  /** The next [[io.worxbend.tui.core.Spring.State State]] as the value eases one `deltaTime` step toward `target` — the
    * integration loop is `while !settled(state, target) do state = step(state, target)`, with the position and velocity
    * travelling together rather than as two bare doubles a caller has to keep in step by hand.
    */
  def step(current: State, target: Double): State =
    val accel       = -frequency * frequency * (current.position - target) - 2 * damping * frequency * current.velocity
    val newVelocity = current.velocity + accel * deltaTime
    State(current.position + newVelocity * deltaTime, newVelocity)

  /** Whether the value has effectively settled on `target` (within `epsilon` of it and nearly at rest). */
  def settled(position: Double, velocity: Double, target: Double, epsilon: Double = 1e-3): Boolean =
    math.abs(position - target) < epsilon && math.abs(velocity) < epsilon

  /** Whether `state` has effectively settled on `target`, within the default `1e-3` — the form the integration loop
    * `while !settled(state, target) do state = step(state, target)` reads with the value [[step]] returns.
    */
  def settled(state: State, target: Double): Boolean =
    settled(state.position, state.velocity, target)

  /** Whether `state` has effectively settled on `target`: within `epsilon` of it and moving slower than `epsilon`. */
  def settled(state: State, target: Double, epsilon: Double): Boolean =
    settled(state.position, state.velocity, target, epsilon)

object Spring:

  /** A [[Spring]] whose fixed tick interval is given as a `FiniteDuration` rather than raw seconds.
    *
    * Delegates to the primary constructor, so non-positive durations, non-positive or non-finite parameters, and
    * numerically unstable combinations throw `IllegalArgumentException`.
    */
  def withStep(deltaTime: FiniteDuration, frequency: Double = 6.0, damping: Double = 0.7): Spring =
    Spring(frequency, damping, deltaTime.toNanos / 1e9)

  /** Position and velocity at one tick of a [[Spring]] — the value [[Spring.step]] takes and returns, named so the
    * integration loop reads as what it is instead of as a `(Double, Double)` whose field order the caller has to
    * remember.
    */
  final case class State(position: Double, velocity: Double)
