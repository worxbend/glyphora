package io.worxbend.tui.widgets

import io.worxbend.tui.core.Line

/** The highlighted line and the state passed to the following line by a [[Lexer]]. Immutable and safe to share; the
  * line's spans must concatenate to the original source exactly.
  */
final case class LexedLine(line: Line, next: LexState)

/** Where a [[Lexer]] stands at the end of a line: inside nothing ([[LexState.Initial]]) or inside a construct that
  * continues onto the next line. An immutable value the lexer that produced it reads back; nothing else interprets it.
  *
  * @param open
  *   what the line ended inside, in the lexer's own words — the built-in lexers use the delimiter that closes it (the
  *   end of a block comment, a triple quote, a quote) or a mode name (`yaml-block`, `yaml-flow`); empty for nothing
  * @param indent
  *   an indentation the construct depends on — the column a YAML block scalar's key sits at
  * @param depth
  *   a nesting depth — how many YAML flow collections are open
  */
final case class LexState(open: String = "", indent: Int = 0, depth: Int = 0):

  /** Whether the line ended inside nothing. */
  def isInitial: Boolean = open.isEmpty && depth == 0

object LexState:

  /** The state at the top of a document, and after any line that closes everything it opened. */
  val Initial: LexState = LexState()
