package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Rect}

import org.scalatest.funsuite.AnyFunSuite

final class ImageSpec extends AnyFunSuite:

  private val red: Color.Rgb  = Color.Rgb(255, 0, 0)
  private val blue: Color.Rgb = Color.Rgb(0, 0, 255)

  test("each cell packs two vertical pixels as fg/bg of a half block"):
    val image  = Image(Vector(Vector(red), Vector(blue)))
    val buffer = Buffer(Rect(0, 0, 1, 1))
    image.render(buffer.area, buffer)
    val cell   = buffer.get(0, 0)
    assert(cell.symbol == "▀")
    assert(cell.style.fg.contains(red))
    assert(cell.style.bg.contains(blue))

  test("nearest-neighbor sampling scales the image to the area"):
    val image  = Image(Vector.fill(4)(Vector.fill(4)(red)))
    val buffer = Buffer(Rect(0, 0, 2, 1))
    image.render(buffer.area, buffer)
    assert((0 until 2).forall(x => buffer.get(x, 0).style.fg.contains(red)))

  test("sampling a source wider than Int can scale by does not overflow the column index"):
    // 600 columns times 5 000 000 source pixels is past Int.MaxValue; the last column samples pixel 4 991 666
    val green  = Color.Rgb(0, 255, 0): Color.Rgb
    val image  = Image(Vector(Vector.fill(4_990_000)(red) ++ Vector.fill(10_000)(green)))
    val buffer = Buffer(Rect(0, 0, 600, 1))
    image.render(buffer.area, buffer)
    assert(buffer.get(599, 0).style.fg.contains(green))

  test("sampling a source taller than Int can scale by does not overflow the row index"):
    val green  = Color.Rgb(0, 255, 0): Color.Rgb
    val image  = Image(Vector.fill(4_990_000)(Vector(red)) ++ Vector.fill(10_000)(Vector(green)))
    val buffer = Buffer(Rect(0, 0, 1, 300))
    image.render(buffer.area, buffer)
    assert(buffer.get(0, 299).style.bg.contains(green))

  test("rendering into a clipped rect with height near Int.MaxValue does not overflow targetRows"):
    val image  = Image(Vector(Vector(red), Vector(blue)))
    val buffer = Buffer(Rect(0, 0, 1, 2))
    image.render(Rect(0, 0, 1, Int.MaxValue), buffer)
    assert(buffer.get(0, 0).style.fg.contains(red))
    assert(buffer.get(0, 1).style.fg.contains(red))

  test("fromFile decodes a generated png"):
    val file  = java.nio.file.Files.createTempFile("glyphora", ".png")
    val awt   = java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
    awt.setRGB(0, 0, 0xff0000)
    awt.setRGB(1, 1, 0x0000ff)
    javax.imageio.ImageIO.write(awt, "png", file.toFile)
    val image = ImageIoLoader.imageFromFile(file)
    assert(image.exists(_.pixels(0)(0) == red))
    assert(image.exists(_.pixels(1)(1) == blue))

  test("fromFile reports unreadable files as Left"):
    assert(ImageIoLoader.imageFromFile(java.nio.file.Path.of("/no/such/file.png")).isLeft)
