package io.worxbend.tui.core

import java.util.Locale

import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite

/** The clock readout shared by the progress widgets and the runtime's stopwatch and timer. */
final class DurationTextSpec extends AnyFunSuite:

  test("a sub-second remainder is truncated, never rounded up"):
    assert(DurationText.clock(59999.millis) == "00:59")

  test("the last second under an hour reads as mm:ss"):
    assert(DurationText.clock(3599.seconds) == "59:59")

  test("one hour switches to h:mm:ss"):
    assert(DurationText.clock(3600.seconds) == "1:00:00")

  test("hours are not capped at two digits"):
    assert(DurationText.clock(100.hours) == "100:00:00")

  test("a negative duration reads as zero"):
    assert(DurationText.clock((-1).nanos) == "00:00")

  test("the readout uses ASCII digits whatever the default format locale"):
    val original = Locale.getDefault(Locale.Category.FORMAT)
    try
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-SA-u-nu-arab"))
      assert(DurationText.clock(75.seconds) == "01:15")
    finally Locale.setDefault(Locale.Category.FORMAT, original)
