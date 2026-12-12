package io.worxbend.tui.runtime

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

/** Covers the [[NonInteractivePolicy]] field of [[RunnerConfig]]: the default is the pre-0.20 behaviour, the builder
  * round-trips, and the field takes part in equality, hashing and `toString` like every other one. Kept apart from
  * `RunnerConfigSpec` so the suite that enumerates every field is edited in one place when a field is added.
  */
final class NonInteractivePolicySpec extends AnyFunSuite:

  test("the default policy is Fail — a TTY-less process still fails to start"):
    assert(RunnerConfig.Default.nonInteractive == NonInteractivePolicy.Fail)
    assert(RunnerConfig().nonInteractive == NonInteractivePolicy.Fail)

  test("withNonInteractive round-trips and leaves every other field alone"):
    val config = RunnerConfig.Default.withTickRate(100.millis).withNonInteractive(NonInteractivePolicy.PrintFinalFrame)
    assert(config.nonInteractive == NonInteractivePolicy.PrintFinalFrame)
    assert(config.tickRate.contains(100.millis))
    assert(config == RunnerConfig(tickRate = Some(100.millis), nonInteractive = NonInteractivePolicy.PrintFinalFrame))

  test("the policy takes part in equality, hashing and toString"):
    val plain = RunnerConfig.Default.withNonInteractive(NonInteractivePolicy.Plain)
    assert(plain != RunnerConfig.Default)
    assert(plain.hashCode != RunnerConfig.Default.hashCode)
    assert(plain.toString == "RunnerConfig(nonInteractive=Plain)")
    assert(RunnerConfig.Default.toString == "RunnerConfig.Default")

  test("Fail.awaitIdle stays Fail and reports no idle timeout"):
    assert(NonInteractivePolicy.Fail.awaitIdle(1.second) == NonInteractivePolicy.Fail)
    assert(NonInteractivePolicy.Fail.idleTimeout.isEmpty)

  test("nested AwaitingIdle flattens to a single wrapper around the underlying printing policy"):
    val chained = NonInteractivePolicy.PrintFinalFrame.awaitIdle(1.second).awaitIdle(2.seconds)
    assert(chained == NonInteractivePolicy.AwaitingIdle(NonInteractivePolicy.PrintFinalFrame, 2.seconds))
    assert(chained.output == NonInteractivePolicy.PrintFinalFrame)
    assert(chained.idleTimeout.contains(2.seconds))

    val nested = NonInteractivePolicy.AwaitingIdle(
      NonInteractivePolicy.AwaitingIdle(NonInteractivePolicy.Plain, 1.second),
      2.seconds,
    )
    assert(nested.awaitIdle(3.seconds) == NonInteractivePolicy.AwaitingIdle(NonInteractivePolicy.Plain, 3.seconds))
    assert(nested.output == NonInteractivePolicy.Plain)
    assert(nested.idleTimeout.contains(2.seconds))

  test("directly constructed AwaitingIdle(Fail, _) normalizes back to Fail semantics"):
    val wrappedFail = NonInteractivePolicy.AwaitingIdle(NonInteractivePolicy.Fail, 1.second)
    assert(wrappedFail.output == NonInteractivePolicy.Fail)
    assert(wrappedFail.idleTimeout.isEmpty)
    assert(wrappedFail.awaitIdle(2.seconds) == NonInteractivePolicy.Fail)

    val nestedFail = NonInteractivePolicy.AwaitingIdle(wrappedFail, 2.seconds)
    assert(nestedFail.output == NonInteractivePolicy.Fail)
    assert(nestedFail.idleTimeout.isEmpty)
    assert(nestedFail.awaitIdle(3.seconds) == NonInteractivePolicy.Fail)
