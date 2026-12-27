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
