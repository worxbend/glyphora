package io.worxbend.tui.core

import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite

final class MotionSpec extends AnyFunSuite:

  test("every easing starts at 0 and ends at 1"):
    Easing.values.foreach { easing =>
      assert(math.abs(easing(0.0)) < 1e-6, s"$easing at 0")
      assert(math.abs(easing(1.0) - 1.0) < 1e-6, s"$easing at 1")
    }

  test("easings clamp their input to [0, 1]"):
    Easing.values.foreach { easing =>
      assert(easing(-5.0) == easing(0.0))
      assert(easing(5.0) == easing(1.0))
    }

  test("a NaN progress eases to the start of the curve instead of propagating NaN"):
    Easing.values.foreach { easing =>
      assert(easing(Double.NaN) == easing(0.0), s"$easing at NaN")
    }

  test("ease-out curves are ahead of linear in the first half, ease-in behind"):
    assert(Easing.CubicOut(0.25) > Easing.Linear(0.25))
    assert(Easing.CubicIn(0.25) < Easing.Linear(0.25))
    assert(Easing.QuintOut(0.1) > Easing.QuadOut(0.1)) // steeper family pulls further ahead early

  test("overshoot easings leave [0,1] mid-flight but still land on the endpoints"):
    val backPeak = (1 to 99).map(i => Easing.BackOut(i / 100.0)).max
    assert(backPeak > 1.0) // BackOut overshoots past the target before settling
    assert(math.abs(Easing.BackOut(1.0) - 1.0) < 1e-6)

  test("a non-positive tween duration is already at its target"):
    val zero     = Tween(2.0, 9.0, Duration.Zero)
    assert(zero.at(0.nanos) == 9.0)
    assert(zero.at(1.second) == 9.0)
    val negative = 1.millis - 2.millis
    assert(negative < Duration.Zero)
    assert(Tween(2.0, 9.0, negative).at(0.nanos) == 9.0)

  test("a non-positive tween duration is done at any elapsed, matching at"):
    assert(Tween(0.0, 1.0, Duration.Zero).isDone(1.millis - 2.millis))
    assert(Tween(0.0, 1.0, 5.seconds - 10.seconds).isDone(10.seconds - 20.seconds))

  test("a positive tween duration still eases across the interval"):
    val tween = Tween(0.0, 10.0, 1.second, Easing.Linear)
    assert(tween.at(0.nanos) == 0.0)
    assert(tween.at(500.millis) == 5.0)
    assert(tween.at(1.second) == 10.0)

  test("wide finite bounds that overflow Double subtraction interpolate without NaN or Infinity"):
    val tween = Tween(-1e308, 1e308, 1.second, Easing.Linear)
    assert(tween.at(0.nanos) == -1e308)
    assert(tween.at(500.millis) == 0.0)
    assert(tween.at(1.second) == 1e308)
    assert(Tween(-1e308, 1e308, Duration.Zero).at(0.nanos) == 1e308)

  test("infinite tween endpoints preserve endpoints and equal-infinity constants without NaN"):
    val constantInf = Tween(Double.PositiveInfinity, Double.PositiveInfinity, 1.second, Easing.Linear)
    assert(constantInf.at(0.nanos) == Double.PositiveInfinity)
    assert(constantInf.at(500.millis) == Double.PositiveInfinity)
    assert(constantInf.at(1.second) == Double.PositiveInfinity)

    val toInf = Tween(0.0, Double.PositiveInfinity, 1.second, Easing.Linear)
    assert(toInf.at(0.nanos) == 0.0)
    assert(toInf.at(500.millis) == Double.PositiveInfinity)
    assert(toInf.at(1.second) == Double.PositiveInfinity)

  test("a spring converges on its target and reports settled"):
    val spring = Spring(frequency = 8.0, damping = 1.0)
    var state  = Spring.State(0.0, 0.0)
    var steps  = 0
    while !spring.settled(state.position, state.velocity, 1.0) && steps < 10000 do
      state = spring.step(state, 1.0)
      steps += 1
    assert(steps < 10000, "spring did not settle")
    assert(math.abs(state.position - 1.0) < 1e-2)

  test("a spring reports settled from the state step returns"):
    val spring = Spring(frequency = 8.0, damping = 1.0)
    var state  = Spring.State(0.0, 0.0)
    var steps  = 0
    while !spring.settled(state, 1.0) && steps < 10000 do
      state = spring.step(state, 1.0)
      steps += 1
    assert(steps < 10000, "spring did not settle")
    assert(spring.settled(state.position, state.velocity, 1.0))

  test("a spring's settled state honours an explicit epsilon"):
    val spring = Spring()
    val near   = Spring.State(1.05, 0.0)
    assert(!spring.settled(near, 1.0))
    assert(spring.settled(near, 1.0, 0.1))

  test("a spring cannot be built with a time step that would never advance"):
    // `while !settled(...) do step(...)` is the documented usage, and a non-positive step makes that loop hang
    assertThrows[IllegalArgumentException](Spring(deltaTime = 0.0))
    assertThrows[IllegalArgumentException](Spring(deltaTime = -1.0 / 60))
    assertThrows[IllegalArgumentException](Spring().copy(deltaTime = 0.0))

  test("a spring cannot be built with a zero frequency, which never moves toward its target"):
    assertThrows[IllegalArgumentException](Spring(frequency = 0.0))

  test("a spring cannot be built with a negative or non-finite frequency"):
    assertThrows[IllegalArgumentException](Spring(frequency = -1.0))
    assertThrows[IllegalArgumentException](Spring(frequency = Double.NaN))
    assertThrows[IllegalArgumentException](Spring(frequency = Double.PositiveInfinity))

  test("a spring cannot be built with zero damping, which oscillates forever"):
    assertThrows[IllegalArgumentException](Spring(damping = 0.0))

  test("a spring cannot be built with negative or non-finite damping"):
    assertThrows[IllegalArgumentException](Spring(damping = -1.0))
    assertThrows[IllegalArgumentException](Spring(damping = Double.NaN))
    assertThrows[IllegalArgumentException](Spring(damping = Double.PositiveInfinity))

  test("a spring cannot be built with a time step too long for its stiffness, which diverges"):
    assertThrows[IllegalArgumentException](Spring(deltaTime = 0.25))
    assertThrows[IllegalArgumentException](Spring(frequency = 200.0))

  test("a spring cannot be built with damping so heavy that its integration diverges"):
    assertThrows[IllegalArgumentException](Spring(damping = 50.0))

  test("a spring cannot be built with an infinite time step"):
    assertThrows[IllegalArgumentException](Spring(deltaTime = Double.PositiveInfinity))

  test("the documented 20 Hz spring still settles"):
    val spring = Spring(frequency = 6.0, damping = 0.75, deltaTime = 0.05)
    val state  = Iterator.iterate(Spring.State(0.0, 0.0))(spring.step(_, 1.0)).take(10_000).find(spring.settled(_, 1.0))
    assert(state.isDefined)

  test("Spring.withStep converts FiniteDuration to seconds and preserves defaults"):
    assert(Spring.withStep(50.millis, frequency = 6.0, damping = 0.75) == Spring(6.0, 0.75, 0.05))
    assert(Spring.withStep(20.millis) == Spring(deltaTime = 0.02))

  test("Spring.withStep enforces the same duration and stability constraints"):
    assertThrows[IllegalArgumentException](Spring.withStep(Duration.Zero))
    assertThrows[IllegalArgumentException](Spring.withStep((-1).millis))
    assertThrows[IllegalArgumentException](Spring.withStep(250.millis))

  test("an underdamped spring overshoots its target at least once"):
    val spring = Spring(frequency = 12.0, damping = 0.2)
    var state  = Spring.State(0.0, 0.0)
    var maxPos = 0.0
    for _ <- 0 until 200 do
      state = spring.step(state, 1.0)
      maxPos = math.max(maxPos, state.position)
    assert(maxPos > 1.0, "underdamped spring should overshoot")

  test("every in-out easing passes through the midpoint"):
    Easing.values.filter(_.toString.endsWith("InOut")).foreach { easing =>
      assert(math.abs(easing(0.5) - 0.5) < 1e-9, s"$easing at 0.5")
    }

  test("every out easing mirrors its in easing"):
    val families = Seq("Quad", "Cubic", "Quart", "Quint", "Sine", "Expo", "Circ", "Back", "Elastic", "Bounce")
    for
      family <- families
      step   <- 0 to 20
    do
      val t       = step / 20.0
      val easeIn  = Easing.valueOf(s"${family}In")
      val easeOut = Easing.valueOf(s"${family}Out")
      assert(math.abs(easeOut(t) - (1 - easeIn(1 - t))) < 1e-9, s"$family at $t")

  test("bounce-out is continuous across its segment seams"):
    Seq(1.0, 2.0, 2.5).map(_ / 2.75).foreach { seam =>
      assert(math.abs(Easing.BounceOut(seam - 1e-9) - Easing.BounceOut(seam)) < 1e-6, s"seam at $seam")
    }

  test("bounce-out matches the reference value at 0.5"):
    assert(math.abs(Easing.BounceOut(0.5) - 0.765625) < 1e-9)
