package io.worxbend.tui.testsupport

import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import scala.util.Using

/** The one thing worth asserting about a benchmark harness: that it actually runs what it claims to time. A harness
  * that quietly stopped calling the body would print excellent numbers forever.
  */
final class BenchSpec extends AnyFunSuite:

  test("the body runs once per iteration, for every warmup and every sample"):
    var calls = 0
    val _     = Bench.measure("counted", iterations = 5, warmups = 2, samples = 3)(() => calls += 1)
    assert(calls == 5 * (2 + 3))

  test("a benchmark reports a positive rate and a positive cost"):
    val before = Bench.consumed
    val result = Bench.measure("busy", iterations = 10, warmups = 1, samples = 3) { () =>
      val start = System.nanoTime()
      while System.nanoTime() - start <= 0L do ()
      Bench.consume(1L)
    }
    assert(result.name == "busy")
    assert(result.nanosPerOp > 0.0)
    assert(result.opsPerSecond > 0.0)
    assert(result.opsPerSecond.isFinite)
    assert(Bench.consumed - before == 10L * (1 + 3))

  test("a zero-work benchmark preserves non-negative cost and consistent rate"):
    val result = Bench.measure("noop", iterations = 1, warmups = 1, samples = 3)(() => ())
    assert(result.name == "noop")
    assert(result.nanosPerOp >= 0.0)
    if result.nanosPerOp == 0.0 then assert(result.opsPerSecond == Double.PositiveInfinity)
    else assert(result.opsPerSecond > 0.0 && result.opsPerSecond.isFinite)

  test("report formats a fixed-width table using root decimal formatting"):
    val buffer = ByteArrayOutputStream()
    Using.resource(PrintStream(buffer, true, StandardCharsets.UTF_8)) { stream =>
      Console.withOut(stream) {
        Bench.report(
          "Sample run",
          Seq(
            Bench.Result("fast", Double.PositiveInfinity, 0.0),
            Bench.Result("longer-name", 810044.55, 1234.5),
          ),
        )
        Bench.report("Empty", Seq.empty)
      }
    }
    val lines  = buffer.toString(StandardCharsets.UTF_8).linesIterator.toVector
    assert(lines.length == 6)
    assert(lines(0) == "Sample run")
    assert(lines(1) == "name                ns/op           ops/s")
    assert(lines(2) == "fast                  0.0        Infinity")
    assert(lines(3) == "longer-name        1234.5          810045")
    assert(lines(4) == "Empty")
    assert(lines(5) == "name         ns/op           ops/s")

  test("zero iterations or zero samples is rejected rather than measured"):
    assertThrows[IllegalArgumentException](Bench.measure("none", iterations = 0)(() => ()))
    assertThrows[IllegalArgumentException](Bench.measure("none", iterations = 1, samples = 0)(() => ()))
