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

  test("MemoizedStyleTransform caches up to 8 alternating styles and evicts cleanly past 8"):
    val styles = (0 until 10).map(i => Style.Default.withFg(Color.Rgb(i * 20, 0, 0))).toVector
    var calls  = 0
    val memo   = MemoizedStyleTransform { style =>
      calls += 1
      style.bold
    }
    // 8 alternating styles cycled repeatedly should only invoke transform 8 times
    for _ <- 0 until 5; i <- 0 until 8 do
      val out = memo(styles(i))
      assert(out == styles(i).bold)
    assert(calls == 8)

    // Pushing past 8 evicts the oldest entry cleanly while still returning exact results
    assert(memo(styles(8)) == styles(8).bold)
    assert(memo(styles(9)) == styles(9).bold)
    assert(calls == 10)
    assert(memo(styles(0)) == styles(0).bold)
    assert(calls == 11)

  test("applyTint handles alternating zebra styles with shared memoized Style instances"):
    val buf  = buffer(6, 2)
    val even = Style.Default.withFg(red).withBg(blue).bold
    val odd  = Style.Default.withFg(Color.Green).withBg(black)
    for y <- 0 until 2; x <- 0 until 6 do buf.set(x, y, Cell("x", if x % 2 == 0 then even else odd))

    buf.applyTint(buf.area, Color.Rgb(50, 100, 150), 0.25)

    val expectedEvenFg = Color.blend(Color.Rgb(50, 100, 150), red, 0.25)
    val expectedEvenBg = Color.blend(Color.Rgb(50, 100, 150), blue, 0.25)
    val expectedOddFg  = Color.blend(Color.Rgb(50, 100, 150), Color.Green, 0.25)
    val expectedOddBg  = Color.blend(Color.Rgb(50, 100, 150), black, 0.25)

    assert(buf.get(0, 0).style == even.withFg(expectedEvenFg).withBg(expectedEvenBg))
    assert(buf.get(1, 0).style == odd.withFg(expectedOddFg).withBg(expectedOddBg))
    // Memoized hits return the exact same Style instance across alternating cells and rows
    assert(buf.get(0, 0).style eq buf.get(2, 0).style)
    assert(buf.get(0, 0).style eq buf.get(4, 1).style)
    assert(buf.get(1, 0).style eq buf.get(3, 0).style)
    assert(buf.get(1, 0).style eq buf.get(5, 1).style)

  test("blitComposite memoizes alternating tinted overlays and matches Color.blend clamping semantics"):
    val uncheckedSrc = Style.Default.withFg(Color.Rgb(300, -10, 128)).withBg(Color.Indexed(999)).italic
    val uncheckedDst = Style.Default.withFg(Color.Indexed(-5)).withBg(Color.Rgb(-20, 400, 50))
    val altSrc       = Style.Default.withFg(red).withBg(blue).bold
    val altDst       = Style.Default.withFg(Color.White).withBg(black)
    val tintColor    = Color.Rgb(500, -50, 100)
    val opacity      = 0.4
    val tintAlpha    = 0.3

    val dst = buffer(6, 2)
    val src = buffer(6, 2)
    for y <- 0 until 2; x <- 0 until 6 do
      val isAlt = (x + y) % 2 == 1
      dst.set(x, y, Cell("d", if isAlt then altDst else uncheckedDst))
      src.set(x, y, Cell("s", if isAlt then altSrc else uncheckedSrc))

    dst.blitComposite(src, Position(0, 0), opacity = opacity, tint = Some((tintColor, tintAlpha)))

    def expected(s: Style, d: Style): Style =
      val fg0 = Color.blend(s.fg.getOrElse(Color.White), d.fg.getOrElse(Color.White), opacity)
      val bg0 = Color.blend(s.bg.getOrElse(Color.Black), d.bg.getOrElse(Color.Black), opacity)
      val fg1 = Color.blend(tintColor, fg0, tintAlpha)
      val bg1 = Color.blend(tintColor, bg0, tintAlpha)
      s.withFg(fg1).withBg(bg1)

    assert(dst.get(0, 0).style == expected(uncheckedSrc, uncheckedDst))
    assert(dst.get(1, 0).style == expected(altSrc, altDst))
    // Memoized pair cache returns the exact same Style instance across alternating cells
    assert(dst.get(0, 0).style eq dst.get(2, 0).style)
    assert(dst.get(0, 0).style eq dst.get(1, 1).style)
    assert(dst.get(1, 0).style eq dst.get(3, 0).style)
    assert(dst.get(1, 0).style eq dst.get(0, 1).style)

  test("blitComposite with opacity >= 1.0 and active tint tints source styles and preserves unstyled blanks"):
    val srcStyle = Style.Default.withFg(red).withBg(blue).underline
    val dstStyle = Style.Default.withFg(Color.White).withBg(Color.Green)
    val tintCol  = Color.Rgb(0, 0, 0)
    val dst      = buffer(4, 1)
    dst.setString(0, 0, "abcd", dstStyle)
    val src      = buffer(4, 1)
    src.set(0, 0, Cell("X", srcStyle))
    src.set(1, 0, Cell("Y", srcStyle))
    // (2, 0) and (3, 0) remain unstyled blanks

    dst.blitComposite(src, Position(0, 0), opacity = 1.5, tint = Some((tintCol, 0.5)))

    val expectedSrc =
      srcStyle.withFg(Color.blend(tintCol, red, 0.5)).withBg(Color.blend(tintCol, blue, 0.5))
    val expectedDst =
      dstStyle.withFg(Color.blend(tintCol, Color.White, 0.5)).withBg(Color.blend(tintCol, Color.Green, 0.5))
    assert(dst.get(0, 0) == Cell("X", expectedSrc))
    assert(dst.get(1, 0) == Cell("Y", expectedSrc))
    assert(dst.get(0, 0).style eq dst.get(1, 0).style)
    assert(dst.get(2, 0) == Cell("c", expectedDst))
    assert(dst.get(3, 0) == Cell("d", expectedDst))
    assert(dst.get(2, 0).style eq dst.get(3, 0).style)

  test("blitComposite skips redundant writes safely while still releasing wide continuations"):
    val style = Style.Default.withFg(red).withBg(blue)
    val dst   = buffer(4, 1)
    dst.set(0, 0, Cell("漢", style))
    dst.set(2, 0, Cell("a", style))

    // Matching wide cell at (0, 0) and matching narrow cell at (2, 0) stay intact
    val sameSrc = buffer(4, 1)
    sameSrc.set(0, 0, Cell("漢", style))
    sameSrc.set(2, 0, Cell("a", style))
    dst.blitComposite(sameSrc, Position(0, 0), opacity = 1.0, tint = Some((black, 0.0)))
    assert(dst.get(0, 0) == Cell("漢", style))
    assert(dst.isContinuation(1, 0))
    assert(dst.get(2, 0) == Cell("a", style))

    // Narrow cell at (0, 0) with the same style releases the continuation at (1, 0)
    val narrowSrc = buffer(2, 1)
    narrowSrc.set(0, 0, Cell("x", style))
    narrowSrc.set(1, 0, Cell("y", style))
    dst.blitComposite(narrowSrc, Position(0, 0), opacity = 1.0, tint = Some((red, 0.0)))
    assert(dst.get(0, 0) == Cell("x", style))
    assert(!dst.isContinuation(1, 0))
    assert(dst.get(1, 0) == Cell("y", style))

    // Re-compositing identical wide cell under active tint keeps continuation and right-edge blank intact
    val wideDst        = buffer(3, 1)
    wideDst.set(0, 0, Cell("漢", style))
    wideDst.set(2, 0, Cell(" ", style))
    val wideSrc        = buffer(3, 1)
    wideSrc.set(0, 0, Cell("漢", style))
    wideSrc.set(2, 0, Cell("漢", style))
    val expectedTinted =
      style.withFg(Color.blend(black, red, 0.5)).withBg(Color.blend(black, blue, 0.5))
    wideDst.blitComposite(wideSrc, Position(0, 0), opacity = 0.5, tint = Some((black, 0.5)))
    wideDst.blitComposite(wideSrc, Position(0, 0), opacity = 1.0, tint = Some((black, 0.5)))
    assert(wideDst.get(0, 0) == Cell("漢", expectedTinted))
    assert(wideDst.isContinuation(1, 0))
    assert(wideDst.get(2, 0) == Cell(" ", expectedTinted))
    assert(!wideDst.isContinuation(2, 0))

  test("Style.withFgBg replaces both colors in one step while preserving all other fields"):
    val base = Style.Default.bold.notItalic.curlyUnderline.withUnderlineColor(Color.Yellow).withLink("https://x.test")
    val updated = base.withFgBg(red, blue)
    assert(updated == base.withFg(red).withBg(blue))
    assert(updated.fg.contains(red))
    assert(updated.bg.contains(blue))
    assert(updated.modifiers == base.modifiers)
    assert(updated.clearedModifiers == base.clearedModifiers)
    assert(updated.underlineStyle == base.underlineStyle)
    assert(updated.underlineColor == base.underlineColor)
    assert(updated.link == base.link)
