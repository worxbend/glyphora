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

  test("fromRgba refuses a non-positive size, naming it"):
    assert(RgbaImage.fromRgba(0, 1, IArray.empty[Byte]).left.exists(_.contains("0x1")))
    assert(RgbaImage.fromRgba(1, -1, IArray.empty[Byte]).left.exists(_.contains("1x-1")))

  test("fromRgba refuses a byte count that does not match the size, naming both"):
    val error = RgbaImage.fromRgba(2, 1, IArray.fill[Byte](7)(0))
    assert(error.left.exists(message => message.contains("8 bytes") && message.contains("not 7")))

  test("tabulate unpacks 0xAARRGGBB into red, green, blue, alpha byte order"):
    val image = RgbaImage.tabulate(1, 1)((_, _) => 0x80112233)
    assert(image.copyRgbaBytes.toSeq == Seq(0x11, 0x22, 0x33, 0x80).map(_.toByte))
    assert(image.alpha(0, 0) == 128)

  test("color and alpha clamp off-image coordinates to the nearest edge pixel"):
    val image = RgbaImage.tabulate(2, 2)((x, y) => 0xff000000 | (x << 16) | (y << 8) | (x + 2 * y + 1))
    assert(image.color(-5, 0) == image.color(0, 0))
    assert(image.color(9, 9) == image.color(1, 1))
    assert(image.color(1, 1) == Color.Rgb(1, 1, 4))
    assert(image.alpha(9, -9) == 255)

  test("equality needs the same size as well as the same bytes"):
    val bytes = IArray.tabulate[Byte](8)(_.toByte)
    val wide  = RgbaImage.fromRgba(2, 1, bytes).toOption.get
    val again = RgbaImage.fromRgba(2, 1, bytes).toOption.get
    val tall  = RgbaImage.fromRgba(1, 2, bytes).toOption.get
    assert(wide == again)
    assert(wide.hashCode == again.hashCode)
    assert(wide != tall)

  test("fromColors pads a ragged row with opaque black"):
    val image = RgbaImage
      .fromColors(Seq(Seq(Color.Rgb(1, 2, 3), Color.Rgb(4, 5, 6)), Seq(Color.Rgb(7, 8, 9))))
      .toOption
      .get
    assert(image.width == 2)
    assert(image.height == 2)
    assert(image.color(1, 1) == Color.Rgb(0, 0, 0))
    assert(image.alpha(1, 1) == 255)

  test("fromColors refuses an image with no pixels"):
    assert(RgbaImage.fromColors(Seq.empty).isLeft)
    assert(RgbaImage.fromColors(Seq(Seq.empty)).isLeft)

  test("fromColors reports an image too large for one array as Left, naming the size"):
    // one shared row: the sizes alone overflow the byte budget, so no pixel is ever converted
    val row   = Vector.fill[Color.Rgb](20000)(Color.Rgb(0, 0, 0))
    val error = RgbaImage.fromColors(Seq.fill(40000)(row))
    assert(error.left.exists(_.contains("20000x40000")))

  test("fromColors pads empty or shorter leading List rows to the widest row with opaque black"):
    val image = RgbaImage
      .fromColors(List(List.empty, List(Color.Rgb(10, 20, 30)), List(Color.Rgb(40, 50, 60), Color.Rgb(70, 80, 90))))
      .toOption
      .get
    assert(image.width == 2)
    assert(image.height == 3)
    assert(image.color(0, 0) == Color.Rgb(0, 0, 0) && image.alpha(0, 0) == 255)
    assert(image.color(1, 0) == Color.Rgb(0, 0, 0) && image.alpha(1, 0) == 255)
    assert(image.color(0, 1) == Color.Rgb(10, 20, 30) && image.alpha(0, 1) == 255)
    assert(image.color(1, 1) == Color.Rgb(0, 0, 0) && image.alpha(1, 1) == 255)
    assert(image.color(0, 2) == Color.Rgb(40, 50, 60) && image.alpha(0, 2) == 255)
    assert(image.color(1, 2) == Color.Rgb(70, 80, 90) && image.alpha(1, 2) == 255)
