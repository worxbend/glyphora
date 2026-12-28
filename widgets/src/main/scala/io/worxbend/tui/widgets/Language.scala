package io.worxbend.tui.widgets

/** The lexer type under its 0.19 name. `Language` was a closed enum; it is now the open [[Lexer]] trait, and its four
  * former cases are the [[Lexer]] values of the same names.
  */
type Language = Lexer

/** Built-in lexers under the 0.19 `Language` namespace, plus the info-string resolver. */
object Language:
  val Scala: Lexer   = Lexer.Scala
  val Json: Lexer    = Lexer.Json
  val Bash: Lexer    = Lexer.Bash
  val Generic: Lexer = Lexer.Generic
  val Rust: Lexer    = Lexer.Rust
  val Go: Lexer      = Lexer.Go
  val Java: Lexer    = Lexer.Java
  val Toml: Lexer    = Lexer.Toml

  /** Resolves a fence info-string / name (case-insensitive) to a built-in [[Lexer]]; unknown names map to [[Generic]].
    */
  def of(name: String): Lexer = Lexer.forName(name).getOrElse(Generic)
