package io.worxbend.tui.dsl

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

/** The per-frame tick demand `AnimationClock` builds from what a frame reads: the shortest interval asked for wins, and
  * each frame starts from nothing.
  *
  * No runner is started, so every call resolves the shared detached render loop; each test class forks its own JVM, so
  * no other suite can write that loop's demand in between.
  */
final class AnimationClockDemandSpec extends AnyFunSuite:

  private given ReactiveScope = ReactiveScope.untracked

  test("a frame that reads no clock demands no ticks"):
    AnimationClock.beginFrame()
    assert(AnimationClock.frameDemand.isEmpty)

  test("the shortest interval any read asked for is the frame's demand"):
    AnimationClock.beginFrame()
    val _ = AnimationClock.elapsedEvery(1.second)
    val _ = AnimationClock.elapsedEvery(50.millis)
    val _ = AnimationClock.elapsed
    assert(AnimationClock.frameDemand.contains(50.millis))

  test("beginFrame forgets the previous frame's demand"):
    AnimationClock.beginFrame()
    val _ = AnimationClock.elapsedEvery(50.millis)
    AnimationClock.beginFrame()
    assert(AnimationClock.frameDemand.isEmpty)

  test("a plain elapsed read demands the default interval"):
    AnimationClock.beginFrame()
    val _ = AnimationClock.elapsed
    assert(AnimationClock.frameDemand.contains(AnimationClock.DefaultInterval))
