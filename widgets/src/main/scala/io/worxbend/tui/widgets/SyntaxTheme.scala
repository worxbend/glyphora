package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Color, Style}

/** Styles for each token kind a [[Lexer]] emits; override entries to re-theme.
  *
  * `inserted` and `deleted` are the added and removed lines of a patch, and only [[Lexer.Diff]] emits them.
  */
final case class SyntaxTheme(
    keyword: Style = Style.Default.withFg(Color.Magenta),
    string: Style = Style.Default.withFg(Color.Green),
    number: Style = Style.Default.withFg(Color.Yellow),
    comment: Style = Style.Default.dim.italic,
    function: Style = Style.Default.withFg(Color.Cyan),
    variable: Style = Style.Default.withFg(Color.Blue),
    default: Style = Style.Default,
    inserted: Style = Style.Default.withFg(Color.Green),
    deleted: Style = Style.Default.withFg(Color.Red),
)
