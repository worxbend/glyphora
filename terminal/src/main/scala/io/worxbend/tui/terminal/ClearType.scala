package io.worxbend.tui.terminal

/** Which part of the screen [[Backend.clearRegion]] erases.
  *
  * Everything except `All` is relative to where the cursor currently is, which is what makes the partial forms useful
  * to a viewport that owns only some of the screen: it positions the cursor at the start of its own region and erases
  * from there, leaving the user's scrollback above it intact.
  */
enum ClearType:

  /** The whole display (`CSI 2J`). */
  case All

  /** From the cursor to the end of the display (`CSI 0J`). */
  case AfterCursor

  /** From the start of the display up to and including the cursor (`CSI 1J`). */
  case BeforeCursor

  /** The whole line the cursor is on (`CSI 2K`). */
  case CurrentLine

  /** From the cursor to the end of its line (`CSI 0K`). */
  case UntilNewLine
