package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, DiffDirective, GraphicPayload, Rect, RgbaImage, Size, Style}

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.DurationInt

import io.worxbend.tui.terminal.ScriptedInput.{csi, decoder}

final class SixelEncoderSpec extends AnyFunSuite:

  private val Esc = "\u001b"

  test("valid DCS/ST framing and raster attributes"):
    val image        = RgbaImage.tabulate(3, 2)((_, _) => 0xffff0000)
    val Right(sixel) = SixelEncoder.encode(image): @unchecked
    assert(sixel.startsWith(SixelEncoder.Introducer))
    assert(sixel.endsWith(SixelEncoder.Terminator))
    assert(sixel.contains("\"1;1;3;2"))

  test("palette deduplication emits only colors actually used in the image"):
    val image       = RgbaImage.tabulate(4, 2) { (x, _) =>
      if x < 2 then 0xffff0000 else 0xff0000ff
    }
    val Right(body) = SixelEncoder.encodeBody(image): @unchecked
    val defs        = """#\d+;2;\d+;\d+;\d+""".r.findAllIn(body).toVector
    assert(defs.size == 2)
    assert(defs(0).startsWith("#0;2;"))
    assert(defs(1).startsWith("#1;2;"))

  test("palette stays within 256 registers for images with more than 256 distinct colors"):
    val image = RgbaImage.tabulate(32, 32)((x, y) => (0xff << 24) | ((x * 8) << 16) | ((y * 8) << 8) | ((x + y) * 4))
    val Right(body) = SixelEncoder.encodeBody(image): @unchecked
    val defs        = """#(\d+);2;\d+;\d+;\d+""".r.findAllMatchIn(body).map(_.group(1).toInt).toVector
    assert(defs.nonEmpty)
    assert(defs.size <= 252)
    assert(defs.max < 256)

  test("RLE compresses runs of 4 or more and leaves shorter runs literal"):
    // 6-row tall solid band of width 5 -> 5 identical '~' (0b111111 + 63) -> "!5~"
    val wide5        = RgbaImage.tabulate(5, 6)((_, _) => 0xff00ff00)
    val Right(body5) = SixelEncoder.encodeBody(wide5): @unchecked
    assert(body5.contains("#0!5~"), body5)

    // width 3 -> literal "~~~"
    val wide3        = RgbaImage.tabulate(3, 6)((_, _) => 0xff00ff00)
    val Right(body3) = SixelEncoder.encodeBody(wide3): @unchecked
    assert(body3.contains("#0~~~"), body3)
    assert(!body3.contains("!3"), body3)

  test("uses carriage return '$' between colors in a band and '-' between 6-row bands"):
    val image       = RgbaImage.tabulate(4, 12) { (x, y) =>
      if y < 6 then if x % 2 == 0 then 0xffff0000 else 0xff0000ff
      else 0xff00ff00
    }
    val Right(body) = SixelEncoder.encodeBody(image): @unchecked
    assert(body.contains("$"), body)
    assert(body.contains("-"), body)

  test("alpha below 128 is treated as transparent and skipped"):
    val transparent      = RgbaImage.tabulate(4, 6)((_, _) => 0x7f112233) // alpha = 127
    val Right(emptyBody) = SixelEncoder.encodeBody(transparent): @unchecked
    assert(emptyBody == "\"1;1;4;6", emptyBody)

    val half = RgbaImage.tabulate(4, 6)((x, _) => if x < 2 then 0x7f000000 else 0x80ff0000) // alpha 127 vs 128
    val Right(halfBody) = SixelEncoder.encodeBody(half): @unchecked
    assert(halfBody.contains("#0;2;100;0;0"), halfBody)
    assert(halfBody.contains("#0??~~"), halfBody)

  test("rejects images exceeding MaxDimension"):
    val tooWide = RgbaImage.tabulate(SixelEncoder.MaxDimension + 1, 1)((_, _) => 0xffffffff)
    val tooTall = RgbaImage.tabulate(1, SixelEncoder.MaxDimension + 1)((_, _) => 0xffffffff)
    assert(SixelEncoder.encode(tooWide).isLeft)
    assert(SixelEncoder.encode(tooTall).isLeft)
    assert(SixelEncoder.encodeBody(tooWide).isLeft)

  test("SixelEncoder.wrap and GraphicPayload reject control characters and accept valid Sixel body"):
    val Right(body) = SixelEncoder.encodeBody(RgbaImage.tabulate(2, 2)((_, _) => 0xff102030)): @unchecked
    assert(SixelEncoder.wrap(body) == SixelEncoder.Introducer + body + SixelEncoder.Terminator)
    assert(GraphicPayload(ImageProtocol.Sixel.tag, body).data == body)
    assertThrows[IllegalArgumentException](SixelEncoder.wrap(s"$body$Esc\\evil"))
    assertThrows[IllegalArgumentException](SixelEncoder.wrap(s"${body}\u0007"))
    assertThrows[IllegalArgumentException](SixelEncoder.wrap(s"${body}\u0000"))
    assertThrows[IllegalArgumentException](GraphicPayload(ImageProtocol.Sixel.tag, s"$body$Esc\\evil"))
    assertThrows[IllegalArgumentException](GraphicPayload(ImageProtocol.Sixel.tag, s"${body}\u0000"))

  test("DA1 attribute 4 detects Sixel without false positives"):
    assert(CapabilityReplies.da1ReportsSixel("?62;1;4"))
    assert(CapabilityReplies.da1ReportsSixel("?4"))
    assert(CapabilityReplies.da1ReportsSixel("?62;4;22"))
    assert(!CapabilityReplies.da1ReportsSixel("?62;1;64;14"))
    assert(!CapabilityReplies.da1ReportsSixel(">0;4;1"))
    assert(!CapabilityReplies.da1ReportsSixel("?62;1"))

    val yes = decoder(csi("?62;1;4c")*).readCapabilityReport(2.seconds)
    assert(yes.sixelGraphics == Support.Yes)
    assert(ImageProtocol.select(yes).contains(ImageProtocol.Sixel))

    val no = decoder(csi("?62;1;64c")*).readCapabilityReport(2.seconds)
    assert(no.sixelGraphics == Support.Unknown)
    assert(ImageProtocol.select(no).isEmpty)

  test("ImageProtocol.select prefers Kitty over iTerm2 over Sixel"):
    val all = TerminalCapabilities(
      kittyGraphics = Support.Yes,
      inlineImages = Support.Yes,
      sixelGraphics = Support.Yes,
    )
    assert(ImageProtocol.select(all).contains(ImageProtocol.Kitty))
    assert(ImageProtocol.select(all.copy(kittyGraphics = Support.No)).contains(ImageProtocol.ITerm2))
    assert(
      ImageProtocol
        .select(all.copy(kittyGraphics = Support.No, inlineImages = Support.No))
        .contains(ImageProtocol.Sixel)
    )

  test("HeadlessBackend draws Sixel, uses DiffDirective.Skip, and repaints covered cells"):
    val backend = HeadlessBackend(Size(10, 4))
    backend.capabilitiesTo(TerminalCapabilities(sixelGraphics = Support.Yes))
    val image   = RgbaImage.tabulate(2, 2)((_, _) => 0xff102030)
    val area    = Rect(1, 1, 3, 2)
    val buf     = Buffer(Rect(0, 0, 10, 4))
    buf.setString(1, 1, "fal", Style.Default)
    buf.placeGraphic(area, image)
    assert(backend.draw(buf).isRight)
    assert(backend.rawSequences.size == 1)
    assert(backend.rawSequences.head.contains(SixelEncoder.Introducer))
    assert(backend.rawSequences.head.contains(SixelEncoder.Terminator))
    assert(backend.lastDrawn.exists(_.diffDirective(1, 1) == DiffDirective.Skip))

    // Unchanged frame writes nothing.
    assert(backend.draw(buf).isRight)
    assert(backend.rawSequences.size == 1)

    // Covered frame hands cells back to diffing (Sixel has no delete).
    val covered = Buffer(Rect(0, 0, 10, 4))
    covered.setString(1, 1, "fal", Style.Default)
    covered.placeGraphic(area, image)
    covered.setString(2, 1, "popup", Style.Default)
    assert(backend.draw(covered).isRight)
    assert(backend.rawSequences.size == 1)
    assert(backend.lastDrawn.exists(_.diffDirective(2, 1) == DiffDirective.Default))

  test("GraphicsLayer drops oversized Sixel image so fallback cells stay visible"):
    val backend = HeadlessBackend(Size(10, 4))
    backend.capabilitiesTo(TerminalCapabilities(sixelGraphics = Support.Yes))
    val huge    = RgbaImage.tabulate(SixelEncoder.MaxDimension + 1, 1)((_, _) => 0xff102030)
    val buf     = Buffer(Rect(0, 0, 10, 4))
    buf.setString(1, 1, "fb", Style.Default)
    buf.placeGraphic(Rect(1, 1, 2, 1), huge)
    assert(backend.draw(buf).isRight)
    assert(backend.rawSequences.isEmpty)
    assert(backend.lastDrawn.exists(_.diffDirective(1, 1) == DiffDirective.Default))

  test("GraphicsLayer wraps Sixel and chunked Kitty commands in tmux DCS passthrough when enabled"):
    val image = RgbaImage.tabulate(2, 2)((_, _) => 0xff102030)
    val buf   = Buffer(Rect(0, 0, 10, 4))
    buf.placeGraphic(Rect(1, 1, 2, 1), image)

    val sixelLayer = GraphicsLayer()
    val sixelOut   = sixelLayer.compose(buf, Some(ImageProtocol.Sixel), repaintAll = false, tmuxPassthrough = true)
    assert(sixelOut.after.contains(s"${Esc}Ptmux;${Esc}${Esc}P0;1;0q"))
    assert(sixelOut.after.contains(s"${Esc}${Esc}\\${Esc}\\"))

    val largeImg   = RgbaImage.tabulate(64, 64)((x, y) => (0xff << 24) | ((x * 4) << 16) | ((y * 4) << 8) | 0x22)
    val buf2       = Buffer(Rect(0, 0, 10, 4))
    buf2.placeGraphic(Rect(0, 0, 4, 2), largeImg)
    val kittyLayer = GraphicsLayer()
    val kittyOut   = kittyLayer.compose(buf2, Some(ImageProtocol.Kitty), repaintAll = false, tmuxPassthrough = true)
    assert(kittyOut.after.contains(s"${Esc}Ptmux;${Esc}${Esc}_Ga=T,f=32,"))
    assert(kittyOut.after.contains(s"${Esc}Ptmux;${Esc}${Esc}_Gm="))
