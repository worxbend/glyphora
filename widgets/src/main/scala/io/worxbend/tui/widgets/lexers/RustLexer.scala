package io.worxbend.tui.widgets.lexers

import io.worxbend.tui.core.Line
import io.worxbend.tui.widgets.{LexedLine, LexState, Lexer, SyntaxTheme}

/** Rust, line by line: line comments (`//`), nested block comments (`/* /* ... */ */`), raw strings (`r"..."`,
  * `r#"..."#`, multi-line via [[LexState]]), double-quoted strings (multi-line via [[LexState]]), char literals (`'x'`,
  * `'\n'`), lifetimes (`'a`, `'static`), numbers (hex/bin/oct/float/type suffixes), keywords, macros (`name!`) and
  * function calls (`name(`).
  *
  * Strictly linear-time, single pass over each line, zero regex.
  */
private[widgets] object RustLexer extends Lexer:
  import LexerSupport.*

  val name: String         = "rust"
  val aliases: Set[String] = Set("rust", "rs")

  private val BlockCommentOpen = "/*"

  private val Keywords: Set[String] =
    (
      "as async await break const continue crate dyn else enum extern false fn for if impl in let loop match mod " +
        "move mut pub ref return self Self static struct super trait true type unsafe use where while"
    ).split(' ').iterator.filter(_.nonEmpty).toSet

  def highlightLine(line: String, theme: SyntaxTheme): Line = highlightLine(line, theme, LexState.Initial).line

  override def highlightLine(line: String, theme: SyntaxTheme, state: LexState): LexedLine =
    val sink = SpanSink(theme)
    var i    = 0
    val n    = line.length
    var next = LexState.Initial

    def consume(end: Int, style: io.worxbend.tui.core.Style): Unit =
      sink.emit(line.slice(i, end), style)
      i = end

    def scanBlockComment(initialDepth: Int): Unit =
      var depth = initialDepth
      val start = i
      while i < n && depth > 0 do
        if line.startsWith("/*", i) then
          depth += 1
          i += 2
        else if line.startsWith("*/", i) then
          depth -= 1
          i += 2
        else i += 1
      sink.emit(line.slice(start, i), theme.comment)
      if depth > 0 then next = LexState(BlockCommentOpen, depth = depth)

    def scanRawString(closer: String): Unit =
      val at  = line.indexOf(closer, i)
      val end = if at < 0 then n else at + closer.length
      sink.emit(line.slice(i, end), theme.string)
      i = end
      if at < 0 then next = LexState(closer)

    def scanQuotedString(from: Int): Unit =
      val start  = i
      i = from
      var closed = false
      while i < n && !closed do
        val c = line.charAt(i)
        if c == '\\' then i = math.min(n, i + 2)
        else if c == '"' then
          closed = true
          i += 1
        else i += 1
      sink.emit(line.slice(start, i), theme.string)
      if !closed then next = LexState("\"")

    if !state.isInitial then
      state.open match
        case BlockCommentOpen => scanBlockComment(math.max(1, state.depth))
        case "\""             => scanQuotedString(0)
        case closer           => scanRawString(closer)

    while i < n do
      val c = line.charAt(i)
      if line.startsWith("//", i) then consume(n, theme.comment)
      else if line.startsWith("/*", i) then
        i += 2
        val start = i - 2
        var depth = 1
        while i < n && depth > 0 do
          if line.startsWith("/*", i) then
            depth += 1
            i += 2
          else if line.startsWith("*/", i) then
            depth -= 1
            i += 2
          else i += 1
        sink.emit(line.slice(start, i), theme.comment)
        if depth > 0 then next = LexState(BlockCommentOpen, depth = depth)
      else if c == 'r' && !isIdentChar(prevChar(line, i)) then
        rawStringPrefixEnd(line, i) match
          case Some(prefixEnd) =>
            val hashes = prefixEnd - i - 2 // subtract 'r' and '"'
            val closer = "\"" + "#" * hashes
            val start  = i
            val at     = line.indexOf(closer, prefixEnd)
            val end    = if at < 0 then n else at + closer.length
            sink.emit(line.slice(start, end), theme.string)
            i = end
            if at < 0 then next = LexState(closer)
          case None            =>
            val end     = scanWhile(line, i, isIdentChar)
            val word    = line.slice(i, end)
            val isMacro = end < n && line.charAt(end) == '!' && (end + 1 == n || line.charAt(end + 1) != '=')
            val isCall  = end < n && line.charAt(end) == '('
            if Keywords.contains(word) then
              sink.emit(word, theme.keyword)
              i = end
            else if isMacro then
              sink.emit(line.slice(i, end + 1), theme.function)
              i = end + 1
            else if isCall then
              sink.emit(word, theme.function)
              i = end
            else
              sink.plainText(word)
              i = end
      else if c == '"' then scanQuotedString(i + 1)
      else if c == '\'' then i = scanCharOrLifetime(line, i, sink, theme)
      else if c.isDigit && !isIdentChar(prevChar(line, i)) then
        val numEnd  = scanNumber(line, i)
        val withSfx = scanNumberSuffix(line, numEnd)
        consume(withSfx, theme.number)
      else if isIdentStart(c) then
        val end     = scanWhile(line, i, isIdentChar)
        val word    = line.slice(i, end)
        val isMacro = end < n && line.charAt(end) == '!' && (end + 1 == n || line.charAt(end + 1) != '=')
        val isCall  = end < n && line.charAt(end) == '('
        if Keywords.contains(word) then
          sink.emit(word, theme.keyword)
          i = end
        else if isMacro then
          sink.emit(line.slice(i, end + 1), theme.function)
          i = end + 1
        else if isCall then
          sink.emit(word, theme.function)
          i = end
        else
          sink.plainText(word)
          i = end
      else
        sink.plainChar(c)
        i += 1
    LexedLine(sink.result(), next)

  /** If `line` opens a Rust raw string (`r"..."`, `r#"..."#`, ...) at `start`, returns the index just past the opening
    * `"`.
    */
  private def rawStringPrefixEnd(line: String, start: Int): Option[Int] =
    val n = line.length
    var j = start + 1
    while j < n && line.charAt(j) == '#' do j += 1
    Option.when(j < n && line.charAt(j) == '"')(j + 1)

  /** Distinguishes Rust char literals (`'a'`, `'\n'`, `'\x41'`, `'\u{1F600}'`) from lifetimes (`'a`, `'static`). */
  private def scanCharOrLifetime(line: String, start: Int, sink: SpanSink, theme: SyntaxTheme): Int =
    val n = line.length
    if start + 1 >= n then
      sink.plainChar('\'')
      start + 1
    else if line.charAt(start + 1) == '\\' then
      val end = scanString(line, start, '\'')
      sink.emit(line.slice(start, end), theme.string)
      end
    else if start + 2 < n && line.charAt(start + 2) == '\'' then
      sink.emit(line.slice(start, start + 3), theme.string)
      start + 3
    else if isIdentStart(line.charAt(start + 1)) then
      val end = scanWhile(line, start + 1, isIdentChar)
      sink.emit(line.slice(start, end), theme.variable)
      end
    else
      sink.plainChar('\'')
      start + 1

  private def scanNumberSuffix(line: String, start: Int): Int =
    if start < line.length && (line.charAt(start) == 'u' || line.charAt(start) == 'i' || line.charAt(start) == 'f') then
      scanWhile(line, start, isIdentChar)
    else start
