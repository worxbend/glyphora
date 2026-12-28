package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Color, GlyphSupport, Rect, RgbaImage, Style}

import org.scalatest.funsuite.AnyFunSuite

final class SubCellBlitterSpec extends AnyFunSuite:

  private val red: Color.Rgb   = Color.Rgb(255, 0, 0)
  private val green: Color.Rgb = Color.Rgb(0, 255, 0)
  private val blue: Color.Rgb  = Color.Rgb(0, 0, 255)
  private val black: Color.Rgb = Color.Rgb(0, 0, 0)
  private val white: Color.Rgb = Color.Rgb(255, 255, 255)

  private def argb(a: Int, color: Color.Rgb): Int =
    (a << 24) | (color.r << 16) | (color.g << 8) | color.b

  private def codePointOf(symbol: String): Int = symbol.codePointAt(0)

  private def renderSingle(
      image: RgbaImage,
      blitter: ImageBlitter,
      support: GlyphSupport = GlyphSupport.Full,
  ): Cell =
    val buffer = Buffer(Rect(0, 0, 1, 1))
    SubCellBlitter.render(image, buffer.area, buffer, blitter, support)
    buffer.get(0, 0)

  test("HalfBlock packs two vertical pixels as upper fg and lower bg"):
    val img  = RgbaImage.tabulate(1, 2)((_, y) => argb(255, if y == 0 then red else blue))
    val cell = renderSingle(img, ImageBlitter.HalfBlock)
    assert(cell.symbol == "▀")
    assert(cell.style.fg.contains(red))
    assert(cell.style.bg.contains(blue))

  test("HalfBlock respects alpha < 128 on either half independently"):
    val upperOnly = RgbaImage.tabulate(1, 2)((_, y) => if y == 0 then argb(255, red) else argb(127, blue))
    val upperCell = renderSingle(upperOnly, ImageBlitter.HalfBlock)
    assert(upperCell.symbol == "▀")
    assert(upperCell.style.fg.contains(red))
    assert(upperCell.style.bg.isEmpty)

    val lowerOnly = RgbaImage.tabulate(1, 2)((_, y) => if y == 0 then argb(0, red) else argb(128, blue))
    val lowerCell = renderSingle(lowerOnly, ImageBlitter.HalfBlock)
    assert(lowerCell.symbol == "▄")
    assert(lowerCell.style.fg.contains(blue))
    assert(lowerCell.style.bg.isEmpty)

  test("all-transparent tile leaves the underlying buffer cell untouched"):
    val sentinel = Cell("Z", Style(fg = Some(green)))
    val img      = RgbaImage.tabulate(2, 4)((_, _) => argb(127, red))
    ImageBlitter.values.foreach { blitter =>
      GlyphSupport.values.foreach { support =>
        val buffer = Buffer(Rect(0, 0, 1, 1))
        buffer.set(0, 0, sentinel)
        SubCellBlitter.render(img, buffer.area, buffer, blitter, support)
        assert(buffer.get(0, 0) == sentinel, s"$blitter under $support modified transparent cell")
      }
    }

  test("uniform opaque tile emits a space with bg color for Quadrant, Sextant, Octant, and Auto"):
    val img = RgbaImage.tabulate(2, 4)((_, _) => argb(255, green))
    Seq(ImageBlitter.Auto, ImageBlitter.Quadrant, ImageBlitter.Sextant, ImageBlitter.Octant).foreach { blitter =>
      val cell = renderSingle(img, blitter)
      assert(cell.symbol == " ", s"$blitter emitted '${cell.symbol}'")
      assert(cell.style.bg.contains(green), s"$blitter bg was ${cell.style.bg}")
      assert(cell.style.fg.isEmpty)
    }

  test("Quadrant renders 2x2 checkerboard with exact glyph and exact colors"):
    val img  = RgbaImage.tabulate(2, 2)((x, y) => argb(255, if (x + y) % 2 == 0 then red else blue))
    val cell = renderSingle(img, ImageBlitter.Quadrant)
    // mask bits: top-left (1) and bottom-right (8) -> 9 -> ▚
    assert(cell.symbol == "▚")
    assert(cell.style.fg.contains(red))
    assert(cell.style.bg.contains(blue))

  test("Sextant renders 2x3 checkerboard with exact SubCell glyph and exact colors"):
    val img  = RgbaImage.tabulate(2, 3)((x, y) => argb(255, if (x + y) % 2 == 0 then black else white))
    val cell = renderSingle(img, ImageBlitter.Sextant)
    // white bits: (1,0)=2, (0,1)=4, (1,2)=32 -> mask 38
    assert(cell.symbol == SubCell.glyphFor(CanvasResolution.Sextant, 38, " "))
    assert(cell.style.fg.contains(white))
    assert(cell.style.bg.contains(black))

  test("Octant renders 2x4 checkerboard with exact SubCell glyph and exact colors"):
    val img  = RgbaImage.tabulate(2, 4)((x, y) => argb(255, if (x + y) % 2 == 0 then black else white))
    val cell = renderSingle(img, ImageBlitter.Octant)
    // white bits: (1,0)=2, (0,1)=4, (1,2)=32, (0,3)=64 -> mask 102
    assert(cell.symbol == SubCell.glyphFor(CanvasResolution.Octant, 102, " "))
    assert(cell.style.fg.contains(white))
    assert(cell.style.bg.contains(black))

  test("Auto resolves to Sextant under GlyphSupport.Full"):
    val img     = RgbaImage.tabulate(2, 3)((x, y) => argb(255, if y == 0 then red else if x == 0 then green else blue))
    val auto    = renderSingle(img, ImageBlitter.Auto, GlyphSupport.Full)
    val sextant = renderSingle(img, ImageBlitter.Sextant, GlyphSupport.Full)
    assert(auto == sextant)

  test("partial transparency on Quadrant, Sextant, Octant draws opaque mask with transparent bg"):
    val quadImg  = RgbaImage.tabulate(2, 2)((x, y) => if x == 0 && y == 0 then argb(255, red) else argb(0, blue))
    val quadCell = renderSingle(quadImg, ImageBlitter.Quadrant)
    assert(quadCell.symbol == "▘")
    assert(quadCell.style.fg.contains(red))
    assert(quadCell.style.bg.isEmpty)

    val sexImg  = RgbaImage.tabulate(2, 3)((x, _) => if x == 0 then argb(255, green) else argb(10, red))
    val sexCell = renderSingle(sexImg, ImageBlitter.Sextant)
    assert(sexCell.symbol == "▌")
    assert(sexCell.style.fg.contains(green))
    assert(sexCell.style.bg.isEmpty)

    val octImg  = RgbaImage.tabulate(2, 4)((_, y) => if y < 2 then argb(200, blue) else argb(50, white))
    val octCell = renderSingle(octImg, ImageBlitter.Octant)
    assert(octCell.symbol == "▀")
    assert(octCell.style.fg.contains(blue))
    assert(octCell.style.bg.isEmpty)

  test("gradient tile splits along widest channel and averages both partitions"):
    val values = Vector(0, 80, 180, 250)
    val img    = RgbaImage.tabulate(2, 2) { (x, y) =>
      val v = values(y * 2 + x)
      argb(255, Color.Rgb(v, v, v))
    }
    val cell   = renderSingle(img, ImageBlitter.Quadrant)
    // mean = 510 / 4 = 127.5 -> bg: (0, 80) avg 40; fg: (180, 250) avg 215; mask: bottom row (4 | 8 = 12) -> ▄
    assert(cell.symbol == "▄")
    assert(cell.style.bg.contains(Color.Rgb(40, 40, 40)))
    assert(cell.style.fg.contains(Color.Rgb(215, 215, 215)))

  test("GlyphSupport.Ascii degrades every blitter mode to pure ASCII density glyphs"):
    val img = RgbaImage.tabulate(4, 8) { (x, y) =>
      val v = ((x * 63 + y * 27) % 256)
      argb(255, Color.Rgb(v, v, v))
    }
    ImageBlitter.values.foreach { blitter =>
      val buffer = Buffer(Rect(0, 0, 2, 2))
      SubCellBlitter.render(img, buffer.area, buffer, blitter, GlyphSupport.Ascii)
      buffer.area.foreachPosition { (x, y) =>
        val cp = codePointOf(buffer.get(x, y).symbol)
        assert(cp >= 0x20 && cp <= 0x7e, s"$blitter emitted non-ASCII code point U+${cp.toHexString}")
      }
    }

  test("Ascii ramp orders dark pixels below bright pixels"):
    val dark = renderSingle(RgbaImage.tabulate(1, 2)((_, _) => argb(255, black)), ImageBlitter.Auto, GlyphSupport.Ascii)
    val bright =
      renderSingle(RgbaImage.tabulate(1, 2)((_, _) => argb(255, white)), ImageBlitter.Auto, GlyphSupport.Ascii)
    assert(dark.symbol == " ")
    assert(bright.symbol == "@")

  test("GlyphSupport.BoxDrawing degrades Sextant, Octant, and Auto to Quadrant and keeps HalfBlock"):
    val img  = RgbaImage.tabulate(2, 4)((x, y) => argb(255, if (x + y) % 2 == 0 then black else white))
    Seq(ImageBlitter.Auto, ImageBlitter.Sextant, ImageBlitter.Octant).foreach { blitter =>
      val actual   = renderSingle(img, blitter, GlyphSupport.BoxDrawing)
      val expected = renderSingle(img, ImageBlitter.Quadrant, GlyphSupport.BoxDrawing)
      assert(actual == expected, s"$blitter under BoxDrawing did not degrade to Quadrant")
      val cp       = codePointOf(actual.symbol)
      assert(cp <= 0x259f, s"$blitter emitted code point U+${cp.toHexString} past BoxDrawing/Quadrant range")
    }
    val half = renderSingle(img, ImageBlitter.HalfBlock, GlyphSupport.BoxDrawing)
    assert(half.symbol == "▀")

  test("empty, zero-dimension, and off-buffer rects are safe no-ops"):
    val img    = RgbaImage.tabulate(2, 3)((x, _) => argb(255, if x == 0 then red else blue))
    val buffer = Buffer(Rect(10, 10, 4, 4))
    val mark   = Cell("X", Style.Default)
    buffer.area.foreachPosition((x, y) => buffer.set(x, y, mark))
    Seq(Rect(10, 10, 0, 0), Rect(10, 10, 4, 0), Rect(10, 10, 0, 4), Rect(0, 0, 5, 5)).foreach { rect =>
      ImageBlitter.values.foreach { blitter =>
        SubCellBlitter.render(img, rect, buffer, blitter)
      }
    }
    buffer.area.foreachPosition((x, y) => assert(buffer.get(x, y) == mark))

  test("tiny 1x1 area and huge clipped rects do not overflow under Octant"):
    val img  = RgbaImage.tabulate(2, 4)((x, y) => argb(255, if (x + y) % 2 == 0 then red else green))
    val tiny = Buffer(Rect(0, 0, 1, 1))
    SubCellBlitter.render(img, tiny.area, tiny, ImageBlitter.Octant)
    assert(tiny.get(0, 0).symbol.nonEmpty)

    val clipped = Buffer(Rect(-10, -10, 3, 2))
    SubCellBlitter.render(
      img,
      Rect(Int.MinValue, Int.MinValue, Int.MaxValue, Int.MaxValue),
      clipped,
      ImageBlitter.Octant,
    )
    clipped.area.foreachPosition((x, y) =>
      assert(clipped.get(x, y).style.bg.isDefined || clipped.get(x, y).style.fg.isDefined)
    )

  test("Image widget uses its configured ImageBlitter"):
    val pixels = Vector(Vector(red, blue), Vector(blue, red))
    val buffer = Buffer(Rect(0, 0, 1, 1))
    Image(pixels, ImageBlitter.Quadrant).render(buffer.area, buffer)
    assert(buffer.get(0, 0).symbol == "▚")
    assert(buffer.get(0, 0).style.fg.contains(red))
    assert(buffer.get(0, 0).style.bg.contains(blue))

  test("PixelImage uses PixelImageOptions.blitter for its non-graphics fallback"):
    val img    = RgbaImage.tabulate(2, 3)((x, y) => argb(255, if (x + y) % 2 == 0 then black else white))
    val buffer = Buffer(Rect(0, 0, 1, 1))
    PixelImage(img, PixelImageOptions(fit = ImageFit.Stretch, blitter = ImageBlitter.Sextant))
      .renderFallback(buffer.area, buffer)
    assert(buffer.get(0, 0).symbol == SubCell.glyphFor(CanvasResolution.Sextant, 38, " "))
    assert(buffer.get(0, 0).style.fg.contains(white))
    assert(buffer.get(0, 0).style.bg.contains(black))

  test("renderFitted respects ImageFit.Contain and centers with cellAspect"):
    val img    = RgbaImage.tabulate(4, 4)((_, _) => argb(255, red))
    val buffer = Buffer(Rect(0, 0, 10, 2))
    val mark   = Cell(".", Style.Default)
    buffer.area.foreachPosition((x, y) => buffer.set(x, y, mark))
    SubCellBlitter.renderFitted(img, buffer.area, buffer, PixelImageOptions(blitter = ImageBlitter.Sextant))
    assert(buffer.get(2, 0) == mark)
    assert(buffer.get(3, 0) == Cell(" ", Style(bg = Some(red))))
    assert(buffer.get(6, 1) == Cell(" ", Style(bg = Some(red))))
    assert(buffer.get(7, 1) == mark)

  test("direct rgbaBytes sampling preserves exact row-major stride on non-square images"):
    // 3x2 image with distinct RGB per pixel so any swapped x/y or bad stride fails immediately.
    val img    = RgbaImage.tabulate(3, 2) { (x, y) =>
      val c: Color.Rgb = Color.Rgb(x * 80 + 10, y * 150 + 20, (x + y * 3) * 40 + 5)
      argb(255, c)
    }
    val buffer = Buffer(Rect(0, 0, 3, 1))
    SubCellBlitter.render(img, buffer.area, buffer, ImageBlitter.HalfBlock)
    (0 until 3).foreach { x =>
      val cell = buffer.get(x, 0)
      assert(cell.symbol == "▀")
      assert(cell.style.fg.contains(img.color(x, 0)), s"column $x upper fg mismatch")
      assert(cell.style.bg.contains(img.color(x, 1)), s"column $x lower bg mismatch")
    }

  test("direct rgbaBytes sampling blends alpha against clamped background identically"):
    val alphas        = Vector(0, 1, 127, 128, 254, 255)
    val img           = RgbaImage.tabulate(alphas.size, 2) { (x, y) =>
      val color: Color.Rgb = if y == 0 then Color.Rgb(200, 100, 50) else Color.Rgb(20, 180, 240)
      argb(alphas(x), color)
    }
    val bg: Color.Rgb = Color.Rgb(-10, 40, 300) // exercises channel clamping to (0, 40, 255)
    val cbr           = 0
    val cbg           = 40
    val cbb           = 255

    def blend(channel: Int, under: Int, alpha: Int): Int =
      (channel * alpha + under * (255 - alpha) + 127) / 255

    val buffer = Buffer(Rect(0, 0, alphas.size, 1))
    SubCellBlitter.renderFitted(
      img,
      buffer.area,
      buffer,
      PixelImageOptions(fit = ImageFit.Stretch, background = bg, blitter = ImageBlitter.HalfBlock),
    )
    alphas.indices.foreach { x =>
      val a        = alphas(x)
      val upper    = img.color(x, 0)
      val lower    = img.color(x, 1)
      val expected = Cell(
        "▀",
        Style(
          fg = Some(Color.Rgb(blend(upper.r, cbr, a), blend(upper.g, cbg, a), blend(upper.b, cbb, a))),
          bg = Some(Color.Rgb(blend(lower.r, cbr, a), blend(lower.g, cbg, a), blend(lower.b, cbb, a))),
        ),
      )
      assert(buffer.get(x, 0) == expected, s"alpha=$a blend mismatch at x=$x")
    }
