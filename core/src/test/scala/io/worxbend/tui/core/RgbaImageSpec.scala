package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

final class RgbaImageSpec extends AnyFunSuite:

  test("fromColors clamps an out-of-range Rgb and keeps an in-range pixel byte-identical"):
    // `Color.Rgb` is unchecked. Masking with `& 0xff` turned 256 into 0 and -1 into 255, then reported success.
    val clipped = RgbaImage.fromColors(Seq(Seq(Color.Rgb(256, -1, 10)))).toOption.get
    assert(clipped.color(0, 0) == Color.Rgb(255, 0, 10))
    assert(clipped.alpha(0, 0) == 255)

    val intact = RgbaImage.fromColors(Seq(Seq(Color.Rgb(1, 2, 3)))).toOption.get
    assert(intact.color(0, 0) == Color.Rgb(1, 2, 3))
    assert(intact.copyRgbaBytes.toSeq == Seq(1, 2, 3, 255.toByte))

  test("tabulate rejects a size whose byte count overflows an Int, naming the size"):
    val error = intercept[IllegalArgumentException](RgbaImage.tabulate(40000, 40000)((_, _) => 0))
    assert(error.getMessage.contains("40000x40000"))
