package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.{Document, Element}

/** Pins the structure of [[BufferExport]]'s three renderings of one small frame: a wide glyph, bold red text and an OSC
  * 8 link. Assertions are on nodes and substrings, never on the whole file — the exact markup is free to change, the
  * cells it carries are not.
  */
final class BufferExportSpec extends AnyFunSuite:

  /** 4x2: row 0 is a wide ideograph followed by bold red "ab"; row 1 is a linked "go" and two blanks. */
  private def frame(): Buffer =
    val buffer = Buffer(Rect(0, 0, 4, 2))
    buffer.setString(0, 0, "日", Style.Default)
    buffer.setString(2, 0, "ab", Style.fg(Color.Red).bold)
    buffer.setString(0, 1, "go", Style.Default.withLink("https://example.com"))
    buffer

  private def parse(xml: String): Document =
    val factory = DocumentBuilderFactory.newInstance()
    factory.setNamespaceAware(true)
    factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))

  private def elements(document: Document, tag: String): Seq[Element] =
    val nodes = document.getElementsByTagNameNS("*", tag)
    (0 until nodes.getLength).map(nodes.item(_)).collect { case element: Element => element }

  test("svg parses as XML and places one <text> per run, the wide glyph spanning two columns"):
    val options  = ExportOptions(cellWidth = 10, cellHeight = 20)
    val document = parse(BufferExport.svg(frame(), options))
    val texts    = elements(document, "text")
    val wide     = texts.find(_.getTextContent == "日").getOrElse(fail("no <text> for the wide glyph"))
    assert(wide.getAttribute("textLength") == "20", "a two-column grapheme spans two cell widths")
    val bold     = texts.find(_.getTextContent == "ab").getOrElse(fail("no <text> for the bold run"))
    assert(bold.getAttribute("x") == "20", "the bold run starts in column 2")
    assert(bold.getAttribute("font-weight") == "bold")
    assert(bold.getAttribute("fill").nonEmpty && bold.getAttribute("fill") != wide.getAttribute("fill"))
    val linked   = texts.find(_.getTextContent == "go").getOrElse(fail("no <text> for the linked run"))
    assert(linked.getAttribute("y") != wide.getAttribute("y"), "row 1 sits below row 0")
    val anchors  = elements(document, "a")
    assert(anchors.exists(_.getAttribute("href") == "https://example.com"), "the link becomes an <a href>")
    assert(document.getDocumentElement.getAttribute("width") == "40")
    assert(document.getDocumentElement.getAttribute("height") == "40")

  test("svg carries the title and uses the palette for indexed colours"):
    val buffer    = Buffer(Rect(0, 0, 1, 1))
    buffer.setString(0, 0, "x", Style.fg(Color.Indexed(196)))
    val document  = parse(BufferExport.svg(buffer, ExportOptions(title = "demo")))
    assert(elements(document, "title").map(_.getTextContent) == Seq("demo"))
    val (r, g, b) = Color.approximateRgb(Color.Indexed(196))
    assert(elements(document, "text").head.getAttribute("fill") == f"#$r%02x$g%02x$b%02x")

  test("exports retain cell geometry without stretching text into padding"):
    val buffer = Buffer(Rect(3, 2, 20, 1))
    buffer.setString(3, 2, "ab", Style.Default)
    buffer.setString(13, 2, "cd", Style.Default.bold)
    val texts  = elements(parse(BufferExport.svg(buffer, ExportOptions(cellWidth = 10))), "text")
    assert(texts.find(_.getTextContent == "ab").get.getAttribute("textLength") == "20")
    val html   = BufferExport.html(buffer)
    val pre    = html.slice(html.indexOf("<pre"), html.indexOf("</pre>") + 6)
    assert(parse(pre).getDocumentElement.getTextContent == "ab        cd        ")

  test("all exports replace control-bearing symbols with blanks"):
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.set(0, 0, Cell("\u0007", Style.Default))
    buffer.set(1, 0, Cell("\u001b[31m", Style.Default))
    buffer.setString(2, 0, "ok", Style.Default)
    assert(parse(BufferExport.svg(buffer)).getDocumentElement.getTextContent.contains("ok"))
    assert(!BufferExport.html(buffer).contains('\u001b'))
    assert(!BufferExport.html(buffer).contains('\u0007'))
    assert(Text.fromAnsi(BufferExport.ansi(buffer)).plainText == "  ok")

  test("svg retains decoration across blank cells"):
    val buffer = Buffer(Rect(0, 0, 8, 1))
    buffer.setStyle(buffer.area, Style.Default.underline.crossedOut)
    val texts  = elements(parse(BufferExport.svg(buffer)), "text")
    assert(texts.exists(_.getAttribute("text-decoration") == "underline line-through"))
    assert(texts.head.getAttribute("textLength") == "72")

  test("palettes return named RGB channels"):
    val rgb: Rgb = ExportPalette.Default.rgb(Color.Rgb(1, 2, 3))
    assert(rgb.r == 1 && rgb.g == 2 && rgb.b == 3)
    val custom   = new ExportPalette:
      def rgb(color: Color): Rgb =
        val _ = color
        Rgb(12, 34, 56)
    val document = parse(BufferExport.svg(frame(), ExportOptions(palette = custom)))
    assert(elements(document, "text").head.getAttribute("fill") == "#0c2238")

  private val Esc = "\u001b"

  test("ansi writes each colour in its own SGR spelling, the link as OSC 8, and resets at the end of every row"):
    val text = BufferExport.ansi(frame())
    val rows = text.split("\n", -1).toSeq
    assert(rows.length == 2)
    assert(rows.head.startsWith(s"$Esc[0m日"), "a default-styled cell opens the frame with a bare reset")
    assert(rows.head.contains(s"$Esc[0;31;1mab"), "bold red is one absolute SGR in front of the run")
    assert(rows.forall(_.endsWith(s"$Esc[0m")), "every row ends reset, so a style never leaks across a line")
    assert(rows(1).contains(s"$Esc]8;;https://example.com$Esc\\go$Esc]8;;$Esc\\"), "the link is opened and closed")
    assert(rows(1).endsWith(s"$Esc[0m  $Esc[0m"), "trailing blanks are kept so the frame's width survives a round trip")

  test("ansi and ansiLines write the same OSC 8 open for a link holding a tab, bidi override and control codes"):
    val buffer   = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "go", Style.Default.withLink("https://ex.com/a\tb\u0007c\u009b\u202ed"))
    val expected = s"$Esc]8;;https://ex.com/abcd$Esc\\go$Esc]8;;$Esc\\"
    assert(BufferExport.ansi(buffer).contains(expected), "ansi drops tab, C0/C1 and bidi overrides, as linkOpen does")
    assert(BufferExport.ansiLines(buffer).contains(expected), "ansiLines writes the same bytes")

  test("ansi keeps indexed and RGB colours as themselves rather than through the palette"):
    val buffer = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "a", Style.fg(Color.Indexed(196)))
    buffer.setString(1, 0, "b", Style.bg(Color.Rgb(1, 2, 3)).italic)
    val text   = BufferExport.ansi(buffer)
    assert(text.contains(s"$Esc[0;38;5;196ma"))
    assert(text.contains(s"$Esc[0;48;2;1;2;3;3mb"))

  test("ansi reads back through Text.fromAnsi to the same text, colours, attributes and link"):
    val text                            = Text.fromAnsi(BufferExport.ansi(frame()))
    assert(text.lines.map(_.plainText) == Seq("日ab", "go  "))
    val spans                           = text.lines.flatMap(_.spans).filter(_.content.trim.nonEmpty)
    def styleOf(content: String): Style = spans.find(_.content == content).map(_.style).getOrElse(fail(content))
    assert(styleOf("ab").fg.contains(Color.Red) && styleOf("ab").modifiers.hasAny(Modifiers.Bold))
    assert(styleOf("日").fg.isEmpty && styleOf("日").modifiers.isEmpty)
    assert(styleOf("go").link.contains("https://example.com"))

  test("indexed and RGB colours survive the round trip through Text.fromAnsi as themselves"):
    val buffer = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "a", Style.fg(Color.Indexed(196)))
    buffer.setString(1, 0, "b", Style.bg(Color.Rgb(1, 2, 3)).italic)
    val spans  = Text.fromAnsi(BufferExport.ansi(buffer)).lines.flatMap(_.spans)
    val a      = spans.find(_.content == "a").map(_.style)
    val b      = spans.find(_.content == "b").map(_.style)
    assert(a.flatMap(_.fg).contains(Color.Indexed(196)))
    assert(b.flatMap(_.bg).contains(Color.Rgb(1, 2, 3)) && b.exists(_.modifiers.hasAny(Modifiers.Italic)))

  test("html writes spaces for a hidden run and does not keep the concealed characters"):
    val secret = "s3cret"
    val buffer = Buffer(Rect(0, 0, 8, 1))
    buffer.setString(0, 0, secret, Style.Default.hidden)
    val html   = BufferExport.html(buffer)
    assert(!html.contains(secret))
    assert(html.contains("visibility:hidden"))
    assert(!BufferExport.svg(buffer).contains(secret))

  test("html and svg allow http and https links and drop every other scheme"):
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.setString(0, 0, "go", Style.Default.withLink("javascript:alert(1)"))
    assert(!BufferExport.html(buffer).contains("javascript:"))
    assert(!BufferExport.svg(buffer).contains("javascript:"))
    assert(BufferExport.html(buffer).contains("go"))
    buffer.setString(0, 0, "go", Style.Default.withLink("data:text/html,owned"))
    assert(!BufferExport.html(buffer).contains("data:text/html"))
    assert(!BufferExport.svg(buffer).contains("data:text/html"))
    buffer.setString(0, 0, "go", Style.Default.withLink("file:///tmp/owned"))
    assert(!BufferExport.html(buffer).contains("file:"))
    buffer.setString(0, 0, "go", Style.Default.withLink("HTTP://example.com/a"))
    assert(BufferExport.html(buffer).contains("""href="HTTP://example.com/a""""))
    assert(BufferExport.svg(buffer).contains("""href="HTTP://example.com/a""""))

  test("html wraps the frame in a <pre>, styles runs with spans and links them with <a>"):
    val html      = BufferExport.html(frame(), ExportOptions(title = "page"))
    assert(html.contains("<title>page</title>"))
    assert(html.contains("<pre"))
    assert(html.contains("font-weight:bold"))
    assert(html.contains("""<a href="https://example.com""""))
    assert(html.contains("日"))
    val (r, g, b) = Color.approximateRgb(Color.Red)
    assert(html.contains(f"color:#$r%02x$g%02x$b%02x"))
    // the <pre> block alone is well-formed XML: every span and anchor is closed, every glyph escaped
    val pre       = html.slice(html.indexOf("<pre"), html.indexOf("</pre>") + "</pre>".length)
    assert(parse(pre).getDocumentElement.getTagName == "pre")

  test("a Reset background in the options paints the default background, not the foreground"):
    val html = BufferExport.html(frame(), ExportOptions(background = Color.Reset))
    assert(html.contains("""<pre style="background:#1e1e1e;color:#d4d4d4;"""))

  test("a Reset foreground in the options paints the default foreground"):
    val html = BufferExport.html(frame(), ExportOptions(foreground = Color.Reset))
    assert(html.contains("""<pre style="background:#1e1e1e;color:#d4d4d4;"""))

  test("a Reset background in the options fills the SVG backdrop with the default background"):
    val svg = BufferExport.svg(frame(), ExportOptions(background = Color.Reset))
    assert(svg.contains("""<rect width="100%" height="100%" fill="#1e1e1e"/>"""))

  // escapeXml is all that stands between a cell, the title or a link and markup injected into the exported file
  test("svg escapes markup in cell text, title and link"):
    val (buffer, text, link, title) = markupFrame()
    val svg                         = BufferExport.svg(buffer, ExportOptions(title = title))
    val document                    = parse(svg)
    assert(elements(document, "text").map(_.getTextContent) == Seq(text))
    assert(elements(document, "a").map(_.getAttribute("href")) == Seq(link))
    assert(elements(document, "title").map(_.getTextContent) == Seq(title))
    assert(!svg.contains("<script>"))

  test("html escapes markup in cell text, title and link"):
    val (buffer, text, link, title) = markupFrame()
    val html                        = BufferExport.html(buffer, ExportOptions(title = title))
    val head = html.slice(html.indexOf("<title>"), html.indexOf("</title>\n") + "</title>".length)
    assert(parse(head).getDocumentElement.getTextContent == title)
    val pre  = parse(html.slice(html.indexOf("<pre"), html.indexOf("</pre>") + "</pre>".length))
    assert(elements(pre, "span").map(_.getTextContent) == Seq(text))
    assert(elements(pre, "a").map(_.getAttribute("href")) == Seq(link))
    assert(!html.contains("<script>"))

  /** A cell, link and title each holding every character escapeXml rewrites. */
  private def markupFrame(): (Buffer, String, String, String) =
    val text   = "<b>&'\""
    val link   = "https://x.y/?a=1&b='c'"
    val buffer = Buffer(Rect(0, 0, text.length, 1))
    buffer.setString(0, 0, text, Style.Default.withLink(link))
    (buffer, text, link, "</title><script>x</script>")

  test("svg reverse video swaps colours, painting a missing background in the page colour"):
    val texts = elements(parse(BufferExport.svg(reversedFrame())), "text")
    val rects = elements(parse(BufferExport.svg(reversedFrame())), "rect").filterNot(_.getAttribute("width") == "100%")
    assert(texts.map(t => t.getTextContent -> t.getAttribute("fill")) == Seq("a" -> "#1e1e1e", "b" -> "#090909"))
    assert(rects.map(_.getAttribute("fill")) == Seq("#010203", "#010203"))

  test("html reverse video swaps colours, painting a missing background in the page colour"):
    val html = BufferExport.html(reversedFrame())
    assert(html.contains("color:#1e1e1e;background:#010203"))
    assert(html.contains("color:#090909;background:#010203"))

  /** 2x1: reversed "a" with no background, then reversed "b" over `#090909`, both with foreground `#010203`. */
  private def reversedFrame(): Buffer =
    val buffer = Buffer(Rect(0, 0, 2, 1))
    buffer.setString(0, 0, "a", Style.fg(Color.Rgb(1, 2, 3)).reverse)
    buffer.setString(1, 0, "b", Style.fg(Color.Rgb(1, 2, 3)).withBg(Color.Rgb(9, 9, 9)).reverse)
    buffer

  test("svg writes dim as opacity and italic as font-style"):
    val buffer = Buffer(Rect(0, 0, 1, 1))
    buffer.setString(0, 0, "x", Style.Default.dim.italic)
    val text   = elements(parse(BufferExport.svg(buffer)), "text").head
    assert(text.getAttribute("opacity") == "0.6")
    assert(text.getAttribute("font-style") == "italic")

  test("html writes dim as opacity and italic as font-style"):
    val buffer = Buffer(Rect(0, 0, 1, 1))
    buffer.setString(0, 0, "x", Style.Default.dim.italic)
    val html   = BufferExport.html(buffer)
    assert(html.contains(";opacity:0.6"))
    assert(html.contains(";font-style:italic"))
