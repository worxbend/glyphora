package io.worxbend.tui.widgets

/** The lexer type under its 0.19 name. `Language` was a closed enum; it is now the open [[Lexer]] trait, and its four
  * former cases are the [[Lexer]] values of the same names.
  */
type Language = Lexer

/** The four lexers `Language` used to enumerate, plus the info-string resolver. */
object Language:
  val Scala: Lexer   = Lexer.Scala
  val Json: Lexer    = Lexer.Json
  val Bash: Lexer    = Lexer.Bash
  val Generic: Lexer = Lexer.Generic

  /** Resolves a fence info-string / name (case-insensitive) to a built-in [[Lexer]]; unknown names map to [[Generic]].
    */
  def of(name: String): Lexer = Lexer.forName(name).getOrElse(Generic)
