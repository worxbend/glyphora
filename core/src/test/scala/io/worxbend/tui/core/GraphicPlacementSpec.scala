package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

/** A buffer's record of the pictures an out-of-band painter is to draw over it: [[Buffer.placeGraphic]] reserves the
  * cells, the placement travels with every operation that composes frames, and a later write over the reserved cells
  * reads as the picture being covered.
  */
final class GraphicPlacementSpec extends AnyFunSuite:

  private val image = RgbaImage.tabulate(2, 2)((_, _) => 0xff00ff00)

  private def frame(write: Buffer => Unit): Buffer =
    val buffer = Buffer(Rect(0, 0, 10, 4))
    write(buffer)
    buffer

  private def placed(buffer: Buffer, area: Rect): Unit =
    buffer.setString(area.x, area.y, "ab", Style.Default)
    buffer.placeGraphic(area, image)

  test("placing a graphic reserves its cells and records it"):
    val buffer = frame(placed(_, Rect(1, 1, 2, 1)))
    assert(buffer.graphics.map(p => (p.area, p.image)) == Seq((Rect(1, 1, 2, 1), image)))
    assert(buffer.diffDirective(1, 1) == DiffDirective.Skip)
    assert(buffer.diffDirective(2, 1) == DiffDirective.Skip)
    assert(buffer.diffDirective(3, 1) == DiffDirective.Default)

  // a picture squeezed into the visible part of its box would be drawn distorted, so a box the buffer holds only part
  // of is placed as a crop of the whole box (what a scroll view's windowed content buffer does), and a box wholly
  // outside it is not placed at all
  test("a placement the buffer holds only part of is cropped; one wholly outside is not recorded"):
    val buffer = frame { b =>
      b.placeGraphic(Rect(8, 3, 4, 4), image)
      b.placeGraphic(Rect(20, 20, 2, 2), image)
    }
    assert(buffer.graphics.map(_.area) == Seq(Rect(8, 3, 2, 1)))
    assert(buffer.graphics.head.crop.contains(GraphicCrop(columns = 4, rows = 4, column = 0, row = 0)))
    assert(buffer.diffDirective(9, 3) == DiffDirective.Skip)
    assert(buffer.diffDirective(7, 3) == DiffDirective.Default)

  // a dropped placement hands its cells back to diffing, but a kept one overlapping it still owns the shared cells
  test("dropping a placement leaves an overlapping kept placement's cells reserved"):
    val buffer    = frame { b =>
      placed(b, Rect(0, 0, 4, 2))
      placed(b, Rect(2, 0, 4, 2))
    }
    val Seq(a, b) = buffer.graphics: @unchecked
    buffer.dropGraphics(_ ne a)
    assert(buffer.graphics == Seq(b))
    assert(buffer.diffDirective(2, 0) == DiffDirective.Skip)
    assert(buffer.diffDirective(0, 0) == DiffDirective.Default)

  test("dropping a lone placement resets its cells and forgets it"):
    val buffer = frame(placed(_, Rect(1, 1, 2, 1)))
    buffer.dropGraphics(_ => false)
    assert(buffer.graphics.isEmpty)
    assert(buffer.diffDirective(1, 1) == DiffDirective.Default)
    assert(buffer.diffDirective(2, 1) == DiffDirective.Default)

  test("keeping every placement changes nothing"):
    val buffer = frame(placed(_, Rect(1, 1, 2, 1)))
    val before = buffer.graphics
    buffer.dropGraphics(_ => true)
    assert(buffer.graphics == before)
    assert(buffer.diffDirective(1, 1) == DiffDirective.Skip)

  test("reset forgets every placement"):
    val buffer = frame(placed(_, Rect(0, 0, 2, 1)))
    buffer.reset()
    assert(buffer.graphics.isEmpty)

  test("snapshot and copyFrom carry placements"):
    val buffer = frame(placed(_, Rect(0, 0, 2, 1)))
    assert(buffer.snapshot.graphics == buffer.graphics)
    val target = frame(_ => ())
    target.copyFrom(buffer)
    assert(target.graphics == buffer.graphics)

  test("a placement is uncovered while its cells hold what they held when it was placed"):
    val buffer    = frame(placed(_, Rect(0, 0, 2, 1)))
    val placement = buffer.graphics.head
    assert(!buffer.covers(placement))
    buffer.setString(1, 0, "!", Style.Default)
    assert(buffer.covers(placement))

  test("a blit moves a placement that lands whole, and crops one the destination clips"):
    val offscreen = Buffer(Rect(0, 0, 4, 4))
    placed(offscreen, Rect(0, 1, 2, 1))
    val moved     = frame(_.blit(offscreen, Position(5, 2), Rect(0, 0, 4, 4)))
    assert(moved.graphics.map(_.area) == Seq(Rect(5, 3, 2, 1)))
    assert(moved.graphics.head.crop.isEmpty)
    assert(!moved.covers(moved.graphics.head))
    val clipped   = frame(_.blit(offscreen, Position(9, 0), Rect(0, 0, 4, 4)))
    assert(clipped.graphics.map(_.area) == Seq(Rect(9, 1, 1, 1)))
    assert(clipped.graphics.head.crop.contains(GraphicCrop(columns = 2, rows = 1, column = 0, row = 0)))
    assert(clipped.diffDirective(9, 1) == DiffDirective.Skip)
    assert(!clipped.covers(clipped.graphics.head))

  /** What a scroll view does: the picture's box straddles the top of the window it copies out of its content. */
  test("a source window that cuts a placement keeps the visible part as a crop of the whole box"):
    val content = Buffer(Rect(0, 0, 6, 8))
    content.setString(1, 2, "abcd", Style.Default)
    content.setString(1, 3, "efgh", Style.Default)
    content.setString(1, 4, "ijkl", Style.Default)
    content.placeGraphic(Rect(1, 2, 4, 3), RgbaImage.tabulate(8, 6)((_, _) => 0xff0000ff))
    val screen  = frame(_.blit(content, Position(0, 0), Rect(0, 3, 6, 4)))
    val crop    = screen.graphics.head
    assert(crop.area == Rect(1, 0, 4, 2))
    assert(crop.crop.contains(GraphicCrop(columns = 4, rows = 3, column = 0, row = 1)))
    assert(crop.sourcePixels == Rect(0, 2, 8, 4), "rows 1..2 of 3 are pixel rows 2..5 of 6")
    assert(!screen.covers(crop))
    screen.setString(2, 1, "!", Style.Default)
    assert(screen.covers(crop))

  test("an uncropped placement's source is the whole picture"):
    val buffer = frame(placed(_, Rect(0, 0, 2, 1)))
    assert(buffer.graphics.head.sourcePixels == Rect(0, 0, 2, 2))

  test("blitting a region back replaces the placements it lands on instead of doubling them"):
    val buffer = frame(placed(_, Rect(0, 0, 2, 1)))
    val local  = frame(_ => ())
    local.blit(buffer, Position(0, 0), buffer.area)
    buffer.blit(local, Position(0, 0), local.area)
    assert(buffer.graphics.size == 1)

  // the window keeps cell (3, 1) of a 6x3 box over a 2x1 picture: that cell's share of the pixels rounds to zero wide
  // and zero tall, and a zero-pixel slice is nothing a backend could draw
  test("a crop narrower than one pixel still shows one pixel of the picture"):
    val content = Buffer(Rect(0, 0, 6, 3))
    content.placeGraphic(Rect(0, 0, 6, 3), RgbaImage.tabulate(2, 1)((_, _) => 0xff0000ff))
    val screen  = frame(_.blit(content, Position(0, 0), Rect(3, 1, 1, 1)))
    val crop    = screen.graphics.head
    assert(crop.crop.contains(GraphicCrop(columns = 6, rows = 3, column = 3, row = 1)))
    assert(crop.sourcePixels == Rect(1, 0, 1, 1))

  test("placement equality ignores the payload and the cells underneath"):
    val withPayload = frame { b =>
      b.setString(0, 0, "ab", Style.Default)
      b.placeGraphic(Rect(0, 0, 2, 1), image, Some(GraphicPayload("kitty", "AAAA")))
    }.graphics.head
    val plain       = frame { b =>
      b.setString(0, 0, "zz", Style.Default)
      b.placeGraphic(Rect(0, 0, 2, 1), image)
    }.graphics.head
    assert(withPayload == plain)
    assert(withPayload.hashCode == plain.hashCode)

  test("placements of different pictures in the same box are not equal"):
    val other  = RgbaImage.tabulate(2, 2)((_, _) => 0xffff0000)
    val first  = frame(_.placeGraphic(Rect(0, 0, 2, 1), image)).graphics.head
    val second = frame(_.placeGraphic(Rect(0, 0, 2, 1), other)).graphics.head
    assert(first != second)

  test("validateSixelBody bounds carriage-return passes per band and resets across '-'"):
    val maxCr   = GraphicPayload.MaxPassesPerBand - 1
    val atLimit = s"\"1;1;4;12#0;2;100;0;0${"~$" * maxCr}~-${"~$" * maxCr}~"
    assert(GraphicPayload.validateSixelBody(atLimit).isRight)
    assert(GraphicPayload("sixel", atLimit).protocol == "sixel")

    val overLimit = s"\"1;1;4;6#0;2;100;0;0${"~$" * GraphicPayload.MaxPassesPerBand}~"
    assert(GraphicPayload.validateSixelBody(overLimit).isLeft)
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", overLimit))

    val bareCrFlood = "$" * GraphicPayload.MaxPassesPerBand
    assert(GraphicPayload.validateSixelBody(bareCrFlood).isLeft)

  test("validateSixelBody rejects crafted !4096~$ decompression bombs within MaxSixelBytes"):
    val oneBandCrFlood = "!4096~$" * GraphicPayload.MaxPassesPerBand
    assert(oneBandCrFlood.length < GraphicPayload.MaxSixelBytes)
    assert(GraphicPayload.validateSixelBody(oneBandCrFlood).isLeft)

    val band          = ("!4096~$" * (GraphicPayload.MaxPassesPerBand - 1)) + "!4096~-"
    val multiBandBomb = band * 200
    assert(multiBandBomb.length < GraphicPayload.MaxSixelBytes)
    assert(GraphicPayload.validateSixelBody(multiBandBomb).isLeft)

  test("validateSixelBody allows at most one raster directive and cross-checks declared bounds"):
    assert(GraphicPayload.validateSixelBody("\"1;1;2;2\"1;1;2;2#0;2;100;0;0#0~~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;2;6#0;2;100;0;0#0~~").isRight)
    assert(GraphicPayload.validateSixelBody("\"1;1;2;6#0;2;100;0;0#0~~~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;2;6#0;2;100;0;0#0~-~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;2;7#0;2;100;0;0#0~-~").isRight)
    assert(GraphicPayload.validateSixelBody("\"1;1;2;7#0;2;100;0;0#0~-~-~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;4#0;2;100;0;0#0!4~").isRight)
    assert(GraphicPayload.validateSixelBody("\"1;1;4#0;2;100;0;0#0!5~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1#0;2;100;0;0#0~~~~").isRight)
    // Late raster directive must still reject previously drawn columns/bands exceeding declared bounds.
    assert(GraphicPayload.validateSixelBody("#0~~~\"1;1;2;6").isLeft)
    assert(GraphicPayload.validateSixelBody("#0~-~\"1;1;2;6").isLeft)

  test("validateSixelBody rejects truncated raster directives and invalid palette definitions"):
    val badRasters = Seq("\"", "\"1", "\"1;", "\"1;1;", "\"1;1;4096;", "\"1;1;4096;#0~", "\"1;;2;2", "\";1;2;2")
    badRasters.foreach { body =>
      assert(GraphicPayload.validateSixelBody(body).isLeft, s"expected rejection for raster: $body")
    }

    val badPalettes = Seq(
      "#0;",
      "#0;2",
      "#0;2;100",
      "#0;2;100;0",
      "#0;2;100;0;0;",
      "#0;3;100;0;0",
      "#0;2;101;0;0",
      "#0;1;361;50;50",
      "#0;1;180;101;50",
      "#0;1;180;50;101",
    )
    badPalettes.foreach { body =>
      assert(GraphicPayload.validateSixelBody(body).isLeft, s"expected rejection for palette: $body")
    }

    assert(GraphicPayload.validateSixelBody("#0~").isRight)
    assert(GraphicPayload.validateSixelBody("#0;2;100;0;0~").isRight)
    assert(GraphicPayload.validateSixelBody("#0;1;360;100;100~").isRight)

  test("validateSixelBody rejects no-raster and width-only-raster canvases exceeding MaxSixelPixels"):
    assert(GraphicPayload.MaxSixelColumnBands == 702_464L)

    // No raster directive: 683 single-pass bands of 4096 columns = 4096×4098 (16,785,408 px).
    val noRasterBomb = ("!4096~-" * 682) + "!4096~"
    assert(noRasterBomb.length < GraphicPayload.MaxSixelBytes)
    assert(GraphicPayload.validateSixelBody(noRasterBomb).isLeft)

    // No raster directive: bands emitted before wide RLE token.
    val bandsThenWide = ("-" * 682) + "!4096~"
    assert(GraphicPayload.validateSixelBody(bandsThenWide).isLeft)

    // No raster directive: exact MaxSixelColumnBands boundary on wide RLE and data tokens.
    assert(GraphicPayload.validateSixelBody(("!4096~-" * 170) + "!4096~").isRight)
    assert(GraphicPayload.validateSixelBody(("!4096~-" * 171) + "!4096~").isLeft)
    assert(GraphicPayload.validateSixelBody(("-" * 682) + ("~" * 1028)).isRight)
    assert(GraphicPayload.validateSixelBody(("-" * 682) + ("~" * 1029)).isLeft)

    // Width-only raster directive (height omitted): 4096×4098 and 172 bands rejected, 171 bands allowed.
    val widthOnlyBomb = "\"1;1;4096" + ("!4096~-" * 682) + "!4096~"
    assert(GraphicPayload.validateSixelBody(widthOnlyBomb).isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;4096" + ("~-" * 171) + "~").isLeft)
    assert(GraphicPayload.validateSixelBody("\"1;1;4096" + ("!4096~-" * 170) + "!4096~").isRight)

    // Late width-only raster directive must also reject prior band count exceeding tightened maxBands.
    assert(GraphicPayload.validateSixelBody(("~-" * 171) + "~\"1;1;4096").isLeft)
    assert(GraphicPayload.validateSixelBody(("~-" * 170) + "~\"1;1;4096").isRight)

    // Pan;Pad-only raster (no width or height) still enforces MaxSixelColumnBands.
    assert(GraphicPayload.validateSixelBody("\"1;1" + ("!4096~-" * 682) + "!4096~").isLeft)
