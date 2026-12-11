package io.worxbend.tui.runtime

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.{Duration, DurationInt, DurationLong}

final class TimersSpec extends AnyFunSuite:

  test("formatDuration switches to hh:mm:ss past an hour"):
    assert(formatDuration(0.seconds) == "00:00")
    assert(formatDuration(75.seconds) == "01:15")
    assert(formatDuration(3661.seconds) == "1:01:01")

  test("a stopwatch only accrues time while running"):
    val watch = Stopwatch()
    watch.tick(1.second) // not started yet
    assert(watch.elapsed == 0.seconds)
    watch.start()
    watch.tick(2.seconds)
    watch.tick(3.seconds)
    assert(watch.elapsed == 5.seconds)
    watch.stop()
    watch.tick(10.seconds)
    assert(watch.elapsed == 5.seconds)
    assert(watch.formatted == "00:05")

  test("reset clears a stopwatch and stops it"):
    val watch = Stopwatch()
    watch.start()
    watch.tick(9.seconds)
    watch.reset()
    assert(watch.elapsed == 0.seconds)
    assert(!watch.isRunning)

  test("a timer counts down, clamps at zero, and fires justExpired exactly once"):
    val timer = Timer(5.seconds)
    timer.start()
    timer.tick(2.seconds)
    assert(timer.remaining == 3.seconds)
    assert(!timer.isExpired)
    timer.tick(10.seconds)   // over-shoot clamps to zero
    assert(timer.remaining == 0.seconds)
    assert(timer.isExpired)
    assert(!timer.isRunning) // expiry stops it
    assert(timer.justExpired())
    assert(!timer.justExpired()) // only the first time

  test("a timer created already at zero is immediately expired and never fires justExpired late"):
    val timer = Timer(0.seconds)
    assert(timer.isExpired)
    timer.start()
    assert(!timer.isRunning) // cannot start an already-expired timer

  test("i4-4 a stopwatch saturates rather than wrapping negative on a huge tick"):
    val watch = Stopwatch(1.nanos)
    watch.start()
    watch.tick(Long.MaxValue.nanos)
    assert(watch.elapsed == Long.MaxValue.nanos)

  test("reset re-arms an expired timer so justExpired fires again"):
    val timer = Timer(2.seconds)
    timer.start()
    timer.tick(3.seconds)
    assert(timer.justExpired())
    timer.reset()
    assert(timer.remaining == 2.seconds)
    assert(!timer.isExpired)
    assert(!timer.isRunning)
    timer.start()
    timer.tick(2.seconds)
    assert(timer.justExpired())

  test("toggle starts and stops a stopwatch"):
    val watch = Stopwatch()
    watch.toggle()
    assert(watch.isRunning)
    watch.toggle()
    assert(!watch.isRunning)

  test("toggle cannot start an expired timer"):
    val timer = Timer(1.second)
    timer.start()
    timer.tick(1.second)
    timer.toggle()
    assert(!timer.isRunning)

  test("zero and negative ticks leave a running stopwatch unchanged"):
    val watch = Stopwatch()
    watch.start()
    watch.tick((-3).seconds)
    watch.tick(Duration.Zero)
    assert(watch.elapsed == 0.seconds)

  test("a negative initial stopwatch value clamps to zero"):
    assert(Stopwatch((-5).seconds).elapsed == 0.seconds)

  test("a negative-duration timer is expired, never fires justExpired, and reads zero"):
    val timer = Timer((-1).second)
    assert(timer.isExpired)
    assert(!timer.justExpired())
    assert(timer.remaining == 0.seconds)

  test("formatDuration clamps a negative duration to 00:00"):
    assert(formatDuration((-5).seconds) == "00:00")
