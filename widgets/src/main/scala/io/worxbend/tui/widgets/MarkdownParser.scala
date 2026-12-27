package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Alignment, CharWidth, Line, Span, Style, Text}
import io.worxbend.tui.widgets.lexers.ForwardSearch

import java.net.{URI, URISyntaxException}

/** A parsed document: prose lines are final; tables and list items are laid out once the width is known — an item so
  * that its wrapped rows can hang under its text, `lead` being the indentation and markers they hang under.
  */
private[widgets] enum MarkdownBlock:
  case Prose(line: Line)
  case Item(lead: Seq[Span], body: Seq[Span])
  case Table(header: Seq[Line], alignments: Seq[Alignment], rows: Seq[Seq[Line]])

private[widgets] object MarkdownParser:

  /** The whole document as [[Text]] at `width` — tables laid out to it, prose left for the paragraph to wrap. */
  def parse(
      source: String,
      theme: MarkdownTheme,
      options: MarkdownOptions,
      width: Int,
  ): Text =
    layout(blocks(source, theme, options), width, theme, options)

  def layout(blocks: Seq[MarkdownBlock], width: Int, theme: MarkdownTheme, options: MarkdownOptions): Text =
    Text(blocks.flatMap {
      case MarkdownBlock.Prose(line)                     => Seq(line)
      case MarkdownBlock.Item(lead, body)                => hanging(lead, body, width)
      case MarkdownBlock.Table(header, alignments, rows) =>
        MarkdownTable.lines(header, alignments, rows, width, theme, options.tableOverflow)
    })

  /** A list item wrapped to `width` with a hanging indent: the first row starts with the markers, every further row
    * with as many blank columns, so wrapped text lines up under the item's first word. An item whose markers leave no
    * room at all is left whole for the paragraph to wrap.
    */
  private def hanging(lead: Seq[Span], body: Seq[Span], width: Int): Seq[Line] =
    val leadWidth = lead.iterator.map(span => CharWidth.of(span.content)).sum
    val room      = width - leadWidth
    if width == Int.MaxValue || room <= 0 then Seq(Line(lead ++ body))
    else
      val rows = Paragraph.wrapLine(Line(body), room, WrapBlanks.DropAll)
      rows.zipWithIndex.map { (row, index) =>
        Line((if index == 0 then lead else Seq(Span.raw(" " * leadWidth))) ++ row.spans)
      }

  def blocks(source: String, theme: MarkdownTheme, options: MarkdownOptions): Vector[MarkdownBlock] =
    val raw   = Text.splitLines(source).toIndexedSeq
    val out   = Vector.newBuilder[MarkdownBlock]
    // Some(None) is an open fence no lexer claimed; Some(Some(lexer)) one that is highlighted
    var fence = Option.empty[Option[Lexer]]
    var lists = List.empty[Int]  // indents of the open list levels, innermost first
    var lexed = LexState.Initial // where the fence's lexer stands, carried from one fenced line to the next
    var index = 0
    while index < raw.size do
      val line = raw(index)
      if line.trim.startsWith("```") then
        fence = if fence.isDefined then None else Some(Lexer.among(options.lexers, line.trim.drop(3)))
        lexed = LexState.Initial
        lists = Nil
        out += MarkdownBlock.Prose(Line(Seq.empty))
        index += 1
      else
        fence match
          case Some(Some(lexer)) =>
            val result = lexer.highlightLine(line, theme.syntax, lexed)
            lexed = result.next
            out += MarkdownBlock.Prose(result.line)
            index += 1
          case Some(None)        =>
            out += MarkdownBlock.Prose(Line.styled(line, theme.code))
            index += 1
          case None              =>
            tableAt(raw, index, theme) match
              case Some((table, consumed)) =>
                out += table
                lists = Nil
                index += consumed
              case None                    =>
                val (rendered, open) = blockLine(line, lists, theme, options)
                out += rendered
                lists = open
                index += 1
    out.result()

  private def blockLine(
      raw: String,
      lists: List[Int],
      theme: MarkdownTheme,
      options: MarkdownOptions,
  ): (MarkdownBlock, List[Int]) =
    def prose(line: Line): MarkdownBlock = MarkdownBlock.Prose(line)
    val trimmed                          = raw.trim
    if trimmed.isEmpty then (prose(Line(Seq.empty)), lists) // a blank line between items keeps the list open
    else if trimmed.startsWith("###") then (prose(Line.styled(dropMarker(trimmed, '#'), theme.heading3)), Nil)
    else if trimmed.startsWith("##") then (prose(Line.styled(dropMarker(trimmed, '#'), theme.heading2)), Nil)
    else if trimmed.startsWith("#") then (prose(Line.styled(dropMarker(trimmed, '#'), theme.heading1)), Nil)
    else if trimmed.startsWith("> ") then (prose(Line.styled("▎ " + trimmed.drop(2), theme.quote)), Nil)
    else
      val indent = indentOf(raw)
      listItem(trimmed) match
        case Some(item) =>
          // pop the levels deeper than this item; an indent no open level has opens a new one
          val outer = lists.dropWhile(_ > indent)
          val open  = if outer.headOption.contains(indent) then outer else indent :: outer
          (itemLine(item, open.size - 1, theme, options), open)
        case None       => (prose(Line(inlineSpans(raw, theme))), if indent == 0 then Nil else lists)

  /** One list item, before nesting: its ordinal (`None` for a bullet), task state, and the text after the markers. */
  private final case class ListItem(ordinal: Option[String], task: Option[Boolean], rest: String)

  private def listItem(trimmed: String): Option[ListItem] =
    val digits                                = trimmed.takeWhile(_.isDigit)
    val marker: Option[(Option[String], Int)] =
      if trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") then Some((None, 2))
      else if digits.nonEmpty && trimmed.startsWith(digits + ". ") then Some((Some(digits + "."), digits.length + 2))
      else None
    marker.map { (ordinal, length) =>
      val body = trimmed.drop(length)
      val task =
        if body.startsWith("[ ] ") || body == "[ ]" then Some(false)
        else if body.startsWith("[x] ") || body.startsWith("[X] ") || body == "[x]" || body == "[X]" then Some(true)
        else None
      ListItem(ordinal, task, if task.isDefined then body.drop(4) else body)
    }

  private def itemLine(item: ListItem, level: Int, theme: MarkdownTheme, options: MarkdownOptions): MarkdownBlock =
    val indent  = " " * (math.max(0, options.listIndent) * level)
    val bullet  =
      if options.bullets.isEmpty then "•" else options.bullets(level % options.bullets.size)
    val markers = (item.ordinal, item.task) match
      case (Some(ordinal), Some(done)) => Seq(Span(ordinal + " ", theme.bullet), taskSpan(done, theme, options))
      case (Some(ordinal), None)       => Seq(Span(ordinal + " ", theme.bullet))
      case (None, Some(done))          => Seq(taskSpan(done, theme, options))
      case (None, None)                => Seq(Span(bullet + " ", theme.bullet))
    val lead    = if indent.isEmpty then markers else Span.raw(indent) +: markers
    MarkdownBlock.Item(lead, inlineSpans(item.rest, theme))

  private def taskSpan(done: Boolean, theme: MarkdownTheme, options: MarkdownOptions): Span =
    if done then Span(options.taskDone + " ", theme.taskDone) else Span(options.taskOpen + " ", theme.bullet)

  /** Leading indentation in columns, a tab counting as four. */
  private def indentOf(raw: String): Int =
    raw.iterator.takeWhile(c => c == ' ' || c == '\t').map(c => if c == '\t' then 4 else 1).sum

  private def dropMarker(text: String, marker: Char): String =
    text.dropWhile(_ == marker).stripLeading

  // ---- GFM tables ----

  private val AlignmentCell = """:?-+:?""".r

  /** Upper bounds for GFM table parsing so small untrusted inputs cannot cause massive empty-row cell amplification. */
  private[widgets] val MaxTableColumns: Int = 256
  private[widgets] val MaxTableCells: Int   = 100_000

  /** A table whose header row is at `index`, with how many source lines it spans, or `None` when there is none. */
  private def tableAt(raw: IndexedSeq[String], index: Int, theme: MarkdownTheme): Option[(MarkdownBlock, Int)] =
    if index + 1 >= raw.size || !raw(index).contains('|') then None
    else
      val header     = cells(raw(index))
      val alignments = cells(raw(index + 1))
      val columns    = header.size
      val isTable    =
        columns > 0 && columns <= MaxTableColumns &&
          alignments.size == columns && alignments.forall(AlignmentCell.matches)
      if !isTable then None
      else
        var bodyEnd   = index + 2
        while bodyEnd < raw.size && raw(bodyEnd).contains('|') && raw(bodyEnd).trim.nonEmpty do bodyEnd += 1
        val bodyCount = bodyEnd - (index + 2)
        if columns.toLong * (bodyCount.toLong + 1L) > MaxTableCells.toLong then None
        else
          def row(source: Seq[String]): Seq[Line] =
            source.padTo(columns, "").take(columns).map(cell => Line(inlineSpans(cell, theme)))
          val body                                = (index + 2 until bodyEnd).map(i => row(cells(raw(i))))
          val table                               = MarkdownBlock.Table(row(header), alignments.map(alignmentOf), body)
          Some((table, 2 + bodyCount))

  private def alignmentOf(cell: String): Alignment =
    if cell.startsWith(":") && cell.endsWith(":") && cell.length > 1 then Alignment.Center
    else if cell.endsWith(":") then Alignment.Right
    else Alignment.Left

  /** The cells of a table row: outer pipes are optional, `\|` is a literal pipe, every cell is trimmed. */
  private def cells(line: String): Seq[String] =
    val trimmed = line.trim
    val inner   = trimmed.stripPrefix("|")
    val body    = if inner.endsWith("|") && !inner.endsWith("\\|") then inner.dropRight(1) else inner
    val out     = Seq.newBuilder[String]
    val cell    = StringBuilder()
    var index   = 0
    while index < body.length do
      val c = body.charAt(index)
      if c == '\\' && index + 1 < body.length && body.charAt(index + 1) == '|' then
        cell += '|'
        index += 2
      else if c == '|' then
        out += cell.result().trim
        cell.clear()
        index += 1
      else
        cell += c
        index += 1
    out += cell.result().trim
    out.result()

  /** Inline scanner for `**strong**`, `*emphasis*`, and `` `code` ``; unclosed markers render literally. */
  private def inlineSpans(text: String, theme: MarkdownTheme): Seq[Span] =
    val spans  = Seq.newBuilder[Span]
    val plain  = StringBuilder()
    val cursor = InlineCursor(text)

    def flushPlain(): Unit =
      if plain.nonEmpty then
        spans += Span.raw(plain.result())
        plain.clear()

    var index = 0
    while index < text.length do
      styledRun(text, index, theme, cursor) match
        case Some((span, consumed)) =>
          flushPlain()
          spans += span
          index += consumed
        case None                   =>
          plain += text.charAt(index)
          index += 1
    flushPlain()
    spans.result()

  private val ProbeTheme = MarkdownTheme()

  /** Monotonic forward-search cursors for one line so repeated unclosed markers stay O(N). */
  private[widgets] final class InlineCursor(text: String):
    val openBracket: ForwardSearch  = ForwardSearch(text, "[")
    val closeBracket: ForwardSearch = ForwardSearch(text, "]")
    val linkMiddle: ForwardSearch   = ForwardSearch(text, "](")
    val closeParen: ForwardSearch   = ForwardSearch(text, ")")
    val doubleStar: ForwardSearch   = ForwardSearch(text, "**")
    val singleStar: ForwardSearch   = ForwardSearch(text, "*")
    val backtick: ForwardSearch     = ForwardSearch(text, "`")

  /** How many chars the complete styled run at `index` spans, or `None` when there is none — the parser's own answer,
    * which is what [[MarkdownSanitizer]] needs to tell an unclosed marker from one the parser already accepts.
    */
  def runLengthAt(text: String, index: Int): Option[Int] =
    runLengthAt(text, index, InlineCursor(text))

  def runLengthAt(text: String, index: Int, cursor: InlineCursor): Option[Int] =
    styledRun(text, index, ProbeTheme, cursor).map((_, length) => length)

  /** `url` when its scheme is in the safe terminal hyperlink allowlist (`http`, `https`, `mailto`), otherwise `None`.
    * Prevents untrusted Markdown (e.g. streamed LLM output) from smuggling `file://`, `smb://`, `ssh://`, or
    * `javascript:` URIs into terminal OSC 8 hyperlinks.
    */
  private[widgets] def safeLinkUrl(url: String): Option[String] =
    val scheme =
      try Option(new URI(url).getScheme)
      catch case _: URISyntaxException => None
    scheme
      .filter(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https") || s.equalsIgnoreCase("mailto"))
      .map(_ => url)

  /** A styled run starting exactly at `index`, with how many chars it consumed, or `None`. */
  private def styledRun(
      text: String,
      index: Int,
      theme: MarkdownTheme,
      cursor: InlineCursor,
  ): Option[(Span, Int)] =
    if index < 0 || index >= text.length then None
    else
      linkRun(text, index, theme, cursor)
        .orElse(styled(text, index, "**", theme.strong, cursor.doubleStar))
        .orElse(styled(text, index, "*", theme.emphasis, cursor.singleStar))
        .orElse(styled(text, index, "`", theme.code, cursor.backtick))

  /** `delimiter`-wrapped text at `index` as one span in `style` — the shared shape of the strong/emphasis/code runs.
    */
  private def styled(
      text: String,
      index: Int,
      delimiter: String,
      style: Style,
      search: ForwardSearch,
  ): Option[(Span, Int)] =
    delimited(text, index, delimiter, search).map((content, consumed) => (Span(content, style), consumed))

  /** `[label](url)`: the label renders link-styled, attaching the OSC 8 target only for allowlisted URI schemes. */
  private def linkRun(
      text: String,
      index: Int,
      theme: MarkdownTheme,
      cursor: InlineCursor,
  ): Option[(Span, Int)] =
    if text.charAt(index) != '[' then None
    else
      val closeBracket = cursor.closeBracket.from(index + 1)
      val close        = cursor.linkMiddle.from(index + 1)
      val end          = if close < 0 || closeBracket != close then -1 else cursor.closeParen.from(close + 2)
      val nextOpen     = if close <= index + 1 then -1 else cursor.openBracket.from(index + 1)
      if close <= index + 1 || closeBracket != close || end <= close + 2 || (nextOpen >= 0 && nextOpen < close) then
        None
      else
        val label = text.slice(index + 1, close)
        val url   = text.slice(close + 2, end)
        val style = safeLinkUrl(url).fold(theme.link.withoutLink)(theme.link.withLink)
        Some((Span(label, style), end + 1 - index))

  /** Non-empty text between `marker` at `index` and its next occurrence. */
  private def delimited(text: String, index: Int, marker: String, search: ForwardSearch): Option[(String, Int)] =
    if !text.startsWith(marker, index) then None
    else
      val contentStart = index + marker.length
      val end          = search.from(contentStart)
      if end <= contentStart then None
      else Some((text.slice(contentStart, end), end + marker.length - index))
