package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Line, Text}

/** A pragmatic, dependency-free syntax highlighter over any [[Lexer]]. Backend-agnostic and unit-tested against the
  * produced spans.
  */
object SyntaxHighlighter:

  /** Highlights multi-line `code` as a [[io.worxbend.tui.core.Text Text]] (one [[io.worxbend.tui.core.Line Line]] per
    * source line).
    */
  def highlight(code: String, lexer: Lexer, theme: SyntaxTheme = SyntaxTheme()): Text =
    lexer.highlight(code, theme)

  /** Highlights a single line of `code`. */
  def highlightLine(line: String, lexer: Lexer, theme: SyntaxTheme = SyntaxTheme()): Line =
    lexer.highlightLine(line, theme)
