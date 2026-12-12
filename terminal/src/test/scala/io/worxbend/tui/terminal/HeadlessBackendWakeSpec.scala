package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyEvent, Size}

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.{Duration, DurationInt}

/** [[HeadlessBackend.wake]] must honour the [[Backend.wake]] contract the JLine backend honours: an in-flight
  * `readEvent` returns promptly as `Right(None)`, so work queued onto the render thread — and a `Pilot` waiting on it —
  * is not held hostage to the runner's poll timeout, which is the whole tick rate when the app has one.
  */
final class HeadlessBackendWakeSpec extends AnyFunSuite:

  private def key(c: Char): Event = Event.Key(KeyEvent.char(c))

  private final case class WakeOutcome(result: Option[Either[BackendError, Option[Event]]], elapsedMillis: Long)

  /** Runs `readEvent(timeout)` on its own thread and answers what it returned, or `None` if it had not returned after
    * `wait`, along with the milliseconds elapsed from `during` until the reader finished. A read that never returns is
    * the defect under test, so it must fail the test rather than hang it; the reader thread is a daemon and is released
    * with a posted event on the way out.
    */
  private def readOnThread(
      backend: HeadlessBackend,
      timeout: Duration,
      wait: Duration,
  )(during: => Unit): WakeOutcome =
    val started  = CountDownLatch(1)
    val done     = CountDownLatch(1)
    val result   = AtomicReference[Option[Either[BackendError, Option[Event]]]](None)
    val reader   = Thread(
      () =>
        started.countDown()
        result.set(Some(backend.readEvent(timeout)))
        done.countDown()
      ,
      "headless-wake-reader",
    )
    reader.setDaemon(true)
    reader.start()
    assert(started.await(2, TimeUnit.SECONDS))
    awaitParked(reader)
    val begun    = System.nanoTime()
    during
    val finished = done.await(wait.toMillis, TimeUnit.MILLISECONDS)
    val elapsed  = (System.nanoTime() - begun) / 1_000_000L
    if !finished then backend.postEvent(key('!')) // release a reader that ignored the wake, so the JVM can exit
    WakeOutcome(if finished then result.get() else None, elapsed)

  /** Spins until `reader` is parked inside the queue poll, so `during` acts on an in-flight read rather than racing the
    * reader to it: a wake that lands first still leaves a token, and the test would pass without exercising the
    * interrupt it is named for. Bounded, so a reader that never parks fails the test instead of hanging it.
    */
  private def awaitParked(reader: Thread): Unit =
    val parked   = Set(Thread.State.WAITING, Thread.State.TIMED_WAITING)
    val deadline = System.nanoTime() + 2_000_000_000L
    while !parked(reader.getState) && System.nanoTime() < deadline do Thread.onSpinWait()
    assert(parked(reader.getState), s"reader never parked; last state ${reader.getState}")

  test("wake() from another thread returns an in-flight readEvent(Duration.Inf) as Right(None)"):
    // the infinite path has no poll slice to fall back on: only the wake can end it
    val backend = HeadlessBackend(Size(10, 2))
    val outcome = readOnThread(backend, Duration.Inf, 2.seconds)(backend.wake())
    assert(outcome.result == Some(Right(None)), s"readEvent did not return within 2 s after wake(): ${outcome.result}")
    assert(backend.wakeCount == 1)

  test("wake() from another thread returns an in-flight readEvent(3.seconds) before the timeout as Right(None)"):
    val backend = HeadlessBackend(Size(10, 2))
    val outcome = readOnThread(backend, 3.seconds, 2.seconds)(backend.wake())
    assert(outcome.result == Some(Right(None)), s"readEvent answered ${outcome.result}")
    // the bound excludes the 3 s poll a counter-only wake left in place, with headroom for a loaded CI runner
    assert(outcome.elapsedMillis < 2500L, s"readEvent took ${outcome.elapsedMillis} ms after the wake")

  test("an idle readEvent(3.seconds) advances idleReads before the timeout expires"):
    // `Pilot.waitForIdle` needs an idle read within its 2 s deadline whatever the tick rate; the poll is sliced so
    // one arrives, and the early `Right(None)` is what `Backend.readEvent`'s contract already permits
    val backend = HeadlessBackend(Size(10, 2))
    val begun   = System.nanoTime()
    assert(backend.readEvent(3.seconds) == Right(None))
    val elapsed = (System.nanoTime() - begun) / 1_000_000L
    assert(elapsed < 2500L, s"the idle read took $elapsed ms")
    assert(backend.idleReads == 1)

  test("pendingEvents counts posted events, not wake tokens"):
    val backend = HeadlessBackend(Size(10, 2))
    backend.wake()
    backend.wake()
    assert(backend.pendingEvents == 0)
    backend.postEvent(key('a'))
    backend.postEvent(key('b'))
    assert(backend.pendingEvents == 2)
    val _       = backend.readEvent(10.millis) // the token
    assert(backend.readEvent(10.millis) == Right(Some(key('a'))))
    assert(backend.pendingEvents == 1)

  test("postEvent after wake is still delivered in order"):
    val backend = HeadlessBackend(Size(10, 2))
    backend.wake()
    backend.postEvent(key('a'))
    backend.postEvent(key('b'))
    assert(backend.readEvent(10.millis) == Right(None)) // the wake, answered first because it was asked first
    assert(backend.readEvent(10.millis) == Right(Some(key('a'))))
    assert(backend.readEvent(10.millis) == Right(Some(key('b'))))

  test("a wake that finds the queue empty counts as an idle read; one that finds a posted event does not"):
    val backend = HeadlessBackend(Size(10, 2))
    backend.wake()
    assert(backend.readEvent(10.millis) == Right(None))
    assert(backend.idleReads == 1, "a wake with nothing posted is an idle look at the queue")
    backend.wake()
    backend.postEvent(key('x'))
    assert(backend.readEvent(10.millis) == Right(None)) // the token, with `x` queued behind it
    assert(backend.idleReads == 1, "a wake with an event waiting is not an idle read")
    assert(backend.readEvent(10.millis) == Right(Some(key('x'))))
    assert(backend.idleReads == 1)

  test("ten wakes with no reader cost one token"):
    // one spurious loop iteration for a burst of wakes, not ten: the event posted after them is the *second* read
    val backend = HeadlessBackend(Size(10, 2))
    for _ <- 1 to 10 do backend.wake()
    backend.postEvent(key('k'))
    assert(backend.wakeCount == 10)
    assert(backend.readEvent(10.millis) == Right(None))
    assert(backend.readEvent(10.millis) == Right(Some(key('k'))))
