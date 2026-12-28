package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

final class BufferCompositeSpec extends AnyFunSuite:

  private val red: Color   = Color.Rgb(200, 0, 0)
  private val blue: Color  = Color.Rgb(0, 0, 200)
  private val black: Color = Color.Rgb(0, 0, 0)

  private def buffer(width: Int, height: Int): Buffer = Buffer(Rect(0, 0, width, height))

  test("applyTint is a no-op for zero, negative, and NaN alpha"):
    val original = buffer(3, 1)
    original.setString(0, 0, "abc", Style.Default.withFg(red).withBg(blue))
    val buf      = original.snapshot
    buf.applyTint(buf.area, black, 0.0)
    buf.applyTint(buf.area, black, -0.5)
    buf.applyTint(buf.area, black, Double.NaN)
    assert(buf == original)

  test("applyTint blends explicit colors and falls back to White/Black when unset"):
    val buf = buffer(2, 1)
    buf.set(0, 0, Cell("a", Style.Default.withFg(red).withBg(blue)))
    buf.set(1, 0, Cell("b", Style.Default))
    buf.applyTint(buf.area, black, 0.5)

    val a = buf.get(0, 0)
    assert(a.symbol == "a")
    assert(a.style.fg.contains(Color.blend(black, red, 0.5)))
    assert(a.style.bg.contains(Color.blend(black, blue, 0.5)))

    val b = buf.get(1, 0)
    assert(b.symbol == "b")
    assert(b.style.fg.contains(Color.blend(black, Color.White, 0.5)))
    assert(b.style.bg.contains(Color.blend(black, Color.Black, 0.5)))

  test("applyTint clamps alpha above 1.0, clips outside area, and keeps wide continuations intact"):
    val buf = buffer(4, 1)
    buf.set(0, 0, Cell("漢", Style.Default.withFg(red).withBg(blue)))
    buf.set(2, 0, Cell("z", Style.Default.withFg(red)))
    buf.applyTint(Rect(-2, 0, 4, 3), black, 2.0)

    assert(buf.get(0, 0).symbol == "漢")
    assert(buf.get(0, 0).style.fg.contains(black))
    assert(buf.get(0, 0).style.bg.contains(black))
    assert(buf.isContinuation(1, 0))
    assert(buf.get(1, 0) == Cell.Empty)
    assert(buf.get(2, 0).style.fg.contains(red))

  test("blitComposite with opacity 0, negative, or NaN and no tint is a no-op"):
    val dst = buffer(3, 1)
    dst.setString(0, 0, "abc", Style.Default.withFg(blue))
    val src = buffer(3, 1)
    src.setString(0, 0, "XYZ", Style.Default.withFg(red).withBg(red))
    val exp = dst.snapshot

    dst.blitComposite(src, Position(0, 0), opacity = 0.0)
    dst.blitComposite(src, Position(0, 0), opacity = -0.25)
    dst.blitComposite(src, Position(0, 0), opacity = Double.NaN)
    dst.blitComposite(src, Position(0, 0), opacity = 0.0, tint = Some((black, 0.0)))
    dst.blitComposite(src, Position(0, 0), opacity = 0.0, tint = Some((black, Double.NaN)))
    assert(dst == exp)

  test("blitComposite with opacity 0 and active tint preserves glyphs and tints overlapping region"):
    val dst = buffer(4, 1)
    dst.setString(0, 0, "abcd", Style.Default.withFg(red).withBg(blue))
    val src = Buffer(Rect(1, 0, 2, 1))
    src.setString(1, 0, "XY", Style.Default.withBg(Color.Green))

    dst.blitComposite(src, src.area.position, opacity = 0.0, tint = Some((black, 0.5)))

    assert(dst.get(0, 0) == Cell("a", Style.Default.withFg(red).withBg(blue)))
    assert(dst.get(1, 0).symbol == "b")
    assert(dst.get(1, 0).style.fg.contains(Color.blend(black, red, 0.5)))
    assert(dst.get(1, 0).style.bg.contains(Color.blend(black, blue, 0.5)))
    assert(dst.get(2, 0).symbol == "c")
    assert(dst.get(3, 0) == Cell("d", Style.Default.withFg(red).withBg(blue)))

  test("blitComposite with opacity >= 1.0 and no active tint delegates to blit"):
    val dstA = buffer(4, 2)
    dstA.setString(0, 0, "aaaa", Style.Default.withBg(blue))
    val dstB = dstA.snapshot
    val src  = Buffer(Rect(1, 0, 2, 1))
    src.setString(1, 0, "XY", Style.Default.withFg(red).withBg(Color.Green))

    dstA.blit(src, Position(1, 0))
    dstB.blitComposite(src, Position(1, 0), opacity = 1.5, tint = Some((black, 0.0)))
    assert(dstA == dstB)

  test("blitComposite defaults destination to source.area.position in single-arg overload"):
    val dst = buffer(4, 1)
    dst.setString(0, 0, "abcd", Style.Default)
    val src = Buffer(Rect(2, 0, 2, 1))
    src.setString(2, 0, "XY", Style.Default.withFg(red))

    dst.blitComposite(src)
    assert(dst.get(0, 0).symbol == "a")
    assert(dst.get(1, 0).symbol == "b")
    assert(dst.get(2, 0) == Cell("X", Style.Default.withFg(red)))
    assert(dst.get(3, 0) == Cell("Y", Style.Default.withFg(red)))

  test("blitComposite blends source fg and bg over destination at opacity 0.5"):
    val dst = buffer(2, 1)
    dst.set(0, 0, Cell("b", Style.Default.withFg(Color.White).withBg(blue)))
    val src = buffer(2, 1)
    src.set(0, 0, Cell("f", Style.Default.withFg(red).withBg(Color.Rgb(0, 200, 0))))

    dst.blitComposite(src, Position(0, 0), opacity = 0.5)
    val cell = dst.get(0, 0)
    assert(cell.symbol == "f")
    assert(cell.style.fg.contains(Color.blend(red, Color.White, 0.5)))
    assert(cell.style.bg.contains(Color.blend(Color.Rgb(0, 200, 0), blue, 0.5)))

  test("blitComposite preserves underneath glyphs for unstyled blanks and applies optional tint"):
    val dst = buffer(4, 1)
    dst.setString(0, 0, "漢ab", Style.Default.withFg(red).withBg(blue))
    val src = buffer(4, 1)
    // leave (0,0), (1,0), (2,0) as unstyled Cell.Empty; put a styled blank at (3,0)
    src.set(3, 0, Cell(" ", Style.Default.withBg(Color.Rgb(0, 200, 0))))

    dst.blitComposite(src, Position(0, 0), opacity = 0.5, tint = Some((black, 0.5)))

    assert(dst.get(0, 0).symbol == "漢")
    assert(dst.get(0, 0).style.fg.contains(Color.blend(black, red, 0.5)))
    assert(dst.get(0, 0).style.bg.contains(Color.blend(black, blue, 0.5)))
    assert(dst.isContinuation(1, 0))
    assert(dst.get(1, 0) == Cell.Empty)
    assert(dst.get(2, 0).symbol == "a")
    assert(dst.get(2, 0).style.fg.contains(Color.blend(black, red, 0.5)))
    // styled blank is not unstyled, so it blends over destination and overwrites the glyph
    assert(dst.get(3, 0).symbol == " ")
    val expectedBg = Color.blend(black, Color.blend(Color.Rgb(0, 200, 0), blue, 0.5), 0.5)
    assert(dst.get(3, 0).style.bg.contains(expectedBg))

  test("blitComposite blanks wide-grapheme seams at both left and right edges identically to blit"):
    val src = buffer(2, 1)
    src.set(0, 0, Cell("漢", Style.Default.withFg(red).withBg(blue)))

    // Cut by window start: destination starts at x = -1 so only source's continuation at x = 1 lands on (0, 0)
    val leftDst = buffer(2, 1)
    leftDst.setString(0, 0, "ab", Style.Default.withBg(black))
    leftDst.blitComposite(src, Position(-1, 0), opacity = 0.5)
    assert(leftDst.get(0, 0).symbol == " ")
    assert(leftDst.get(0, 0).style.bg.contains(Color.blend(blue, black, 0.5)))
    assert(leftDst.get(1, 0).symbol == "b")

    // Cut by window end: destination places source at x = 1 so source's wide anchor at x = 0 has no right column
    val rightDst = buffer(2, 1)
    rightDst.setString(0, 0, "ab", Style.Default.withBg(black))
    rightDst.blitComposite(src, Position(1, 0), opacity = 0.5)
    assert(rightDst.get(0, 0).symbol == "a")
    assert(rightDst.get(1, 0).symbol == " ")
    assert(rightDst.get(1, 0).style.bg.contains(Color.blend(blue, black, 0.5)))
    assert(!rightDst.isContinuation(1, 0))

  test("blitComposite onto self uses a snapshot without smearing"):
    val buf = buffer(4, 1)
    buf.setString(0, 0, "abcd", Style.Default.withFg(red).withBg(blue))
    buf.blitComposite(buf, Position(1, 0), opacity = 0.5)
    assert(buf.get(0, 0).symbol == "a")
    assert(buf.get(1, 0).symbol == "a")
    assert(buf.get(2, 0).symbol == "b")
    assert(buf.get(3, 0).symbol == "c")

  test("blitComposite blends against owner cell style when landing on a destination continuation"):
    val dst = buffer(3, 1)
    dst.set(0, 0, Cell("漢", Style.Default.withFg(red).withBg(blue)))
    val src = Buffer(Rect(1, 0, 1, 1))
    src.set(1, 0, Cell("X", Style.Default.withFg(Color.Rgb(0, 200, 0)).withBg(black)))

    dst.blitComposite(src, src.area.position, opacity = 0.5)
    assert(dst.get(1, 0).symbol == "X")
    assert(dst.get(1, 0).style.bg.contains(Color.blend(black, blue, 0.5)))

  test("blitComposite carries GraphicPlacement and directives and replaces covered destination placements"):
    val img = RgbaImage.tabulate(1, 1)((_, _) => 0xffff0000)
    val dst = buffer(4, 2)
    dst.placeGraphic(Rect(1, 0, 2, 1), img)
    assert(dst.graphics.size == 1)

    val src = Buffer(Rect(1, 0, 2, 1))
    // Place over unstyled blank cells so the reservation lives on transparent cells
    src.placeGraphic(Rect(1, 0, 2, 1), img)
    assert(src.diffDirective(1, 0) == DiffDirective.Skip)

    dst.blitComposite(src, src.area.position, opacity = 0.5)
    assert(dst.graphics.size == 1)
    assert(dst.graphics.head.area == Rect(1, 0, 2, 1))
    assert(dst.diffDirective(1, 0) == DiffDirective.Skip)
    assert(dst.diffDirective(2, 0) == DiffDirective.Skip)

    // Translucent overlay without placements clears a wholly covered destination placement and its Skip directive
    val clearSrc = Buffer(Rect(1, 0, 2, 1))
    clearSrc.setString(1, 0, "hi", Style.Default.withFg(red))
    dst.blitComposite(clearSrc, clearSrc.area.position, opacity = 0.5)
    assert(dst.graphics.isEmpty)
    assert(dst.diffDirective(1, 0) == DiffDirective.Default)
    assert(dst.diffDirective(2, 0) == DiffDirective.Default)

  test("blitComposite leaves destination placements untouched when opacity <= 0 and only tint applies"):
    val img = RgbaImage.tabulate(1, 1)((_, _) => 0xff00ff00)
    val dst = buffer(4, 1)
    dst.placeGraphic(Rect(0, 0, 2, 1), img)
    val src = Buffer(Rect(0, 0, 2, 1))
    src.setString(0, 0, "XX", Style.Default.withFg(red))

    dst.blitComposite(src, src.area.position, opacity = 0.0, tint = Some((black, 0.5)))
    assert(dst.graphics.size == 1)
    assert(dst.diffDirective(0, 0) == DiffDirective.Skip)
