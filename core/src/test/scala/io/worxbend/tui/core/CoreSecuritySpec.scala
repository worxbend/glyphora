package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/** Security hardening regressions for `tui-core`: escape/CSS/XML/bidi sanitization, overflow guards, and linear-time
  * parsing under hostile inputs.
  */
final class CoreSecuritySpec extends AnyFunSuite:

  private val Esc = "\u001b"

  test("GraphicPayload rejects non-base64 escape-injection payloads"):
    assertThrows[IllegalArgumentException](GraphicPayload("kitty", s"AAAA$Esc\\injected"))
    assertThrows[IllegalArgumentException](GraphicPayload("iterm2", "AAAA\u0007injected"))
    assertThrows[IllegalArgumentException](GraphicPayload("kitty", "AAAA;a=d"))
    assert(GraphicPayload("kitty", "AAAA+/==").data == "AAAA+/==")

  test("GraphicPayload rejects unbounded Sixel directives and accepts bounded valid Sixel body"):
    assert(GraphicPayload("sixel", "\"1;1;2;2#0;2;100;0;0#0~~").protocol == "sixel")
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", "\"1;1;999999;999999#0;2;100;0;0!999999~"))
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", "\"1;1;4096;4096#0;2;100;0;0~"))
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", "#256;2;100;0;0~"))
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", "#0;2;100;0;0!5000~"))
    assertThrows[IllegalArgumentException](GraphicPayload("sixel", "~" * (GraphicPayload.MaxSixelBytes + 1)))

  test("TerminalText and CharWidth strip Unicode bidi overrides and isolates"):
    val spoofed = "safe\u202efdp.exe"
    assert(CharWidth.withoutControls(spoofed) == "safefdp.exe")
    assert(TerminalText.stripControls(spoofed) == "safefdp.exe")
    assert(TerminalText.stripOscControls("a\tb\u202ec\u2066d") == "abcd")
    assert(TerminalText.guardedSymbol("a\u202e") == " ")
    val buffer  = Buffer(Rect(0, 0, 12, 1))
    buffer.setString(0, 0, spoofed, Style.Default)
    assert(!buffer.toString.contains('\u202e'))

  test("BufferExport.html neutralizes CSS injection in ExportOptions.font"):
    val buffer  = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "ok", Style.Default)
    val hostile = "monospace; background-image: url(https://evil.example/x); position: fixed"
    val html    = BufferExport.html(buffer, ExportOptions(font = hostile))
    assert(!html.contains("background-image"))
    assert(!html.contains("url("))

  test(
    "BufferExport.svg produces valid XML even with XML-illegal controls, lone surrogates, and large cell dimensions"
  ):
    val buffer  = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "hi", Style.Default)
    val title   = "a\u0000b\u0008c\ud800d\ufffee\u202ef"
    val svg     = BufferExport.svg(buffer, ExportOptions(title = title, cellWidth = 0, cellHeight = -5))
    val factory = DocumentBuilderFactory.newInstance()
    factory.setNamespaceAware(true)
    val doc     = factory.newDocumentBuilder().parse(ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)))
    assert(doc.getDocumentElement.getAttribute("width") == "2")
    assert(doc.getDocumentElement.getAttribute("height") == "1")
    assert(doc.getElementsByTagNameNS("*", "title").item(0).getTextContent == "abcdef")

  test("AnsiParser stays linear on repeated erase-in-line and carriage-return SGR rewrites"):
    val longLine  = "a" * 8000
    val rewrites  = (s"$Esc[1K" * 2000) + "\r" + (s"$Esc[31mx$Esc[32my" * 1000)
    val start     = System.nanoTime()
    val parsed    = Text.fromAnsi(longLine + rewrites)
    val elapsedMs = (System.nanoTime() - start) / 1_000_000L
    assert(parsed.lines.nonEmpty)
    assert(elapsedMs < 2000L, s"AnsiParser took ${elapsedMs}ms on rewrite storm")

  test("AnsiParser bounds unbounded lines, CSI intermediates, and combining-mark chains"):
    val huge   = "x" * (AnsiParser.MaxLineChars + 10_000)
    val parsed = Text.fromAnsi(huge)
    assert(parsed.plainText.length == AnsiParser.MaxLineChars)

    val inter = s"$Esc[" + (" " * 5000) + "ok"
    assert(Text.fromAnsi(inter).plainText.endsWith("ok"))

    val marks = "a" + (s"$Esc[31m\u0301$Esc[32m\u0301" * 200)
    val zalgo = Text.fromAnsi(marks)
    assert(zalgo.lines.nonEmpty)

  test("Rect intersection and union do not overflow near Int.MaxValue"):
    val far  = Rect(Int.MaxValue - 5, 0, 10, 10)
    val near = Rect(Int.MaxValue - 2, 0, 5, 5)
    assert(far.intersection(near) == Rect(Int.MaxValue - 2, 0, 5, 5))
    assert(far.union(Rect(0, 0, 10, 10)).width == Int.MaxValue)

  test("KeyEvent.parse stays linear on repeated modifier prefixes"):
    val hostile   = ("alt+" * 20_000) + "x"
    val start     = System.nanoTime()
    val result    = KeyEvent.parse(hostile)
    val elapsedMs = (System.nanoTime() - start) / 1_000_000L
    assert(result == Right(KeyEvent(KeyCode.Char('x'), KeyModifiers.Alt)))
    assert(elapsedMs < 1000L, s"KeyEvent.parse took ${elapsedMs}ms on repeated prefixes")

  test("Buffer.MaxCells stays within HotSpot array ceiling"):
    assert(Buffer.MaxCells <= (Int.MaxValue - 8).toLong)

  test("CharWidth stays linear on keycap base followed by many ZWJ characters"):
    val hostile   = "1" + ("\u200d" * 50_000)
    val start     = System.nanoTime()
    val width     = CharWidth.of(hostile)
    val fragCount = CharWidth.graphemeClusters(Iterator("1", "\u200d" * 50_000)).size
    val elapsedMs = (System.nanoTime() - start) / 1_000_000L
    assert(width == 1)
    assert(fragCount == 1)
    assert(elapsedMs < 1000L, s"CharWidth took ${elapsedMs}ms on ZWJ storm")

  test("AnsiParser caps combining marks in LineCells.write and stays linear on wide ESC[2K/ESC[1K storms"):
    val zalgoStart = System.nanoTime()
    val zalgo      = Text.fromAnsi("a\rb" + (s"$Esc[31m\u0301$Esc[32m\u0301" * 20_000))
    val zalgoMs    = (System.nanoTime() - zalgoStart) / 1_000_000L
    assert(zalgo.plainText.length <= AnsiParser.MaxClusterLength)
    assert(zalgoMs < 2000L, s"AnsiParser LineCells.write took ${zalgoMs}ms on combining marks")

    val eraseStart = System.nanoTime()
    val wideErased = Text.fromAnsi(("\t" * 65_536) + (s"$Esc[2K$Esc[1K" * 2000))
    val eraseMs    = (System.nanoTime() - eraseStart) / 1_000_000L
    assert(wideErased.lines.nonEmpty)
    assert(eraseMs < 2000L, s"AnsiParser took ${eraseMs}ms on wide erase storm")

  test("AnsiParser strips controls and bidi overrides from parsed OSC 8 links"):
    val parsed = Text.fromAnsi(s"$Esc]8;;https://example.com/\u009b31m\u202e\u2028$Esc\\ok$Esc]8;;$Esc\\")
    val link   = parsed.lines.head.spans.head.style.link
    assert(link.contains("https://example.com/31m"))

  test("Buffer.toString redacts hidden cells and guards control sequences; Style.toString sanitizes links"):
    val buffer = Buffer(Rect(0, 0, 8, 1))
    buffer.setString(0, 0, "ok", Style.Default)
    buffer.setString(2, 0, "s3cret", Style.Default.hidden)
    buffer.set(0, 0, Cell(s"$Esc]2;pwn\u0007", Style.Default))
    val dump   = buffer.toString
    assert(!dump.contains("s3cret"))
    assert(!dump.contains(Esc))

    val styleDump = Style.Default.withLink(s"https://example.com/$Esc]2;pwn\u0007\u202e").toString
    assert(!styleDump.contains(Esc))
    assert(!styleDump.contains('\u0007'))
    assert(!styleDump.contains('\u202e'))

  test("KeyEvent.parse rejects lone UTF-16 surrogates"):
    assert(KeyEvent.parse("\ud800").isLeft)
    assert(KeyEvent.parse("\udfff").isLeft)

  test("Rect.clamp does not overflow near Int.MaxValue"):
    val far = Rect(Int.MaxValue - 5, Int.MaxValue - 5, 10, 10)
    val box = Rect(Int.MaxValue - 2, Int.MaxValue - 2, 4, 4).clamp(far)
    assert(box.x >= far.x && box.y >= far.y && box.width == 4 && box.height == 4)
