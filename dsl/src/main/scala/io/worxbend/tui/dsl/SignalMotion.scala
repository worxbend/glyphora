package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Easing, Interpolable, Spring, Tween}
import io.worxbend.tui.runtime.{Cancelable, RenderThread, Signal}

import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable
import scala.concurrent.duration.{Duration, DurationLong, FiniteDuration}

/** Moves an [[Interpolable]] signal from its current value to `target` over `duration`, easing with `easing`, on the
  * ticks the run already has — sugar over [[Tween]] for the value a view consumes, with no `onTick` and no elapsed
  * counter.
  *
  * {{{
  * private val ratio = Signal(0.0)
  * button("fill")(ratio.animateTo(1.0, 600.millis, Easing.CubicOut))
  * gauge(ratio.get)
  * }}}
  *
  * Each tick samples the tween at the time elapsed since the start and `set`s the signal through `interp.interpolate`,
  * so the view repaints through the ordinary reactive path; the last sample writes `target` itself. Starting another
  * `animateTo` or `springTo` on the same signal replaces the motion in flight from wherever the value has got to. The
  * returned handle stops the motion where it is.
  *
  * Defined for any type with an [[Interpolable]] instance — built-in instances cover `Double`, `Int`, `Color`,
  * `Position`, and `Rect`.
  *
  * Time is the run's own clock — the `nanoTime` handed to `TuiApp.runWith`, so a `ManualClock` steps it in tests — and
  * ticks come from a configured `tickRate` when the app has one, and from the ambient ticker (the one that spins a
  * `spinner`) otherwise, armed for as long as a motion is in flight. A non-positive duration, or a target equal to the
  * current value, sets the target at once and returns a handle with nothing to cancel.
  *
  * Render-thread only, like `Signal.set` itself: start it from a handler, a timer body or `onStart`, and cancel it from
  * the same thread. Motions belong to the run that started them and are dropped when it ends.
  */
extension [A](signal: Signal[A])(using interp: Interpolable[A])
  def animateTo(target: A, duration: FiniteDuration, easing: Easing = Easing.QuadOut): Cancelable =
    SignalMotion.startTween(signal, signal.peek, target, duration, easing, interp)

  /** Moves an [[Interpolable]] signal from its current value to `target` using a damped [[Spring]] integrator driven
    * across normalized progress `0.0 -> 1.0`.
    *
    * {{{
    * private val pos = Signal(Position(0, 0))
    * button("move")(pos.springTo(Position(20, 4), frequency = 12.0, damping = 0.75))
    * }}}
    *
    * Unlike [[animateTo]], a spring has no fixed duration: each tick advances the spring by the run's clock delta
    * (sub-stepped automatically for numerical stability and clamped against huge pauses). Once the spring settles
    * (`Spring.settled`), it writes `target` itself and removes the motion so the ambient ticker stands down. Starting
    * another `springTo` or `animateTo` on the same signal replaces the motion in flight from its current value.
    *
    * `frequency` and `damping` must be positive and finite (matching [[Spring]]); invalid values throw
    * `IllegalArgumentException` without disturbing any motion already in flight. Render-thread only, like `Signal.set`.
    */
  def springTo(target: A, frequency: Double = 12.0, damping: Double = 0.75): Cancelable =
    SignalMotion.startSpring(signal, signal.peek, target, frequency, damping, interp)

/** Retained for source compatibility with callers that name the numeric adapter directly. [[animateTo]] and
  * [[springTo]] now resolve through [[io.worxbend.tui.core.Interpolable Interpolable]].
  */
@deprecated("Use io.worxbend.tui.core.Interpolable instead", "0.22.0")
sealed trait AnimatedValue[A]:
  def toDouble(value: A): Double
  def fromDouble(sample: Double): A

@deprecated("Use io.worxbend.tui.core.Interpolable instead", "0.22.0")
object AnimatedValue:
  given double: AnimatedValue[Double] with
    def toDouble(value: Double): Double    = value
    def fromDouble(sample: Double): Double = sample

  given int: AnimatedValue[Int] with
    def toDouble(value: Int): Double    = value.toDouble
    // an overshooting easing (BackOut, ElasticOut) can sample past Int range; saturate rather than let Long.toInt wrap
    def fromDouble(sample: Double): Int =
      math.max(Int.MinValue.toLong, math.min(Int.MaxValue.toLong, math.round(sample))).toInt

/** The motions in flight, per render loop, and the clock each loop samples them against.
  *
  * Per loop for the same reason `AnimationClock` is: a motion `set`s a signal, which is confined to the render thread
  * that owns it, and two runners in one JVM are two such threads. The map is concurrent only so that a loop can be
  * looked up from any thread; each loop's own entry — its motions, its clock — is touched by that loop's render thread
  * alone, which `start*` and its handle enforce with `RenderThread.checkRenderThread`. `TuiApp` attaches a run's clock
  * and wake-up in `onStart` and releases the entry on exit; a caller belonging to no attached run gets the system clock
  * and no wake-up, which is enough for a unit test that steps motions itself.
  */
private[dsl] object SignalMotion:

  private val MaxSpringDt: Double      = 0.25
  private val DefaultSubStep: Double   = 1.0 / 60.0
  private val MaxSubSteps: Int         = 256
  private val RemainderEpsilon: Double = 1e-9

  private enum MotionStep:
    case Running(apply: () => Unit)
    case Done(apply: () => Unit)
    case Hold

  private sealed trait Motion:
    var cancelled: Boolean = false
    def step(nowNanos: Long): MotionStep

  private final class TweenMotion(
      val startNanos: Long,
      val tween: Tween,
      val applySample: Double => Unit,
      val applyTarget: () => Unit,
  ) extends Motion:
    def step(nowNanos: Long): MotionStep =
      val elapsed = (nowNanos - startNanos).nanos
      // the finishing tick writes `target` itself: `from + (to - from) * 1` can round off it, and stays NaN from NaN
      if tween.isDone(elapsed) then MotionStep.Done(applyTarget)
      else MotionStep.Running(() => applySample(tween.at(elapsed)))

  private final class SpringMotion(
      private var lastNanos: Long,
      val spring: Spring,
      val applySample: Double => Unit,
      val applyTarget: () => Unit,
  ) extends Motion:
    private var state: Spring.State = Spring.State(0.0, 0.0)

    def step(nowNanos: Long): MotionStep =
      val rawDt = (nowNanos - lastNanos) / 1e9
      lastNanos = nowNanos
      if rawDt <= 0.0 then MotionStep.Hold
      else
        val dt         = math.min(rawDt, MaxSpringDt)
        val rawFull    = math.floor(dt / spring.deltaTime)
        val overflowed = !rawFull.isFinite
        val fullSteps  =
          if overflowed then MaxSubSteps
          else if rawFull > 0.0 then math.min(MaxSubSteps.toDouble, rawFull).toInt
          else 0
        var i          = 0
        while i < fullSteps && !spring.settled(state, 1.0) && state.position.isFinite && state.velocity.isFinite do
          state = spring.step(state, 1.0)
          i += 1
        val remainder  = dt - fullSteps * spring.deltaTime
        if !overflowed && state.position.isFinite && state.velocity.isFinite && !spring.settled(state, 1.0) &&
          fullSteps < MaxSubSteps && remainder > RemainderEpsilon
        then state = Spring(spring.frequency, spring.damping, remainder).step(state, 1.0)
        if !state.position.isFinite || !state.velocity.isFinite || spring.settled(state, 1.0) then
          MotionStep.Done(applyTarget)
        else MotionStep.Running(() => applySample(state.position))

  private object NoMotion extends Motion:
    def step(nowNanos: Long): MotionStep = MotionStep.Hold

  private val NoSignal: Signal[?] = Signal(())

  private final class Loop(val clock: () => Long, val wake: () => Unit):
    private val motions: mutable.LinkedHashMap[Signal[?], Motion] = mutable.LinkedHashMap.empty
    // Cached sole entry so single-motion ticks avoid `head` tuple and `toVector` snapshot allocations.
    private var soleSignal: Signal[?]                             = NoSignal
    private var soleMotion: Motion                                = NoMotion

    def nonEmpty: Boolean = motions.nonEmpty
    def size: Int         = motions.size

    def put(signal: Signal[?], motion: Motion): Unit =
      motions.update(signal, motion)
      if motions.size == 1 then
        soleSignal = signal
        soleMotion = motion
      else
        soleSignal = NoSignal
        soleMotion = NoMotion

    def remove(signal: Signal[?]): Unit =
      val _ = motions.remove(signal)
      syncSole()

    def removeIfCurrent(signal: Signal[?], motion: Motion): Unit =
      if motions.getOrElse(signal, NoMotion) eq motion then
        val _ = motions.remove(signal)
        syncSole()

    def singleSignal: Signal[?] = soleSignal
    def singleMotion: Motion    = soleMotion

    def snapshot(): Vector[(Signal[?], Motion)] = motions.toVector

    private def syncSole(): Unit =
      if motions.size == 1 then
        val (signal, motion) = motions.head
        soleSignal = signal
        soleMotion = motion
      else
        soleSignal = NoSignal
        soleMotion = NoMotion

  private val NoLoop: Loop = Loop(() => 0L, () => ())

  private val loops = ConcurrentHashMap[RenderThread.RenderLoop, Loop]()

  private def loop: Loop =
    val key     = RenderThread.capture()
    val current = loops.getOrDefault(key, NoLoop)
    if current ne NoLoop then current
    else loops.computeIfAbsent(key, _ => Loop(() => System.nanoTime(), () => ()))

  /** Half the semi-implicit Euler stability limit (`h_max = 2 / (d + sqrt(d^2 + 1))`), capped at 60 Hz. */
  private def stableSubStep(frequency: Double, damping: Double): Double =
    val safeStepSize = 1.0 / (damping + math.hypot(damping, 1.0))
    math.min(DefaultSubStep, safeStepSize / frequency)

  /** Binds the calling thread's render loop to `clock` (the run's `nanoTime`) and `wake` (its redraw request). */
  private[dsl] def attachToCurrentLoop(clock: () => Long, wake: () => Unit): Unit =
    val _ = loops.put(RenderThread.capture(), Loop(clock, wake))

  /** Drops `loop`'s motions and clock once its runner has exited. */
  private[dsl] def releaseLoop(loop: RenderThread.RenderLoop): Unit =
    val _ = loops.remove(loop)

  /** Whether the calling loop has a motion in flight — what the ambient ticker asks before standing down. */
  private[dsl] def isActive: Boolean =
    loops.getOrDefault(RenderThread.capture(), NoLoop).nonEmpty

  /** One tick: samples every motion of the calling loop at its clock and sets the signals, dropping finished ones. */
  private[dsl] def step(): Unit =
    val current = loops.getOrDefault(RenderThread.capture(), NoLoop)
    if current ne NoLoop then
      val size = current.size
      if size == 1 then
        val signal = current.singleSignal
        val motion = current.singleMotion
        stepEntry(current, signal, motion, current.clock())
      else if size > 1 then
        val now      = current.clock()
        val snapshot = current.snapshot()
        var i        = 0
        while i < snapshot.length do
          val (signal, motion) = snapshot(i)
          stepEntry(current, signal, motion, now)
          i += 1

  private def stepEntry(current: Loop, signal: Signal[?], motion: Motion, now: Long): Unit =
    if motion.cancelled then current.removeIfCurrent(signal, motion)
    else
      motion.step(now) match
        case MotionStep.Done(apply)    =>
          current.removeIfCurrent(signal, motion)
          apply()
        case MotionStep.Running(apply) =>
          apply()
        case MotionStep.Hold           =>
          ()

  private def snap[A](signal: Signal[A], target: A): Cancelable =
    // still replaces the motion in flight, or its next sample would overwrite `target`; a lookup, not `loop`, so a
    // call outside any run allocates no Loop
    val current = loops.getOrDefault(RenderThread.capture(), NoLoop)
    if current ne NoLoop then current.remove(signal)
    signal.set(target)
    () => ()

  private def register(signal: Signal[?], motion: Motion): Cancelable =
    val current = loop
    current.put(signal, motion)
    // the ambient ticker is retargeted after a frame, so a run with no tick rate owes one frame before it ticks
    current.wake()
    () =>
      RenderThread.checkRenderThread()
      motion.cancelled = true
      current.removeIfCurrent(signal, motion)

  private[dsl] def startTween[A](
      signal: Signal[A],
      from: A,
      target: A,
      duration: FiniteDuration,
      easing: Easing,
      interp: Interpolable[A],
  ): Cancelable =
    // before any `loops` access: off the render thread `capture()` still finds the sole loop, whose map is unguarded
    RenderThread.checkRenderThread()
    if duration <= Duration.Zero || from == target then snap(signal, target)
    else
      val current = loop
      val motion  = TweenMotion(
        current.clock(),
        Tween(0.0, 1.0, duration, easing),
        sample => signal.set(interp.interpolate(from, target, sample)),
        () => signal.set(target),
      )
      register(signal, motion)

  private[dsl] def startSpring[A](
      signal: Signal[A],
      from: A,
      target: A,
      frequency: Double,
      damping: Double,
      interp: Interpolable[A],
  ): Cancelable =
    RenderThread.checkRenderThread()
    require(frequency > 0 && !frequency.isInfinite, s"a spring needs a positive finite frequency, got $frequency")
    require(damping > 0 && !damping.isInfinite, s"a spring needs positive finite damping, got $damping")
    require((frequency * frequency).isFinite, s"a spring frequency squared must be finite, got $frequency")
    require(
      (2.0 * damping * frequency).isFinite,
      s"a spring damping term must be finite, got frequency=$frequency, damping=$damping",
    )
    val subStep = stableSubStep(frequency, damping)
    require(
      subStep > 0.0 && subStep.isFinite,
      s"a spring with frequency $frequency and damping $damping yields an invalid time step: $subStep",
    )
    val spring  = Spring(frequency, damping, subStep)
    if from == target then snap(signal, target)
    else
      val current = loop
      val motion  = SpringMotion(
        current.clock(),
        spring,
        sample => signal.set(interp.interpolate(from, target, sample)),
        () => signal.set(target),
      )
      register(signal, motion)
