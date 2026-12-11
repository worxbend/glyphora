package io.worxbend.tui.dsl

import io.worxbend.tui.core.Effect

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

/** `AmbientTicker.retarget` as the plain function it is: what the frame demanded, plus the effects and toasts ageing
  * outside the tree, decides the one interval the run's own ticker runs at — or that it runs at all. No app, no sleep.
  */
final class AmbientTickerSpec extends AnyFunSuite:

  private given ReactiveScope = ReactiveScope.untracked

  private def withTicker(effects: EffectStack = EffectStack(() => 0L))(body: (AmbientTicker, RunState) => Unit): Unit =
    val run    = RunState(SplashPlayer(None, () => 0L), RunnerConfig())
    val ticker = AmbientTicker(effects, ToastStack(() => 0L), () => ())
    try body(ticker, run)
    finally ticker.cancel(run)

  test("a frame that read no clock arms no ticker"):
    withTicker() { (ticker, run) =>
      AnimationClock.beginFrame()
      ticker.retarget(run)
      assert(run.ambient.isEmpty)
    }

  test("the ticker runs at the interval the frame asked for, and stands down once a frame asks for none"):
    withTicker() { (ticker, run) =>
      AnimationClock.beginFrame()
      val _ = AnimationClock.elapsedEvery(40.millis)
      ticker.retarget(run)
      assert(run.ambient.map(_.interval).contains(40.millis))
      AnimationClock.beginFrame()
      ticker.retarget(run)
      assert(run.ambient.isEmpty)
    }

  test("a run the runner already ticks never arms a ticker of its own"):
    withTicker() { (ticker, run) =>
      run.runnerTicks = true
      AnimationClock.beginFrame()
      val _ = AnimationClock.elapsedEvery(40.millis)
      ticker.retarget(run)
      assert(run.ambient.isEmpty)
    }

  test("a running post-render effect asks for the default interval with no clock read on the frame"):
    val effects = EffectStack(() => 0L)
    effects.start(Effect.dissolve(150.millis))
    withTicker(effects) { (ticker, run) =>
      AnimationClock.beginFrame()
      ticker.retarget(run)
      assert(run.ambient.map(_.interval).contains(AnimationClock.DefaultInterval))
    }
