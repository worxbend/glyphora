package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Rect, StatefulWidget, Style, TerminalEmulator, Versioned}

/** Caller-owned state for [[TerminalView]]: a [[TerminalEmulator]] paired with the current scrollback offset (`0` =
  * live bottom, increasing as the reader scrolls back into history).
  *
  * Implements [[Versioned]] as the sum of the emulator's mutation version and its own scroll-offset updates, so a DSL
  * node watching this state redraws whenever subprocess output is fed or the user scrolls.
  *
  * Render-thread-only.
  */
final class TerminalViewState(
    val emulator: TerminalEmulator,
    initialScrollOffset: Int = 0,
) extends Versioned:

  private var scrollOffsetValue: Int = math.max(0, math.min(initialScrollOffset, emulator.scrollbackSize))
  private var mutations: Long        = 0L

  /** Lines scrolled back above the live bottom (`0` = live screen). */
  def scrollOffset: Int = scrollOffsetValue

  /** Updates [[scrollOffset]], clamped to `0..emulator.scrollbackSize`. */
  def scrollOffset_=(value: Int): Unit =
    scrollOffsetValue = clampOffset(value)
    mutations += 1

  /** Scrolls `lines` rows upward into scrollback history. */
  def scrollUp(lines: Int = 1): Unit =
    if lines > 0 then
      val current = clampOffset(scrollOffsetValue)
      scrollOffset = math.min(emulator.scrollbackSize.toLong, current.toLong + lines.toLong).toInt

  /** Scrolls `lines` rows downward toward the live bottom. */
  def scrollDown(lines: Int = 1): Unit =
    if lines > 0 then
      val current = clampOffset(scrollOffsetValue)
      scrollOffset = math.max(0L, current.toLong - lines.toLong).toInt

  /** Jumps back to the live screen (`scrollOffset = 0`). */
  def scrollToBottom(): Unit = scrollOffset = 0

  /** Jumps to the oldest line currently held in scrollback. */
  def scrollToTop(): Unit = scrollOffset = emulator.scrollbackSize

  def version: Long = emulator.version + mutations

  private def clampOffset(value: Int): Int =
    math.max(0, math.min(value, emulator.scrollbackSize))

/** Configuration bundle for [[TerminalView]].
  *
  * Parameter order follows the repository convention: behaviour (`showCursor`, `focused`, `autoResize`), then `style`,
  * then specialised styles (`unfocusedStyle`).
  */
final case class TerminalViewOptions(
    showCursor: Boolean = true,
    focused: Boolean = true,
    autoResize: Boolean = false,
    style: Style = Style.Default,
    unfocusedStyle: Style = Style.Default,
)

/** Renders a [[TerminalEmulator]] viewport inside a [[Rect]], clipping safely when the area is smaller than the
  * emulator grid and respecting scrollback offset and cursor visibility.
  */
final case class TerminalView(
    options: TerminalViewOptions = TerminalViewOptions()
) extends StatefulWidget[TerminalViewState]:

  def render(area: Rect, buffer: Buffer, state: TerminalViewState): Unit =
    if !area.isEmpty then
      if options.autoResize then state.emulator.resize(area.width, area.height)
      val baseStyle  =
        if options.focused then options.style
        else options.style.patch(options.unfocusedStyle)
      if baseStyle != Style.Default then buffer.fill(area, Cell(" ", baseStyle))
      else buffer.fill(area, Cell.Empty)
      val maxOffset  = state.emulator.scrollbackSize
      val clampedOff = math.max(0, math.min(state.scrollOffset, maxOffset))
      val drawCursor = options.showCursor && options.focused
      state.emulator.renderTo(area, buffer, clampedOff, showCursor = drawCursor)
      if baseStyle != Style.Default then buffer.mapStyle(area)(cellStyle => baseStyle.patch(cellStyle))
