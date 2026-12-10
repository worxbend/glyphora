package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, KeyModifiers}

import org.scalatest.funsuite.AnyFunSuite

import io.worxbend.tui.terminal.ScriptedInput.{Esc, NothingAvailable}

import java.io.InterruptedIOException
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.DurationInt
import scala.util.chaining.scalaUtilChainingOps

/** The production boundary for a wake that lands inside a sequence: [[EventPump.poll]] turns the interrupt into
  * `Right(None)`, and the decoder underneath it must have kept the consumed prefix for the next poll.
  */
final class EventPumpWakeSpec extends AnyFunSuite:

  /** A reader whose second read — the wait for the byte after `ESC` — is cut short by a wake. */
  private def escThenWake(): InputDecoder =
    var reads = 0
    InputDecoder { _ =>
      reads += 1
      if reads == 1 then Esc
      else if reads == 2 then throw new InterruptedIOException("wake")
      else NothingAvailable
    }

  test("a wake landing after ESC answers one poll with nothing and the next with the Escape key"):
    // the Escape used to be lost at this boundary: the first poll answered `Right(None)` and the `ESC` went with it
    val pump = EventPump(escThenWake())
    assert(pump.poll(100.millis) == Right(None))
    assert(pump.poll(100.millis) == Right(Some(Event.Key(KeyEvent(KeyCode.Escape, KeyModifiers.None)))))

  test("ESC, wake, x reaches the runner as Alt+x"):
    var reads = 0
    val input = InputDecoder { _ =>
      reads += 1
      reads match
        case 1 => Esc
        case 2 => throw new InterruptedIOException("wake")
        case 3 => 'x'.toInt
        case _ => NothingAvailable
    }
    val pump  = EventPump(input)
    assert(pump.poll(100.millis) == Right(None))
    assert(pump.poll(100.millis) == Right(Some(Event.Key(KeyEvent(KeyCode.Char('x'), KeyModifiers.Alt)))))

  test("a wake that stalls between finding the reader and interrupting it never reaches the render thread late"):
    // the wake thread used to read `Some(renderThread)`, stall, and interrupt it after `poll` had already returned:
    // the stale interrupt then surfaced in frame composition or user code as an InterruptedException
    val stalled               = CountDownLatch(1)
    val returned              = CountDownLatch(1)
    val waker                 = AtomicReference[Option[Thread]](None)
    val stall: Thread => Unit = _ =>
      stalled.countDown()
      val _ = returned.await(200, TimeUnit.MILLISECONDS)
    lazy val pump: EventPump  = EventPump(
      InputDecoder { _ =>
        waker.set(Some(Thread(() => pump.wake()).tap(_.start())))
        assert(stalled.await(5, TimeUnit.SECONDS))
        NothingAvailable
      },
      stall,
    )
    val _                     = pump.poll(100.millis)
    returned.countDown()
    waker.get().foreach(_.join(5000))
    assert(!Thread.interrupted())
