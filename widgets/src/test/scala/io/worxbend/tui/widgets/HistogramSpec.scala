package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Direction, Rect, Style}
import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class HistogramSpec extends AnyFunSuite:

  test("fromValues returns empty for empty input, non-positive bucketCount, or only non-finite values"):
    assert(Histogram.fromValues(Seq.empty).isEmpty)
    assert(Histogram.fromValues(Seq(1.0, 2.0), bucketCount = 0).isEmpty)
    assert(Histogram.fromValues(Seq(1.0, 2.0), bucketCount = -3).isEmpty)
    assert(Histogram.fromValues(Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity)).isEmpty)

  test("fromValues collapses constant finite values into a single bucket"):
    val buckets = Histogram.fromValues(Seq(5.0, 5.0, 5.0, Double.NaN), bucketCount = 4)
    assert(buckets == Seq(HistogramBucket(5.0, 5.0, 3L)))
    assert(buckets.head.label == "5-5")

  test("fromValues bins values evenly and ignores NaN and infinities"):
    val buckets = Histogram.fromValues(
      Seq(0.0, 1.0, 2.0, 9.0, 10.0, Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity),
      bucketCount = 2,
    )
    assert(buckets.size == 2)
    assert(buckets.head.count == 3L)
    assert(buckets(1).count == 2L)
    assert(buckets.head.lower == 0.0)
    assert(buckets.head.upper == 5.0)
    assert(buckets(1).lower == 5.0)
    assert(buckets(1).upper == 10.0)

  test("fromValues handles extreme ranges whose max - min overflows Double"):
    val buckets = Histogram.fromValues(Seq(-1e308, 0.0, 1e308), bucketCount = 4)
    assert(buckets.size == 4)
    assert(buckets.map(_.count).sum == 3L)
    assert(buckets.head.count == 1L)
    assert(buckets.last.count == 1L)

  test("renders vertical histogram with labels and counts"):
    val buckets = Seq(HistogramBucket(0, 10, 2), HistogramBucket(10, 20, 6))
    val buffer  = rendered(
      Histogram(buckets, HistogramOptions(direction = Direction.Vertical, showCounts = true)),
      width = 16,
      height = 5,
    )
    val lines   = trimmedLines(buffer)
    assert(lines.nonEmpty)
    assert(lines.last.contains("0-10"))
    assert(lines.exists(_.contains("2")))

  test("renders horizontal histogram with range labels and counts"):
    val buckets = Seq(HistogramBucket(0, 5, 1), HistogramBucket(5, 10, 4))
    val buffer  = rendered(
      Histogram(buckets, HistogramOptions(direction = Direction.Horizontal, showCounts = true)),
      width = 24,
      height = 3,
    )
    val lines   = trimmedLines(buffer)
    assert(lines.size == 3)
    assert(lines.head.contains("0-5"))
    assert(lines.head.contains("1"))
    assert(lines(2).contains("5-10"))
    assert(lines(2).contains("4"))

  test("renders safely into empty or tiny areas without throwing"):
    val widget = Histogram(Histogram.fromValues(Seq(1.0, 2.0, 3.0), 3), HistogramOptions(barStyle = Style.Default.bold))
    widget.render(Rect(0, 0, 0, 0), Buffer(Rect(0, 0, 1, 1)))
    val tiny   = rendered(widget, width = 1, height = 1)
    assert(tiny.area == Rect(0, 0, 1, 1))

  test("Histogram is a case class with structural equality"):
    val buckets = Seq(HistogramBucket(0, 10, 2))
    assert(Histogram(buckets) == Histogram(buckets, HistogramOptions()))

  test("fromValues rejects bucketCount exceeding MaxBuckets"):
    val err = intercept[IllegalArgumentException] {
      val _ = Histogram.fromValues(Seq(1.0, 2.0), bucketCount = Histogram.MaxBuckets + 1)
    }
    assert(err.getMessage.contains("exceeds maximum"))

  test("handles extreme barGap values without Int overflow or negative clamping issues"):
    val buckets = Seq(HistogramBucket(0, 5, 1), HistogramBucket(5, 10, 4))
    // Negative barGap in vertical mode clamps to 0 instead of overflowing barWidth
    val negBuf  = rendered(
      Histogram(buckets, HistogramOptions(direction = Direction.Vertical, barGap = Int.MinValue)),
      width = 10,
      height = 4,
    )
    assert(negBuf.area == Rect(0, 0, 10, 4))

    // Int.MaxValue barGap in horizontal mode places only the first bar and count (row 0)
    val maxBuf = rendered(
      Histogram(buckets, HistogramOptions(direction = Direction.Horizontal, barGap = Int.MaxValue, showCounts = true)),
      width = 20,
      height = 4,
    )
    val lines  = trimmedLines(maxBuf)
    assert(lines.head.contains("1"))
    assert(!lines(1).contains("4"), lines.mkString("\n"))
