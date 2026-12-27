package io.worxbend.tui.core

import java.net.{URI, URISyntaxException}

/** What an export of a [[Buffer]] looks like: the typeface and cell geometry of the picture, the palette named colours
  * resolve through, the colours a cell with no colour of its own is painted in, and a title.
  *
  * `cellWidth`/`cellHeight` are pixels per terminal cell in the SVG; the HTML and ANSI forms carry no geometry and
  * ignore them. `foreground`/`background` stand in for `Color.Reset` and for a cell that names no colour — the two
  * things a terminal would paint from its own theme. `title` becomes the SVG `<title>` and the HTML document title, and
  * is omitted from both when empty. `ansiColors` is the colour policy of the two ANSI forms only (the default keeps
  * every colour in its own spelling; `terminal.ColorDepth.ansiColors` gives the policy of a terminal depth). Every
  * field keeps the value the bare `ExportOptions()` would have, so a caller sets only what differs.
  */
final case class ExportOptions(
    font: String = ExportOptions.DefaultFont,
    cellWidth: Int = 9,
    cellHeight: Int = 18,
    palette: ExportPalette = ExportPalette.Default,
    foreground: Color = ExportOptions.DefaultForeground,
    background: Color = ExportOptions.DefaultBackground,
    title: String = "",
    ansiColors: AnsiColors = AnsiColors.TrueColor,
)

object ExportOptions:

  /** A monospace stack that falls back gracefully: the browser picks the first installed face. */
  val DefaultFont: String = "'JetBrains Mono', 'Fira Code', Menlo, Consolas, 'DejaVu Sans Mono', monospace"

  /** The text colour of a bare `ExportOptions()`, and what a `foreground` of `Color.Reset` falls back to. */
  private[core] val DefaultForeground: Color = Color.Rgb(0xd4, 0xd4, 0xd4)

  /** The page colour of a bare `ExportOptions()`, and what a `background` of `Color.Reset` falls back to. */
  private[core] val DefaultBackground: Color = Color.Rgb(0x1e, 0x1e, 0x1e)

/** Pure renderings of a [[Buffer]] into files a person can open without a terminal: an SVG picture, an HTML page and an
  * ANSI text dump.
  *
  * All three keep colours, text attributes and wide glyphs. ANSI keeps every OSC 8 link. SVG and HTML write an `href`
  * only for an `http` or `https` URL, and HTML replaces SGR-hidden characters with spaces so the secret is not in the
  * file. They are the substrate for documentation screenshots that cannot drift from the code (render the real widget,
  * write the SVG), for the visual diff a styled golden fixture reports, and for "export what is on screen" commands.
  * Everything here is a function of its arguments and allocates only the string it returns, so it may be called from
  * any thread — including, for a frame snapshot, off the render thread.
  *
  * The ANSI forms write each colour in its own natural SGR spelling (named colours as `30`–`37`/`90`–`97`, indexed as
  * `38;5;n`, RGB as `38;2;r;g;b`) rather than resolving it through the palette, so the colours survive a round trip
  * through a parser; the palette decides only how the SVG and HTML paint them. Both go through `SgrCodec` under an
  * [[AnsiColors]] policy — the very codec and policy the terminal's frame encoder writes with, so an export at a depth
  * holds the bytes the terminal would have been sent.
  */
object BufferExport:

  /** An SVG picture of `buffer`: one `<text>` per run of same-styled cells, a wide grapheme in a run of its own
    * spanning two columns, a background `<rect>` under every run with a background colour, and an `<a href>` around
    * every linked run. The picture is `area.width * cellWidth` by `area.height * cellHeight` pixels.
    */
  def svg(buffer: Buffer, options: ExportOptions = ExportOptions()): String =
    val cellWidth  = math.max(1, options.cellWidth)
    val cellHeight = math.max(1, options.cellHeight)
    val width      = buffer.area.width.toLong * cellWidth.toLong
    val height     = buffer.area.height.toLong * cellHeight.toLong
    val fontSize   = math.max(1L, math.round(cellHeight * 0.72))
    val layout     = SvgLayout(
      buffer.area,
      cellWidth.toLong,
      cellHeight.toLong,
      math.round(cellHeight * 0.75),
    )
    val out        = StringBuilder()
    out ++= s"""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height""""
    out ++= s""" font-family="${escapeXml(sanitizeCssFont(options.font))}" font-size="$fontSize">\n"""
    if options.title.nonEmpty then out ++= s"  <title>${escapeXml(options.title)}</title>\n"
    out ++= s"""  <rect width="100%" height="100%" fill="${hex(resolveBackground(options))}"/>\n"""
    val rects      = StringBuilder()
    val texts      = StringBuilder()
    segments(buffer).foreach { run =>
      val painted = Painted(run.style, options)
      appendSvgBackground(rects, run, painted, layout)
      appendSvgText(texts, run, painted, layout)
    }
    if rects.nonEmpty then out ++= "  <g>\n" ++= rects ++= "  </g>\n"
    out ++= "  <g>\n" ++= texts ++= "  </g>\n</svg>\n"
    out.result()

  private final case class SvgLayout(area: Rect, cellWidth: Long, cellHeight: Long, baseline: Long):
    def xOf(column: Int): Long = (column.toLong - area.x.toLong) * cellWidth
    def yOf(row: Int): Long    = (row.toLong - area.y.toLong) * cellHeight

  private def appendSvgBackground(
      out: StringBuilder,
      run: Segment,
      painted: Painted,
      layout: SvgLayout,
  ): Unit =
    painted.background.foreach { color =>
      val x     = layout.xOf(run.x)
      val y     = layout.yOf(run.y)
      val width = run.columns.toLong * layout.cellWidth
      out ++= s"""  <rect x="$x" y="$y" width="$width" height="${layout.cellHeight}" fill="${hex(color)}"/>\n"""
    }

  private def appendSvgText(
      out: StringBuilder,
      run: Segment,
      painted: Painted,
      layout: SvgLayout,
  ): Unit =
    val shown = if painted.decoration.nonEmpty then padded(run) else run.text
    if shown.nonEmpty && !painted.hidden then
      val x          = layout.xOf(run.x)
      val y          = layout.yOf(run.y) + layout.baseline
      val textWidth  = CharWidth.of(shown).toLong * layout.cellWidth
      val attributes = StringBuilder()
      attributes ++= s""" x="$x" y="$y" textLength="$textWidth" lengthAdjust="spacingAndGlyphs""""
      attributes ++= s""" fill="${hex(painted.foreground)}" xml:space="preserve""""
      appendStyleAttributes(attributes, painted, StyleAttributeFormat.Xml)
      val text       = s"<text${attributes.result()}>${escapeXml(shown)}</text>"
      out ++= "    "
      out ++= wrapWebLink(text, run.style.link, "")
      out += '\n'

  /** An HTML document showing `buffer` in a `<pre>`: one `<span>` per run of same-styled cells carrying inline CSS, an
    * `<a href>` around every linked run, rows separated by newlines. Wide graphemes need no special treatment here —
    * the browser's monospace font gives them two columns on its own.
    */
  def html(buffer: Buffer, options: ExportOptions = ExportOptions()): String =
    val out = StringBuilder()
    out ++= "<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n"
    if options.title.nonEmpty then out ++= s"<title>${escapeXml(options.title)}</title>\n"
    out ++= "</head>\n<body>\n"
    out ++= s"""<pre style="background:${hex(resolveBackground(options))};"""
    out ++= s"""color:${hex(resolveForeground(options))};font-family:${escapeXml(sanitizeCssFont(options.font))};"""
    out ++= s"""line-height:1.2;padding:1em;margin:0">"""
    var y   = buffer.area.y
    segments(buffer).foreach { run =>
      if run.y != y then
        out += '\n'
        y = run.y
      val painted = Painted(run.style, options)
      // Every cell occupies its column, including gaps between differently styled runs. A hidden run keeps that
      // width as spaces: `visibility:hidden` would still leave the characters in the file.
      val text    = if painted.hidden then " " * run.columns else padded(run)
      if text.nonEmpty then
        val css  = StringBuilder()
        css ++= s"color:${hex(painted.foreground)}"
        painted.background.foreach(color => css ++= s";background:${hex(color)}")
        appendStyleAttributes(css, painted, StyleAttributeFormat.Css)
        if painted.hidden then css ++= ";visibility:hidden"
        val span = s"""<span style="${css.result()}">${escapeXml(text)}</span>"""
        out ++= wrapWebLink(span, run.style.link, """ style="color:inherit"""")
    }
    out ++= "</pre>\n</body>\n</html>\n"
    out.result()

  private enum StyleAttributeFormat(val prefix: String, val assign: String, val suffix: String):
    case Xml extends StyleAttributeFormat(" ", "=\"", "\"")
    case Css extends StyleAttributeFormat(";", ":", "")

  private def appendStyleAttributes(
      out: StringBuilder,
      painted: Painted,
      format: StyleAttributeFormat,
  ): Unit =
    def appendAttr(name: String, value: String): Unit =
      out ++= format.prefix ++= name ++= format.assign ++= value ++= format.suffix
    if painted.bold then appendAttr("font-weight", "bold")
    if painted.italic then appendAttr("font-style", "italic")
    if painted.dim then appendAttr("opacity", "0.6")
    painted.decoration.foreach(appendAttr("text-decoration", _))

  private def wrapWebLink(content: String, link: Option[String], extraAttrs: String): String =
    link.flatMap(webHref).fold(content)(url => s"""<a href="${escapeXml(url)}"$extraAttrs>$content</a>""")

  /** `buffer` as styled ANSI text, one row per line with every column written — trailing blanks included, so the
    * frame's width survives a round trip through a parser. Each run of same-styled cells is preceded by one absolute
    * SGR sequence (a reset followed by the whole style), every row ends with a bare reset, and a linked run is wrapped
    * in OSC 8. There is no cursor movement in it at all: this is text to print or to save, not a frame to flush.
    */
  def ansi(buffer: Buffer, options: ExportOptions = ExportOptions()): String =
    val out = StringBuilder()
    var y   = buffer.area.y
    segments(buffer).foreach { run =>
      if run.y != y then
        out ++= AnsiReset
        out += '\n'
        y = run.y
      out ++= SgrCodec.absolute(run.style, options.ansiColors)
      run.style.link.foreach(url => out ++= TerminalText.linkOpen(url))
      out ++= padded(run)
      if run.style.link.isDefined then out ++= TerminalText.LinkClose
    }
    out ++= AnsiReset
    out.result()

  /** `buffer` as styled text to be *printed*, rows separated by newlines — what print mode and a no-TTY run write, and
    * what `terminal.FrameEncoder.encodeLines` answers.
    *
    * Unlike [[ansi]] it is shaped for a scrollback rather than for a round trip. Style is written as a delta from the
    * terminal's default rather than as the absolute, reset-first form — so a style that renders identically to the
    * default under `colors` writes *nothing*, and with `emitsColor` off a frame whose styles are colour-only comes out
    * as plain text with no escape sequence in it (what `NO_COLOR` asks for). Rows end with a style reset exactly when
    * they emitted a style. Trailing cells that would not be visible — blank, no background under `colors`, no
    * underline, reverse or strikethrough — are dropped, so a scrollback line's background does not run to the window's
    * edge. Continuation columns of a wide grapheme are skipped, and a symbol carrying a control code is written as a
    * blank. Pure; callable from any thread.
    */
  def ansiLines(buffer: Buffer, colors: AnsiColors = AnsiColors.TrueColor): String =
    val rows = Vector.newBuilder[String]
    var y    = buffer.area.y
    while y < buffer.area.bottom do
      rows += ansiLine(buffer, y, colors)
      y += 1
    rows.result().mkString("\n")

  /** One row of [[ansiLines]]: delta-styled from the default, reset at the end only when a style was emitted. */
  private def ansiLine(buffer: Buffer, y: Int, colors: AnsiColors): String =
    val end = lastVisibleColumn(buffer, y, colors)
    if end < buffer.area.x then ""
    else
      val body                        = StringBuilder()
      var currentStyle: Style         = Style.Default
      var currentLink: Option[String] = None
      var styled                      = false
      var x                           = buffer.area.x
      while x <= end do
        if !buffer.isContinuation(x, y) then
          val cell = buffer.get(x, y)
          if !((cell.style eq currentStyle) || cell.style == currentStyle) then
            val delta = SgrCodec.delta(currentStyle, cell.style, colors)
            if delta.nonEmpty then
              body ++= delta
              styled = true
            currentStyle = cell.style
          currentLink = carryLink(body, currentLink, cell.style.link)
          body ++= TerminalText.guardedSymbol(cell.symbol)
        x += 1
      carryLink(body, currentLink, None)
      if styled then body ++= AnsiReset
      body.result()

  /** The rightmost column of row `y` a reader could see under `colors`, or one less than the row's first column when
    * nothing in the row is visible.
    */
  private def lastVisibleColumn(buffer: Buffer, y: Int, colors: AnsiColors): Int =
    var last = buffer.area.x - 1
    var x    = buffer.area.x
    while x < buffer.area.right do
      val cell = buffer.get(x, y)
      if !buffer.isContinuation(x, y) && (!cell.isBlank || blankIsVisible(cell.style, colors)) then last = x
      x += 1
    last

  private def blankIsVisible(style: Style, colors: AnsiColors): Boolean =
    (colors.emitsColor && style.bg.exists(_ != Color.Reset)) ||
      style.modifiers.hasAny(Modifiers.Reverse | Modifiers.Underline | Modifiers.CrossedOut) ||
      style.underlineDrawsOnBlank

  /** Emits the OSC-8 transitions that carry the hyperlink state from `open` to `next`, and answers `next`. */
  private def carryLink(body: StringBuilder, open: Option[String], next: Option[String]): Option[String] =
    if next != open then
      if open.nonEmpty then body ++= TerminalText.LinkClose
      next.foreach(url => body ++= TerminalText.linkOpen(url))
    next

  private val AnsiReset = "\u001b[0m"

  /** One maximal horizontal run of cells sharing a [[Style]], with the continuation column of a wide grapheme folded
    * into the run's `columns` and a wide grapheme always in a run of its own. `text` has trailing blanks stripped;
    * `columns` still counts them, so a background run keeps its full extent.
    */
  private final case class Segment(x: Int, y: Int, columns: Int, text: String, style: Style)

  private def segments(buffer: Buffer): Seq[Segment] =
    val runs = Seq.newBuilder[Segment]
    var y    = buffer.area.y
    while y < buffer.area.bottom do
      appendRowSegments(buffer, y, runs)
      y += 1
    runs.result()

  private def appendRowSegments(
      buffer: Buffer,
      y: Int,
      runs: scala.collection.mutable.Builder[Segment, Seq[Segment]],
  ): Unit =
    @scala.annotation.tailrec
    def extend(col: Int, style: Style, text: StringBuilder): Int =
      if col >= buffer.area.right then col
      else
        val cell = buffer.get(col, y)
        if cell.style != style || buffer.isContinuation(col + 1, y) then col
        else
          text ++= TerminalText.guardedSymbol(cell.symbol)
          extend(col + 1, style, text)

    var x = buffer.area.x
    while x < buffer.area.right do
      val start = x
      val first = buffer.get(start, y)
      val text  = StringBuilder()
      text ++= TerminalText.guardedSymbol(first.symbol)
      x =
        if buffer.isContinuation(start + 1, y) then
          // a wide grapheme is a run of its own: its one <text> spans both columns and nothing joins it
          start + 2
        else extend(start + 1, first.style, text)
      runs += Segment(start, y, x - start, trimTrailingBlanks(text.result()), first.style)

  /** The run's text with its trailing blanks restored — by display width, not character count, so a two-column grapheme
    * in a one-cell run gets no blank after it.
    */
  private def padded(run: Segment): String =
    run.text + " " * math.max(0, run.columns - CharWidth.of(run.text))

  private def trimTrailingBlanks(text: String): String =
    var end = text.length
    while end > 0 && text.charAt(end - 1) == ' ' do end -= 1
    text.take(end)

  /** A style resolved against the export options: concrete colours with reverse video applied, and the attribute flags
    * the SVG and HTML forms spell out.
    */
  private final case class Painted(
      foreground: Rgb,
      background: Option[Rgb],
      bold: Boolean,
      italic: Boolean,
      dim: Boolean,
      hidden: Boolean,
      decoration: Option[String],
  )

  private object Painted:
    def apply(style: Style, options: ExportOptions): Painted =
      val fg         =
        style.fg.filter(_ != Color.Reset).map(options.palette.rgb).getOrElse(resolveForeground(options))
      val bg         = style.bg.filter(_ != Color.Reset).map(options.palette.rgb)
      val reversed   = style.modifiers.hasAny(Modifiers.Reverse)
      val foreground = if reversed then bg.getOrElse(resolveBackground(options)) else fg
      val background = if reversed then Some(fg) else bg
      val underlined = style.modifiers.hasAny(Modifiers.Underline) || style.underlineDrawsOnBlank
      val crossedOut = style.modifiers.hasAny(Modifiers.CrossedOut)
      val decoration = (underlined, crossedOut) match
        case (true, true)   => Some("underline line-through")
        case (true, false)  => Some("underline")
        case (false, true)  => Some("line-through")
        case (false, false) => None
      Painted(
        foreground,
        background,
        bold = style.modifiers.hasAny(Modifiers.Bold),
        italic = style.modifiers.hasAny(Modifiers.Italic),
        dim = style.modifiers.hasAny(Modifiers.Dim),
        hidden = style.modifiers.hasAny(Modifiers.Hidden),
        decoration = decoration,
      )

  /** The export's text colour. A `Color.Reset` there means the default foreground, which the palette never sees. */
  private def resolveForeground(options: ExportOptions): Rgb =
    resolveRole(options, options.foreground, ExportOptions.DefaultForeground)

  /** The export's page colour. A `Color.Reset` there means the default background, never the foreground. */
  private def resolveBackground(options: ExportOptions): Rgb =
    resolveRole(options, options.background, ExportOptions.DefaultBackground)

  private def resolveRole(options: ExportOptions, color: Color, fallback: Color): Rgb =
    options.palette.rgb(if color == Color.Reset then fallback else color)

  private def hex(rgb: Rgb): String =
    f"#${rgb.r}%02x${rgb.g}%02x${rgb.b}%02x"

  /** `url` when its scheme is `http` or `https`, otherwise none. Any other scheme is dropped rather than written into
    * an `href`: XML escaping does not stop `javascript:` or `data:` from running when the file is opened.
    */
  private def webHref(url: String): Option[String] =
    val scheme =
      try Option(new URI(url).getScheme)
      catch case _: URISyntaxException => None
    scheme.filter(name => name.equalsIgnoreCase("http") || name.equalsIgnoreCase("https")).map(_ => url)

  /** Validates a `font-family` stack for inline CSS context, falling back to [[ExportOptions.DefaultFont]] when it
    * contains CSS declaration/rule delimiters or control characters that could inject extra properties (`url(...)`).
    */
  private def sanitizeCssFont(font: String): String =
    val trimmed = font.trim
    val safe    = trimmed.nonEmpty && trimmed.forall { c =>
      !TerminalText.isControl(c) && !TerminalText.isBidiControl(c.toInt) &&
      c != ';' && c != ':' && c != '{' && c != '}' && c != '(' && c != ')' && c != '\\' && c != '<' && c != '>'
    }
    if safe then trimmed else ExportOptions.DefaultFont

  /** Escapes XML special characters and drops code points that XML 1.0 forbids (C0 controls other than tab/LF/CR,
    * unpaired surrogates, `U+FFFE`, `U+FFFF`) and Unicode bidi overrides so exports always parse as valid XML/SVG.
    */
  private def escapeXml(text: String): String =
    val out   = StringBuilder()
    var index = 0
    while index < text.length do
      val c = text.charAt(index)
      if Character.isHighSurrogate(c) then
        if index + 1 < text.length && Character.isLowSurrogate(text.charAt(index + 1)) then
          out += c
          out += text.charAt(index + 1)
          index += 2
        else index += 1
      else if Character.isLowSurrogate(c) then index += 1
      else
        c match
          case '&'                                                                        => out ++= "&amp;"
          case '<'                                                                        => out ++= "&lt;"
          case '>'                                                                        => out ++= "&gt;"
          case '"'                                                                        => out ++= "&quot;"
          case '\''                                                                       => out ++= "&#39;"
          case other if isValidXmlChar(other) && !TerminalText.isBidiControl(other.toInt) => out += other
          case _                                                                          => ()
        index += 1
    out.result()

  private def isValidXmlChar(c: Char): Boolean =
    c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c <= 0xd7ff) || (c >= 0xe000 && c <= 0xfffd)
