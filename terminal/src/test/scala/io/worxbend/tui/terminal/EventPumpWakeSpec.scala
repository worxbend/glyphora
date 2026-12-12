package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, KeyModifiers, Position, Size}

import org.scalatest.funsuite.AnyFunSuite

import io.worxbend.tui.terminal.ScriptedInput.{Esc, NothingAvailable, csi, interrupting}

import java.io.InterruptedIOException
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scala.concurrent.duration.{Duration, DurationInt}
import scala.util.chaining.scalaUtilChainingOps

/** The production boundary for a wake that lands inside a sequence: [[EventPump.poll]] turns the interrupt into
  * `Right(None)`, and the decoder underneath it must have kept the consumed prefix for the next poll.
  */
final class EventPumpWakeSpec extends AnyFunSuite:

  /** A reader whose second read — the wait for the byte after `ESC` — is cut short by a wake. */
  private def escThenWake(): InputDecoder = interrupting(Vector(Esc), List(1), NothingAvailable).decoder

  test("a wake landing after ESC answers one poll with nothing and the next with the Escape key"):
    // the Escape used to be lost at this boundary: the first poll answered `Right(None)` and the `ESC` went with it
    val pump = EventPump(escThenWake())
    assert(pump.poll(100.millis) == Right(None))
    assert(pump.poll(100.millis) == Right(Some(Event.Key(KeyEvent(KeyCode.Escape, KeyModifiers.None)))))

  test("ESC, wake, x reaches the runner as Alt+x"):
    val input = interrupting(Vector(Esc, 'x'.toInt), List(1), NothingAvailable).decoder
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

  test("pause interrupts an active mid-sequence reply read and preserves the partial sequence"):
    val inEscape = CountDownLatch(1)
    val release  = CountDownLatch(1)
    var step     = 0
    val pump     = EventPump(
      InputDecoder { _ =>
        step += 1
        if step == 1 then Esc
        else if step == 2 then
          inEscape.countDown()
          try
            val _ = release.await(5, TimeUnit.SECONDS)
          catch case _: InterruptedException => throw new java.io.InterruptedIOException("pause")
          NothingAvailable
        else if step == 3 then 'x'.toInt
        else NothingAvailable
      }
    )
    val reply    = AtomicReference[Option[io.worxbend.tui.core.Position]](None)
    val reader   = Thread(() => reply.set(pump.readCursorReport(Duration.Inf)), "reply-pause-reader")
    reader.start()
    try
      assert(inEscape.await(5, TimeUnit.SECONDS))
      pump.pause()
      reader.join(5000)
      assert(!reader.isAlive)
      assert(reply.get().isEmpty)
      pump.resume()
      assert(pump.poll(100.millis) == Right(None))
      assert(pump.poll(100.millis) == Right(Some(Event.Key(KeyEvent(KeyCode.Char('x'), KeyModifiers.Alt)))))
    finally
      release.countDown()
      reader.interrupt()
      reader.join(5000)

  private def verifyWakeDuringReply[A](replyBytes: Seq[Int], expected: A)(read: EventPump => A): Unit =
    val inQuery        = CountDownLatch(1)
    val release        = CountDownLatch(1)
    val replyDone      = CountDownLatch(1)
    val postReplyReads = AtomicInteger(0)
    var index          = 0
    val pump           = EventPump(
      InputDecoder { _ =>
        if replyDone.getCount == 0 then
          val _ = postReplyReads.incrementAndGet()
          NothingAvailable
        else if index == 0 then
          inQuery.countDown()
          try
            val _ = release.await(5, TimeUnit.SECONDS)
          catch case _: InterruptedException => throw InterruptedIOException("unexpected wake interrupt")
          index = 1
          replyBytes.head
        else if index < replyBytes.length then
          val next = replyBytes(index)
          index += 1
          next
        else NothingAvailable
      }
    )
    val reply          = AtomicReference[Option[A]](None)
    val reader         = Thread(() => reply.set(Some(read(pump))), "reply-wake-reader")
    reader.start()
    try
      assert(inQuery.await(5, TimeUnit.SECONDS))
      pump.wake()
      release.countDown()
      reader.join(5000)
      assert(!reader.isAlive)
      replyDone.countDown()
      assert(reply.get().contains(expected))
      assert(pump.poll(5.seconds) == Right(None))
      assert(postReplyReads.get() == 0)
    finally
      release.countDown()
      reader.interrupt()
      reader.join(5000)

  test("a non-pause wake does not abort an active readTextAreaSize and still wakes the next poll"):
    verifyWakeDuringReply(csi("4;480;800t"), Some(Size(800, 480)))(_.readTextAreaSize(5.seconds))

  test("a non-pause wake does not abort an active readCursorReport and still wakes the next poll"):
    verifyWakeDuringReply(csi("12;40R"), Some(Position(39, 11)))(_.readCursorReport(5.seconds))
