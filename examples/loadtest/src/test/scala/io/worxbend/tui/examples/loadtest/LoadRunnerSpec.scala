package io.worxbend.tui.examples.loadtest

import io.worxbend.tui.core.Size
import io.worxbend.tui.runtime.{Async, Cancelable, EventOutcome, TerminalRunner}
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, RejectedExecutionException, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/** The engine on its own, driven from a bare runner's render thread so `start`'s continuation has a loop to land on. */
final class LoadRunnerSpec extends AnyFunSuite:

  /** Answers every request after `latency`, never failing. */
  private final class SlowTarget(latency: FiniteDuration) extends Target:
    def fire(): Either[String, FiniteDuration] =
      Thread.sleep(latency.toMillis)
      Right(latency)
    def describe: String                       = "slow://test"

  test("a run longer than the settle timeout still sends every request before it reports Completed"):
    val runner  = LoadRunner(SlowTarget(5.millis), settleTimeout = 20.millis)
    val outcome = AtomicReference[Option[RunOutcome]](None)
    val samples = AtomicReference(Vector.empty[Sample])
    Pilot.using(Size(10, 2))(backend =>
      TerminalRunner(backend).run(
        _ => runner.start(Plan(requests = 40, concurrency = 2))(result => outcome.set(Some(result))),
        (_, _) => EventOutcome.Ignored,
        _ => samples.updateAndGet(_ ++ runner.drain()),
      )
    ) { pilot =>
      pilot.waitUntil("the run to report its outcome")(outcome.get().nonEmpty)
      pilot.waitUntil("every sample to be drained")(
        pilot.readOnRenderThread(samples.updateAndGet(_ ++ runner.drain())).size >= 40
      )
      assert(outcome.get().contains(RunOutcome.Completed))
      assert(samples.get().size == 40)
    }

  test("a rejected start leaves the active run and its cancellation handle untouched"):
    val firstStarted = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val gated        = AtomicBoolean(false)
    val target       = new Target:
      def fire(): Either[String, FiniteDuration] =
        if gated.compareAndSet(false, true) then
          firstStarted.countDown()
          val _ = releaseFirst.await(5, TimeUnit.SECONDS)
        else Thread.sleep(1)
        Right(1.millis)
      def describe: String                       = "gated://test"

    val runner   = LoadRunner(target, settleTimeout = 1.second)
    val outcome1 = AtomicReference[Option[RunOutcome]](None)
    val outcome2 = AtomicReference[Option[RunOutcome]](None)
    val samples  = AtomicReference(Vector.empty[Sample])
    try
      Pilot.using(Size(10, 2))(backend =>
        TerminalRunner(backend).run(
          _ => runner.start(Plan(requests = 500, concurrency = 1))(result => outcome1.set(Some(result))),
          (_, _) => EventOutcome.Ignored,
          _ => samples.updateAndGet(_ ++ runner.drain()),
        )
      ) { pilot =>
        assert(firstStarted.await(5, TimeUnit.SECONDS))
        pilot.readOnRenderThread {
          val timers = ArrayBuffer.empty[Cancelable]
          try
            var full = false
            while !full && timers.size < 2048 do
              try timers += Async.after(1.hour)(())
              catch case _: RejectedExecutionException => full = true
            assert(full, "expected render callback capacity to be exhausted")
            val _    = intercept[RejectedExecutionException](
              runner.start(Plan(requests = 10, concurrency = 1))(result => outcome2.set(Some(result)))
            )
          finally timers.foreach(_.cancel())
        }

        assert(outcome1.get().isEmpty)
        assert(outcome2.get().isEmpty)
        releaseFirst.countDown()

        pilot.waitUntil("the active run to continue producing samples")(
          pilot.readOnRenderThread(samples.updateAndGet(_ ++ runner.drain())).size >= 5
        )
        pilot.readOnRenderThread(runner.stop())
        pilot.waitUntil("the active run to stop after runner.stop()")(outcome1.get().nonEmpty)
        assert(outcome1.get().contains(RunOutcome.Stopped))
        assert(outcome2.get().isEmpty)
      }
    finally releaseFirst.countDown()
