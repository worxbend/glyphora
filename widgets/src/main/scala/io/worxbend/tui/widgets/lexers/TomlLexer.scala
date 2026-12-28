package io.worxbend.tui.widgets.lexers

import io.worxbend.tui.core.Line
import io.worxbend.tui.widgets.{LexedLine, LexState, Lexer, SyntaxTheme}

/** TOML, line by line: `#` comments, `[table]` and `[[array.of.tables]]` headers as `function`, bare/dotted/quoted keys
  * as `variable`, single- and multi-line basic (`"""`) and literal (`'''`) strings as `string` (multi-line strings
  * carry across lines via [[LexState]]), booleans (`true`/`false`) as `keyword`, and integers, floats, hex/oct/bin
  * literals, `inf`/`nan`, and ISO dates/times as `number`.
  *
  * Strictly linear-time, single pass over each line, zero regex.
  */
private[widgets] object TomlLexer extends Lexer:
  import LexerSupport.*

  val name: String         = "toml"
  val aliases: Set[String] = Set("toml")

  private val Booleans = Set("true", "false")
  private val Specials = Set("inf", "nan")

  def highlightLine(line: String, theme: SyntaxTheme): Line = highlightLine(line, theme, LexState.Initial).line

  override def highlightLine(line: String, theme: SyntaxTheme, state: LexState): LexedLine =
    val sink = SpanSink(theme)
    val n    = line.length
    var i    = 0
    var next = LexState.Initial

    def scanMultilineBasic(from: Int): Int =
      var j      = from
      var closed = false
      while j < n && !closed do
        val c = line.charAt(j)
        if c == '\\' then j = math.min(n, j + 2)
        else if line.startsWith("\"\"\"", j) then
          closed = true
          j += 3
        else j += 1
      if !closed then next = LexState("\"\"\"")
      j

    def scanMultilineLiteral(from: Int): Int =
      val at = line.indexOf("'''", from)
      if at < 0 then
        next = LexState("'''")
        n
      else at + 3

    def scanLiteralString(from: Int): Int =
      val at = line.indexOf('\'', from + 1)
      if at < 0 then n else at + 1

    def scanValue(start: Int): Unit =
      i = start
      var expectKey = false
      var inInline  = 0
      while i < n && next.isInitial do
        val c = line.charAt(i)
        if c.isWhitespace then
          sink.plainChar(c)
          i += 1
        else if c == '#' then
          sink.emit(line.slice(i, n), theme.comment)
          i = n
        else if c == '{' then
          inInline += 1
          expectKey = true
          sink.plainChar(c)
          i += 1
        else if c == '}' then
          if inInline > 0 then inInline -= 1
          expectKey = false
          sink.plainChar(c)
          i += 1
        else if c == ',' then
          if inInline > 0 then expectKey = true
          sink.plainChar(c)
          i += 1
        else if c == '=' then
          expectKey = false
          sink.plainChar(c)
          i += 1
        else if c == '[' || c == ']' then
          sink.plainChar(c)
          i += 1
        else if expectKey && inInline > 0 then i = scanKey(line, i, sink, theme)
        else if line.startsWith("\"\"\"", i) then
          val end = scanMultilineBasic(i + 3)
          sink.emit(line.slice(i, end), theme.string)
          i = end
        else if line.startsWith("'''", i) then
          val end = scanMultilineLiteral(i + 3)
          sink.emit(line.slice(i, end), theme.string)
          i = end
        else if c == '"' then
          val end = scanString(line, i, '"')
          sink.emit(line.slice(i, end), theme.string)
          i = end
        else if c == '\'' then
          val end = scanLiteralString(i)
          sink.emit(line.slice(i, end), theme.string)
          i = end
        else if isSignedSpecial(line, i) then
          val end = scanWhile(line, i, ch => ch == '+' || ch == '-' || ch.isLetter)
          sink.emit(line.slice(i, end), theme.number)
          i = end
        else if c.isDigit || ((c == '+' || c == '-') && i + 1 < n && line.charAt(i + 1).isDigit) then
          val end = scanTomlNumberOrDate(line, i)
          sink.emit(line.slice(i, end), theme.number)
          i = end
        else if c.isLetter then
          val end  = scanWhile(line, i, ch => ch.isLetterOrDigit || ch == '_' || ch == '-')
          val word = line.slice(i, end)
          if Booleans.contains(word) then sink.emit(word, theme.keyword)
          else if Specials.contains(word) then sink.emit(word, theme.number)
          else sink.plainText(word)
          i = end
        else
          sink.plainChar(c)
          i += 1

    if !state.isInitial then
      val end =
        if state.open == "\"\"\"" then scanMultilineBasic(0)
        else scanMultilineLiteral(0)
      sink.emit(line.slice(0, end), theme.string)
      if next.isInitial && end < n then scanValue(end)
    else
      val indent = scanWhile(line, 0, ch => ch == ' ' || ch == '\t')
      sink.plainText(line.slice(0, indent))
      if indent >= n then ()
      else if line.charAt(indent) == '#' then sink.emit(line.slice(indent, n), theme.comment)
      else if line.charAt(indent) == '[' then
        val isArray = indent + 1 < n && line.charAt(indent + 1) == '['
        val closer  = if isArray then "]]" else "]"
        val closeAt = findTableClose(line, indent + (if isArray then 2 else 1), closer)
        if closeAt < 0 then sink.emit(line.slice(indent, n), theme.function)
        else
          val end = closeAt + closer.length
          sink.emit(line.slice(indent, end), theme.function)
          if end < n then scanValue(end)
      else
        val afterKey = keyAssignPos(line, indent)
        afterKey match
          case Some(eq) =>
            val _ = scanKeyUntil(line, indent, eq, sink, theme)
            sink.plainText(line.slice(trimmedRight(line, eq), eq))
            sink.plainChar('=')
            scanValue(eq + 1)
          case None     => scanValue(indent)

    LexedLine(sink.result(), next)

  private def isSignedSpecial(line: String, start: Int): Boolean =
    val c = line.charAt(start)
    if c != '+' && c != '-' then false
    else
      val rest = start + 1
      line.startsWith("inf", rest) || line.startsWith("nan", rest)

  private def isBareKeyChar(c: Char): Boolean = c.isLetterOrDigit || c == '_' || c == '-'

  private def scanTomlNumberOrDate(line: String, start: Int): Int =
    val n = line.length
    var i = start
    if i < n && (line.charAt(i) == '+' || line.charAt(i) == '-') then i += 1
    if i + 1 < n && line.charAt(i) == '0' &&
      (line.charAt(i + 1) == 'x' || line.charAt(i + 1) == 'o' || line.charAt(i + 1) == 'b')
    then scanNumber(line, i)
    else
      scanWhile(
        line,
        i,
        ch =>
          ch.isDigit || ch == '_' || ch == '.' || ch == 'e' || ch == 'E' ||
            ch == '-' || ch == '+' || ch == ':' || ch == 'T' || ch == 'Z' || ch == 't' || ch == 'z',
      )

  /** Finds the closing `]` or `]]` of a table header, skipping quoted key segments. */
  private def findTableClose(line: String, from: Int, closer: String): Int =
    val n     = line.length
    var i     = from
    var found = -1
    while found < 0 && i < n do
      val c = line.charAt(i)
      if c == '"' then i = scanString(line, i, '"')
      else if c == '\'' then
        val at = line.indexOf('\'', i + 1)
        i = if at < 0 then n else at + 1
      else if line.startsWith(closer, i) then found = i
      else i += 1
    found

  /** Finds the `=` of a `key = value` line, or `None` if `start` does not open a TOML key assignment. */
  private def keyAssignPos(line: String, start: Int): Option[Int] =
    val n      = line.length
    var i      = start
    var result = Option.empty[Int]
    var done   = false
    while !done && i < n do
      val c = line.charAt(i)
      if c == '"' then i = scanString(line, i, '"')
      else if c == '\'' then
        val at = line.indexOf('\'', i + 1)
        i = if at < 0 then n else at + 1
      else if isBareKeyChar(c) || c == '.' || c == ' ' || c == '\t' then i += 1
      else if c == '=' then
        result = Option.when(i > start)(i)
        done = true
      else done = true
    result

  private def trimmedRight(line: String, end: Int): Int =
    var j = end
    while j > 0 && (line.charAt(j - 1) == ' ' || line.charAt(j - 1) == '\t') do j -= 1
    j

  private def scanKeyUntil(line: String, start: Int, eq: Int, sink: SpanSink, theme: SyntaxTheme): Int =
    val keyEnd = trimmedRight(line, eq)
    sink.emit(line.slice(start, keyEnd), theme.variable)
    keyEnd

  private def scanKey(line: String, start: Int, sink: SpanSink, theme: SyntaxTheme): Int =
    val n = line.length
    val c = line.charAt(start)
    if c == '"' then
      val end = scanString(line, start, '"')
      sink.emit(line.slice(start, end), theme.variable)
      end
    else if c == '\'' then
      val at  = line.indexOf('\'', start + 1)
      val end = if at < 0 then n else at + 1
      sink.emit(line.slice(start, end), theme.variable)
      end
    else
      val end = scanWhile(line, start, ch => isBareKeyChar(ch) || ch == '.')
      if end > start then
        sink.emit(line.slice(start, end), theme.variable)
        end
      else
        sink.plainChar(c)
        start + 1
