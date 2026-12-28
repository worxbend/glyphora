package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.runtime.{Cancelable, RenderThread, Signal}
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.{ManualClock, Pilot}

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.{Duration, DurationInt}

/** `signal.animateTo(target, duration, easing)` moves a `Signal[Double]` or `Signal[Int]` along a `Tween` on the ticks
  * the run already has. Driven by a `ManualClock` through a configured tick rate, so every sample is an exact moment on
  * the curve rather than whatever wall-clock time happened to pass.
  */
final class SignalMotionSpec extends AnyFunSuite with PilotFixture:

  test("a Double signal reaches its target at the duration, through the easing curve, under a manual clock"):
    val backend = HeadlessBackend(Size(20, 3))
    val clock   = ManualClock()
    val value   = Signal(0.0)
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(100.millis))
      override def bindings: KeyBindings            =
        KeyBindings(binding("a", "animate") { val _ = value.animateTo(100.0, 400.millis, Easing.QuadOut) })
      def view(using ReactiveScope, Theme): Element = text(f"${value.get}%.2f")
    val pilot   = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    pilot.press("a").waitForIdle()
    assert(pilot.screenLines.head.trim == "0.00")
    // QuadOut: 1 - (1 - t)^2, so a quarter of the way in time is 43.75% of the way in value, half is 75%
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "43.75")
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "75.00")
    pilot.advanceClock(clock, 200.millis)
    assert(pilot.screenLines.head.trim == "100.00")
    // finished: a further tick paints nothing new, and the value stays put
    pilot.advanceClock(clock, 100.millis, draws = 0)
    pilot.waitForIdle()
    assert(pilot.screenLines.head.trim == "100.00")
    pilot.interrupt()
    val _       = pilot.awaitTermination()

  test("animateTo off the render thread fails fast and leaves no motion registered"):
    val value = Signal(0.0)
    withTickingApp(value)(KeyBindings()) { (pilot, _) =>
      val _ = intercept[IllegalStateException](value.animateTo(1.0, 200.millis, Easing.Linear))
      assert(!pilot.readOnRenderThread(SignalMotion.isActive))
    }

  test("cancelling a motion off the render thread fails fast and leaves the motion running"):
    val value  = Signal(0.0)
    val handle = new java.util.concurrent.atomic.AtomicReference[Cancelable]()
    withTickingApp(value)(
      KeyBindings(binding("a", "animate")(handle.set(value.animateTo(1.0, 400.millis, Easing.Linear))))
    ) { (pilot, _) =>
      pilot.press("a").waitForIdle()
      val _ = intercept[IllegalStateException](handle.get.cancel())
      assert(pilot.readOnRenderThread(SignalMotion.isActive))
    }

  test("an Int sample past Int range saturates at the bound instead of wrapping to the other sign"):
    val int = summon[AnimatedValue[Int]]
    assert(int.fromDouble(Int.MaxValue.toDouble * 1.1) == Int.MaxValue)
    assert(int.fromDouble(Int.MinValue.toDouble * 1.1) == Int.MinValue)

  /** Runs `bindings` under a 100 ms manual tick whose every tick paints (a tick counter is on screen), so each
    * `advanceClock` waits for the very frame the tick produced — a motion that wrongly kept running cannot slip past
    * the assertion the way it could behind a frame that never comes.
    */
  private def withTickingApp(value: Signal[Double])(keys: => KeyBindings)(body: (Pilot, ManualClock) => Unit): Unit =
    val backend = HeadlessBackend(Size(20, 3))
    val clock   = ManualClock()
    val ticks   = Signal(0)
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(100.millis))
      override def bindings: KeyBindings            = keys
      override def onTick(): Unit                   = ticks.set(ticks.peek + 1)
      def view(using ReactiveScope, Theme): Element = text(f"${value.get}%.2f ${ticks.get}")
    val pilot   = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    body(pilot, clock)
    pilot.interrupt()
    val _       = pilot.awaitTermination()

  private def shown(pilot: Pilot): String = pilot.screenLines.head.trim.takeWhile(_ != ' ')

  test("an immediate animateTo replaces the motion in flight, so the old tween cannot overwrite it"):
    val value = Signal(0.0)
    withTickingApp(value)(
      KeyBindings(
        binding("a", "animate") { val _ = value.animateTo(1.0, 600.millis, Easing.Linear) },
        binding("z", "snap") { val _ = value.animateTo(0.0, Duration.Zero, Easing.Linear) },
      )
    ) { (pilot, clock) =>
      pilot.press("a").waitForIdle()
      pilot.advanceClock(clock, 100.millis)
      pilot.press("z").waitForIdle()
      assert(shown(pilot) == "0.00")
      pilot.advanceClock(clock, 600.millis)
      assert(shown(pilot) == "0.00")
    }

  test("animateTo the current value stops the motion in flight where it stands"):
    val value = Signal(0.0)
    withTickingApp(value)(
      KeyBindings(
        binding("a", "animate") { val _ = value.animateTo(1.0, 400.millis, Easing.Linear) },
        binding("h", "hold") { val _ = value.animateTo(value.peek, 400.millis, Easing.Linear) },
      )
    ) { (pilot, clock) =>
      pilot.press("a").waitForIdle()
      pilot.advanceClock(clock, 100.millis)
      assert(shown(pilot) == "0.25")
      pilot.press("h").waitForIdle()
      pilot.advanceClock(clock, 400.millis)
      assert(shown(pilot) == "0.25")
    }

  test("an Int signal rounds each sample and lands exactly on its target"):
    val backend = HeadlessBackend(Size(20, 3))
    val clock   = ManualClock()
    val count   = Signal(0)
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(100.millis))
      override def bindings: KeyBindings            =
        KeyBindings(binding("a", "animate") { val _ = count.animateTo(10, 400.millis, Easing.Linear) })
      def view(using ReactiveScope, Theme): Element = text(count.get.toString)
    val pilot   = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    pilot.press("a").waitForIdle()
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "3") // 2.5 rounds half up
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "5")
    pilot.advanceClock(clock, 200.millis)
    assert(pilot.screenLines.head.trim == "10")
    pilot.interrupt()
    val _ = pilot.awaitTermination()

  test("with no tick rate configured, the ambient ticker carries the motion to its target and then stands down"):
    val backend = HeadlessBackend(Size(20, 3))
    val value   = Signal(0.0)
    val app     = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings(binding("a", "animate") { val _ = value.animateTo(1.0, 200.millis, Easing.Linear) })
      // the unrounded value, not `%.2f`: a late tick under load can sample 0.995 <= v < 1.0, which `%.2f` already shows
      // as "1.00" while the motion still owes its final tick — and that tick's frame then lands in the window below
      def view(using ReactiveScope, Theme): Element = text(value.get.toString)
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.press("a")
    pilot.waitUntil("the motion to reach its target")(pilot.screenLines.head.trim == "1.0")
    pilot.waitForIdle()
    // the ticker that carried it must not keep asking for frames once nothing is moving
    val settled = backend.drawCount
    Thread.sleep(300)
    assert(
      backend.drawCount == settled,
      s"redraws kept coming after the motion finished: $settled -> ${backend.drawCount}",
    )
    pilot.interrupt()
    val _       = pilot.awaitTermination()

  test("starting a second animation on the same signal replaces the first, and cancel stops one in flight"):
    val backend = HeadlessBackend(Size(20, 3))
    val clock   = ManualClock()
    val value   = Signal(0.0)
    var handle  = Option.empty[Cancelable]
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(100.millis))
      override def bindings: KeyBindings            = KeyBindings(
        binding("a", "animate up") { handle = Some(value.animateTo(100.0, 400.millis, Easing.Linear)) },
        binding("b", "animate down instead") { handle = Some(value.animateTo(-100.0, 400.millis, Easing.Linear)) },
        binding("c", "cancel")(handle.foreach(_.cancel())),
      )
      def view(using ReactiveScope, Theme): Element = text(f"${value.get}%.1f")
    val pilot   = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    pilot.press("a").waitForIdle()
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "25.0")
    pilot.press("b").waitForIdle() // from 25 towards -100 over 400ms: -31.25 per 100ms
    pilot.advanceClock(clock, 100.millis)
    assert(pilot.screenLines.head.trim == "-6.3")
    pilot.press("c").waitForIdle()
    pilot.advanceClock(clock, 100.millis, draws = 0)
    pilot.waitForIdle()
    assert(pilot.screenLines.head.trim == "-6.3", "a cancelled animation must not move the signal again")
    pilot.interrupt()
    val _ = pilot.awaitTermination()

  /** Steps one motion on the test thread's own loop under a hand-driven clock, past its duration, and returns the
    * signal's final value — no runner, so the finishing tick is observed without any `%.2f` rounding in between.
    */
  private def landedValue(from: Double, to: Double): Double =
    val value = Signal(from)
    var nanos = 0L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = value.animateTo(to, 400.millis, Easing.Linear)
      nanos = 500.millis.toNanos
      SignalMotion.step()
      assert(!SignalMotion.isActive, "the motion must be finished after its duration")
      value.peek
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("a Double motion lands exactly on its target, even where from + (to - from) * 1 rounds off it"):
    // 0.7 + (0.1 - 0.7) * 1.0 is 0.09999999999999998 in IEEE-754
    assert(landedValue(0.7, 0.1) == 0.1)

  test("a Double motion that starts from NaN still lands on its target"):
    assert(landedValue(Double.NaN, 1.0) == 1.0)

  test("animateTo interpolates Color, Position, Rect, and custom Interpolable signals"):
    final case class Marker(x: Double)
    given Interpolable[Marker] = (from, to, t) => Marker(summon[Interpolable[Double]].interpolate(from.x, to.x, t))

    val color  = Signal[Color](Color.Red)
    val pos    = Signal(Position(0, 0))
    val rect   = Signal(Rect(0, 0, 10, 10))
    val marker = Signal(Marker(0.0))
    var nanos  = 0L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = color.animateTo(Color.Blue, 400.millis, Easing.Linear)
      val _ = pos.animateTo(Position(10, 20), 400.millis, Easing.Linear)
      val _ = rect.animateTo(Rect(10, 20, 0, 0), 400.millis, Easing.BackOut)
      val _ = marker.animateTo(Marker(8.0), 400.millis, Easing.Linear)

      nanos = 200.millis.toNanos
      SignalMotion.step()
      assert(color.peek == Color.mix(Color.Red, Color.Blue, 0.5))
      assert(pos.peek == Position(5, 10))
      assert(rect.peek.width >= 0 && rect.peek.height >= 0)
      assert(marker.peek == Marker(4.0))

      // BackOut overshoots > 1.0 near t = 0.75; Rect dimensions must remain non-negative
      nanos = 300.millis.toNanos
      SignalMotion.step()
      assert(rect.peek.width >= 0 && rect.peek.height >= 0)

      nanos = 400.millis.toNanos
      SignalMotion.step()
      assert(!SignalMotion.isActive)
      assert(color.peek == Color.Blue)
      assert(pos.peek == Position(10, 20))
      assert(rect.peek == Rect(10, 20, 0, 0))
      assert(marker.peek == Marker(8.0))
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo settles deterministically under a manual clock and stands down once at rest"):
    val backend = HeadlessBackend(Size(20, 3))
    val clock   = ManualClock()
    val value   = Signal(0.0)
    val app     = new TuiApp:
      override def config: RunnerConfig             = RunnerConfig(tickRate = Some(50.millis))
      override def bindings: KeyBindings            =
        KeyBindings(binding("s", "spring") { val _ = value.springTo(100.0, frequency = 12.0, damping = 0.75) })
      def view(using ReactiveScope, Theme): Element = text(f"${value.get}%.2f")
    val pilot   = startPilot(backend)(app.runWith(backend, clock.reading))
    pilot.waitForIdle()
    pilot.press("s").waitForIdle()
    assert(pilot.screenLines.head.trim == "0.00")

    var ticks = 0
    while pilot.readOnRenderThread(SignalMotion.isActive) && ticks < 40 do
      pilot.advanceClock(clock, 50.millis)
      ticks += 1

    assert(!pilot.readOnRenderThread(SignalMotion.isActive), "spring should have settled within 2s")
    assert(ticks > 1)
    assert(pilot.screenLines.head.trim == "100.00")
    // Settled: a further tick paints nothing new and leaves the value exact
    pilot.advanceClock(clock, 50.millis, draws = 0)
    pilot.waitForIdle()
    assert(pilot.screenLines.head.trim == "100.00")
    pilot.interrupt()
    val _ = pilot.awaitTermination()

  test("an underdamped springTo overshoots its target before settling"):
    val value = Signal(0.0)
    var nanos = 0L
    var peak  = 0.0
    var steps = 0
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = value.springTo(100.0, frequency = 12.0, damping = 0.2)
      while SignalMotion.isActive && steps < 400 do
        nanos += 20.millis.toNanos
        SignalMotion.step()
        peak = math.max(peak, value.peek)
        steps += 1
      assert(!SignalMotion.isActive, "underdamped spring should settle")
      assert(peak > 100.0, s"expected overshoot past 100.0, got peak=$peak")
      assert(value.peek == 100.0)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo settles Color, Position, and Rect signals"):
    val color = Signal[Color](Color.Red)
    val pos   = Signal(Position(0, 0))
    val rect  = Signal(Rect(0, 0, 4, 4))
    var nanos = 0L
    var steps = 0
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = color.springTo(Color.Green, frequency = 12.0, damping = 0.75)
      val _ = pos.springTo(Position(20, 10), frequency = 12.0, damping = 0.75)
      val _ = rect.springTo(Rect(10, 5, 20, 12), frequency = 12.0, damping = 0.75)
      while SignalMotion.isActive && steps < 200 do
        nanos += 50.millis.toNanos
        SignalMotion.step()
        assert(rect.peek.width >= 0 && rect.peek.height >= 0)
        steps += 1
      assert(!SignalMotion.isActive)
      assert(color.peek == Color.Green)
      assert(pos.peek == Position(20, 10))
      assert(rect.peek == Rect(10, 5, 20, 12))
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo off the render thread fails fast and leaves no motion registered"):
    val value = Signal(0.0)
    withTickingApp(value)(KeyBindings()) { (pilot, _) =>
      val _ = intercept[IllegalStateException](value.springTo(1.0))
      assert(!pilot.readOnRenderThread(SignalMotion.isActive))
    }

  test("springTo rejects invalid frequency or damping without disturbing an active motion"):
    val value = Signal(0.0)
    var nanos = 0L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = value.springTo(100.0, frequency = 12.0, damping = 0.75)
      assertThrows[IllegalArgumentException](value.springTo(50.0, frequency = 0.0))
      assertThrows[IllegalArgumentException](value.springTo(50.0, frequency = Double.NaN))
      assertThrows[IllegalArgumentException](value.springTo(50.0, frequency = Double.PositiveInfinity))
      assertThrows[IllegalArgumentException](value.springTo(50.0, damping = 0.0))
      assertThrows[IllegalArgumentException](value.springTo(50.0, damping = -1.0))
      assertThrows[IllegalArgumentException](value.springTo(50.0, damping = Double.PositiveInfinity))
      assert(SignalMotion.isActive)
      nanos = 50.millis.toNanos
      SignalMotion.step()
      assert(value.peek > 0.0)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo holds on non-positive clock deltas and remains stable across huge deltas"):
    val value = Signal(0.0)
    var nanos = 1_000_000_000L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = value.springTo(100.0, frequency = 12.0, damping = 0.75)
      // Same timestamp: holds without moving
      SignalMotion.step()
      assert(value.peek == 0.0)
      assert(SignalMotion.isActive)
      // Clock moved backward: holds without moving
      nanos = 500_000_000L
      SignalMotion.step()
      assert(value.peek == 0.0)
      assert(SignalMotion.isActive)
      // Huge forward jump: clamped safely, finite progress, no exception
      nanos = 10_000_000_000L
      SignalMotion.step()
      assert(value.peek.isFinite && value.peek > 0.0)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo replaces in-flight motions, snaps when already at target, and honors cancel"):
    val value = Signal(0.0)
    var nanos = 0L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val first = value.springTo(100.0, frequency = 12.0, damping = 0.75)
      nanos = 100.millis.toNanos
      SignalMotion.step()
      val mid   = value.peek
      assert(mid > 0.0 && mid < 100.0)

      // Replace with opposite spring; cancelling the old handle must not stop the new one
      val second = value.springTo(0.0, frequency = 12.0, damping = 0.75)
      first.cancel()
      assert(SignalMotion.isActive)
      nanos = 200.millis.toNanos
      SignalMotion.step()
      val after  = value.peek
      assert(after < mid)

      // Cancel stops the active spring in place
      second.cancel()
      assert(!SignalMotion.isActive)
      nanos = 400.millis.toNanos
      SignalMotion.step()
      assert(value.peek == after)

      // Start again and snap immediately by springing to the current value
      val _       = value.springTo(100.0)
      assert(SignalMotion.isActive)
      val current = value.peek
      val _       = value.springTo(current)
      assert(!SignalMotion.isActive)
      assert(value.peek == current)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("springTo rejects extreme parameters that overflow and handles huge sub-step counts without crashing"):
    val value = Signal(0.0)
    var nanos = 0L
    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      assertThrows[IllegalArgumentException](value.springTo(1.0, frequency = 1e308, damping = 0.7))
      assertThrows[IllegalArgumentException](value.springTo(1.0, frequency = 1e155, damping = 1.0))
      assertThrows[IllegalArgumentException](value.springTo(1.0, frequency = 1.0, damping = 1e308))
      assertThrows[IllegalArgumentException](value.springTo(1.0, frequency = 1e153, damping = 1e160))

      // Valid large frequency whose squared value fits in Double: dt / subStep is enormous but must clamp safely
      val _ = value.springTo(10.0, frequency = 1e153, damping = 1.0)
      nanos = 16.millis.toNanos
      SignalMotion.step()
      assert(value.peek.isFinite)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("with no tick rate configured, springTo drives through the ambient ticker and stands down"):
    val backend = HeadlessBackend(Size(20, 3))
    val value   = Signal(0.0)
    val app     = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings(binding("s", "spring") { val _ = value.springTo(1.0, frequency = 18.0, damping = 0.85) })
      def view(using ReactiveScope, Theme): Element = text(value.get.toString)
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    pilot.press("s")
    pilot.waitUntil("the spring motion to settle on its target")(pilot.screenLines.head.trim == "1.0")
    pilot.waitForIdle()
    val settled = backend.drawCount
    Thread.sleep(300)
    assert(
      backend.drawCount == settled,
      s"redraws kept coming after the spring settled: $settled -> ${backend.drawCount}",
    )
    pilot.interrupt()
    val _       = pilot.awaitTermination()

  test("step is a safe no-op when unattached or empty and does not read the clock"):
    SignalMotion.step()
    assert(!SignalMotion.isActive)

    var clockReads = 0
    SignalMotion.attachToCurrentLoop(
      () => {
        clockReads += 1
        0L
      },
      () => (),
    )
    try
      SignalMotion.step()
      assert(!SignalMotion.isActive)
      assert(clockReads == 0)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("single-entry fast path stays safe under re-entrant animateTo and cancel"):
    var nanos       = 0L
    var started     = false
    var firstCancel = Option.empty[Cancelable]
    val first       = Signal(0.0)
    val second      = Signal(0.0)

    given Interpolable[Double] = (from, to, t) =>
      if !started && t > 0.0 && t < 1.0 then
        started = true
        // Start a second motion re-entrantly while stepping the single-entry fast path;
        // it must not run until the next tick.
        val _ = second.animateTo(50.0, 200.millis, Easing.Linear)
        // Cancel the first motion from inside its own callback.
        firstCancel.foreach(_.cancel())
      from + (to - from) * t

    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      firstCancel = Some(first.animateTo(100.0, 200.millis, Easing.Linear))
      nanos = 100.millis.toNanos
      SignalMotion.step()
      assert(started)
      assert(second.peek == 0.0, "re-entrantly started motion must wait for the next tick")
      // Now only `second` remains active (single-entry fast path after 2 -> 1 transition)
      assert(SignalMotion.isActive)
      val frozenFirst = first.peek
      nanos = 200.millis.toNanos
      SignalMotion.step()
      assert(first.peek == frozenFirst)
      assert(second.peek == 25.0)
      nanos = 300.millis.toNanos
      SignalMotion.step()
      assert(second.peek == 50.0)
      assert(!SignalMotion.isActive)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("re-entrant springTo inside Done callback survives 1 -> 0 -> 1 transition"):
    var nanos  = 0L
    var fired  = false
    val target = Signal(0.0)
    // Trigger `target.springTo(...)` synchronously inside `value.set(10.0)` when the tween finishes (MotionStep.Done).
    val value  = Signal(0.0)(using
      (incoming, current) =>
        if incoming == 10.0 && !fired then
          fired = true
          val _ = target.springTo(100.0, frequency = 12.0, damping = 0.75)
        incoming == current
    )

    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = value.animateTo(10.0, 100.millis, Easing.Linear)
      nanos = 100.millis.toNanos
      SignalMotion.step()
      assert(fired)
      assert(value.peek == 10.0)
      assert(target.peek == 0.0, "chained spring must wait for the next tick")
      assert(SignalMotion.isActive)

      nanos = 150.millis.toNanos
      SignalMotion.step()
      assert(target.peek > 0.0)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("multi-entry snapshot handles re-entrant cancel, replacement, and addition deterministically"):
    var nanos        = 0L
    var triggered    = false
    val first        = Signal(0.0)
    val second       = Signal(0.0)
    val third        = Signal(0.0)
    var secondHandle = Option.empty[Cancelable]

    given Interpolable[Double] = (from, to, t) =>
      if to == 100.0 && !triggered then
        triggered = true
        // Cancel `second` before the snapshot reaches it, and start `third`
        secondHandle.foreach(_.cancel())
        val _ = third.animateTo(30.0, 100.millis, Easing.Linear)
      from + (to - from) * t

    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = first.animateTo(100.0, 200.millis, Easing.Linear)
      secondHandle = Some(second.animateTo(200.0, 200.millis, Easing.Linear))
      nanos = 100.millis.toNanos
      SignalMotion.step()
      assert(triggered)
      assert(first.peek == 50.0)
      assert(second.peek == 0.0, "cancelled second motion must not step")
      assert(third.peek == 0.0, "newly added third motion must wait for next tick")
      assert(SignalMotion.isActive)

      nanos = 200.millis.toNanos
      SignalMotion.step()
      assert(first.peek == 100.0)
      assert(second.peek == 0.0)
      assert(third.peek == 30.0)
      assert(!SignalMotion.isActive)
    finally SignalMotion.releaseLoop(RenderThread.capture())

  test("multi-entry snapshot replacement does not let the old handle cancel the replacement"):
    var nanos     = 0L
    var replaced  = false
    val first     = Signal(0.0)
    val second    = Signal(0.0)
    var oldHandle = Option.empty[Cancelable]

    given Interpolable[Double] = (from, to, t) =>
      if to == 100.0 && !replaced then
        replaced = true
        val _ = second.springTo(200.0, frequency = 12.0, damping = 0.75)
        oldHandle.foreach(_.cancel())
      from + (to - from) * t

    SignalMotion.attachToCurrentLoop(() => nanos, () => ())
    try
      val _ = first.animateTo(100.0, 200.millis, Easing.Linear)
      oldHandle = Some(second.animateTo(50.0, 200.millis, Easing.Linear))
      nanos = 100.millis.toNanos
      SignalMotion.step()
      assert(replaced)
      assert(SignalMotion.isActive)
      nanos = 150.millis.toNanos
      SignalMotion.step()
      assert(second.peek > 0.0)
    finally SignalMotion.releaseLoop(RenderThread.capture())
