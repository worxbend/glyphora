package io.worxbend.tui.widgets.lexers

import java.util.Locale

import io.worxbend.tui.core.Line
import io.worxbend.tui.widgets.{LexedLine, LexState, Lexer, SyntaxTheme}

/** YAML, line by line: `key:` mapping keys as `variable`, quoted scalars as `string`, numbers, the literal words
  * (`true`, `null`, `~`, …) as `keyword`, `&anchor`/`*alias` as `function`, document markers and block-scalar
  * indicators as `keyword`, and `#` comments.
  *
  * Three constructs carry across lines through the [[LexState]]: a '''block scalar''' (`key: |` or `>`), whose lines —
  * every one indented deeper than its key, blank ones included — are one `string`, a `#` or a `:` in them included; a
  * '''quoted scalar''' whose closing quote is on a later line; and a '''flow collection''' (`{a: 1, b: [x, y]}`),
  * inside which keys, numbers, literals and strings are highlighted as they are outside it, across as many lines as it
  * spans.
  */
private[widgets] object YamlLexer extends Lexer:
  import LexerSupport.*

  val name: String         = "yaml"
  val aliases: Set[String] = Set("yaml", "yml")

  private val Literals = Set("true", "false", "null", "yes", "no", "on", "off", "~")

  private val Block = "yaml-block"
  private val Flow  = "yaml-flow"

  def highlightLine(line: String, theme: SyntaxTheme): Line = highlightLine(line, theme, LexState.Initial).line

  override def highlightLine(line: String, theme: SyntaxTheme, state: LexState): LexedLine =
    val sink   = SpanSink(theme)
    val indent = scanWhile(line, 0, _ == ' ')
    val next   = state.open match
      case Block if line.isBlank || indent > state.indent =>
        sink.plainText(line.take(indent))
        sink.emit(line.drop(indent), theme.string)
        state
      case "\"" | "'"                                     =>
        val quote = state.open.charAt(0)
        val close = closingQuote(line, 0, quote)
        if close < 0 then
          sink.emit(line, theme.string)
          state
        else
          sink.emit(line.take(close + 1), theme.string)
          value(line, close + 1, indent, state.depth, sink, theme)
      case Flow                                           => value(line, 0, indent, state.depth, sink, theme)
      case _                                              => plainLine(line, indent, sink, theme)
    LexedLine(sink.result(), next)

  /** A line that starts outside every multi-line construct. */
  private def plainLine(line: String, indent: Int, sink: SpanSink, theme: SyntaxTheme): LexState =
    val n = line.length
    var i = indent
    sink.plainText(line.take(indent))
    if indent == 0 && (line.startsWith("---") || line.startsWith("...")) && line.drop(3).isBlank then
      sink.emit(line, theme.keyword)
      LexState.Initial
    else
      // sequence markers, possibly nested: `- - item`
      while i < n && line.charAt(i) == '-' && (i + 1 == n || line.charAt(i + 1) == ' ') do
        val end = scanWhile(line, i + 1, _ == ' ')
        sink.plainText(line.slice(i, end))
        i = end
      keyEnd(line, i, inFlow = false) match
        case Some(colon) =>
          sink.emit(line.slice(i, colon), theme.variable)
          sink.plainChar(':')
          value(line, colon + 1, indent, 0, sink, theme)
        case None        => value(line, i, indent, 0, sink, theme)

  /** The index of the `:` closing a mapping key that starts at `start`, if the line has one there. Inside a flow
    * collection a key also ends before `,`, `]` or `}` can, so `[a, b: 1]` keys only `b`.
    */
  private def keyEnd(line: String, start: Int, inFlow: Boolean): Option[Int] =
    if start >= line.length || line.charAt(start) == '#' || line.charAt(start) == '{' || line.charAt(start) == '['
    then None
    else
      val first    = line.charAt(start)
      val afterKey =
        if first == '"' || first == '\'' then
          val close = closingQuote(line, start + 1, first)
          if close < 0 then line.length else close + 1
        else scanWhile(line, start, c => c != ':' && c != '#' && !(inFlow && isFlowPunctuation(c)))
      val isColon  = afterKey < line.length && line.charAt(afterKey) == ':'
      val isKey    = isColon && (afterKey + 1 == line.length || line.charAt(afterKey + 1) == ' ')
      Option.when(isKey && afterKey > start)(afterKey)

  private def isFlowPunctuation(c: Char): Boolean = c == ',' || c == '[' || c == ']' || c == '{' || c == '}'

  /** Lexes the rest of a line from `start` as a value, `depth` flow collections deep; answers the state it ends in.
    * `indent` is the line's own indentation, which a block scalar opened here remembers.
    */
  private def value(line: String, start: Int, indent: Int, depth: Int, sink: SpanSink, theme: SyntaxTheme): LexState =
    val n        = line.length
    var i        = start
    var nested   = depth
    var state    = Option.empty[LexState]
    val comments = ForwardSearch(line, " #")
    while i < n && state.isEmpty do
      val c = line.charAt(i)
      if c == ' ' || (c == ',' && nested > 0) then
        sink.plainChar(c)
        i += 1
      else if c == '#' && (i == 0 || prevChar(line, i) == ' ') then
        sink.emit(line.drop(i), theme.comment)
        i = n
      else if c == '{' || c == '[' then
        nested += 1
        sink.plainChar(c)
        i += 1
      else if (c == '}' || c == ']') && nested > 0 then
        nested -= 1
        sink.plainChar(c)
        i += 1
      else if nested > 0 && c == ':' && (i + 1 == n || line.charAt(i + 1) == ' ') then
        sink.plainChar(':')
        i += 1
      else if (c == '"' || c == '\'') && !(nested > 0 && keyEnd(line, i, inFlow = true).isDefined) then
        quoted(line, i, c, nested, sink, theme) match
          case Right(next) => i = next
          case Left(open)  =>
            state = Some(open)
            i = n
      else if (c == '&' || c == '*') && i + 1 < n && line.charAt(i + 1) != ' ' then
        i = anchor(line, i, nested, sink, theme)
      else if nested == 0 && isBlockIndicator(line, i, c) then
        sink.emit(line.slice(i, n), theme.keyword)
        state = Some(LexState(Block, indent = indent))
        i = n
      else i = keyOrScalar(line, i, comments, nested, sink, theme)
    state.getOrElse(if nested > 0 then LexState(Flow, depth = nested) else LexState.Initial)

  /** Emits the string opened by quote `c` at `start`. `Right` is the index past its closing quote; `Left` is the state
    * an unterminated string carries onto the next line, `nested` flow collections deep.
    */
  private def quoted(
      line: String,
      start: Int,
      c: Char,
      nested: Int,
      sink: SpanSink,
      theme: SyntaxTheme,
  ): Either[LexState, Int] =
    val close = closingQuote(line, start + 1, c)
    if close < 0 then
      sink.emit(line.drop(start), theme.string)
      Left(LexState(c.toString, depth = nested))
    else
      sink.emit(line.slice(start, close + 1), theme.string)
      Right(close + 1)

  /** Emits the `&anchor` or `*alias` at `start`, which ends at a space or, inside a flow collection, at its
    * punctuation; answers the index past it.
    */
  private def anchor(line: String, start: Int, nested: Int, sink: SpanSink, theme: SyntaxTheme): Int =
    val end = scanWhile(line, start, ch => ch != ' ' && !(nested > 0 && isFlowPunctuation(ch)))
    sink.emit(line.slice(start, end), theme.function)
    end

  /** A `|` or `>` followed only by chomping and indentation indicators opens a block scalar. */
  private def isBlockIndicator(line: String, at: Int, c: Char): Boolean =
    (c == '|' || c == '>') && line.drop(at + 1).trim.forall(ch => ch == '-' || ch == '+' || ch.isDigit)

  /** Emits a flow mapping's key and colon, or else a plain scalar; answers the index past what it emitted. */
  private def keyOrScalar(
      line: String,
      start: Int,
      comments: ForwardSearch,
      nested: Int,
      sink: SpanSink,
      theme: SyntaxTheme,
  ): Int =
    keyEnd(line, start, inFlow = nested > 0) match
      case Some(colon) if nested > 0 =>
        sink.emit(line.slice(start, colon), theme.variable)
        sink.plainChar(':')
        colon + 1
      case _                         => plainScalar(line, start, comments, nested, sink, theme)

  /** Emits a plain scalar, styled as a keyword or a number when its trimmed text is one; trailing spaces stay plain. */
  private def plainScalar(
      line: String,
      start: Int,
      comments: ForwardSearch,
      nested: Int,
      sink: SpanSink,
      theme: SyntaxTheme,
  ): Int =
    val end    = scalarEnd(line, start, comments, inFlow = nested > 0)
    val scalar = line.slice(start, end)
    val word   = scalar.stripTrailing
    val style  =
      if Literals.contains(word.toLowerCase(Locale.ROOT)) then Some(theme.keyword)
      else if word.toDoubleOption.isDefined then Some(theme.number)
      else None
    style match
      case Some(tokenStyle) =>
        sink.emit(word, tokenStyle)
        sink.plainText(scalar.drop(word.length))
      case None             => sink.plainText(scalar)
    math.max(end, start + 1)

  /** A plain scalar runs to the end of the line or to a ` #` comment — and, inside a flow collection, to the `,`, `]`
    * or `}` that ends it. `comments` is shared across the line, so a long flow sequence finds its comment once.
    */
  private def scalarEnd(line: String, start: Int, comments: ForwardSearch, inFlow: Boolean): Int =
    val comment = comments.from(start)
    val limit   = if comment < 0 then line.length else comment + 1
    if !inFlow then limit else math.min(limit, scanWhile(line, start, c => !isFlowPunctuation(c)))

  /** The index of the quote closing a `quote`-quoted scalar, scanning from `from`, or `-1` when the line does not close
    * it. A double-quoted scalar escapes with a backslash; a single-quoted one by doubling the quote.
    */
  private def closingQuote(line: String, from: Int, quote: Char): Int =
    var i     = from
    var close = -1
    while close < 0 && i < line.length do
      val c = line.charAt(i)
      if quote == '"' && c == '\\' then i += 2
      else if c == quote && quote == '\'' && i + 1 < line.length && line.charAt(i + 1) == '\'' then i += 2
      else if c == quote then close = i
      else i += 1
    close
