package io.worxbend.tui.examples.loadtest

import io.worxbend.tui.core.Size
import io.worxbend.tui.runtime.{EventOutcome, TerminalRunner}
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicReference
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
