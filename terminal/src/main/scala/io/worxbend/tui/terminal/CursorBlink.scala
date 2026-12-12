package io.worxbend.tui.terminal

/** Whether the terminal's hardware caret blinks (DECSET/DECRST 12) — see [[Backend.setCursorBlinkMode]].
  *
  * A named pair rather than a boolean argument so call sites say `CursorBlink.Blinking` or `CursorBlink.Steady` instead
  * of `true` or `false`.
  */
enum CursorBlink:

  /** The hardware caret blinks (DECSET 12). This is the DEC default. */
  case Blinking

  /** The hardware caret stays steady without blinking (DECRST 12). */
  case Steady
