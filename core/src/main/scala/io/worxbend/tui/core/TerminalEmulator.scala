package io.worxbend.tui.core

import java.util.Locale
import scala.collection.mutable.ArrayDeque

/** A pure, I/O-free, reflection-free, bounded 2D VT100/xterm virtual terminal state machine.
  *
  * Designed for embedding interactive shells or subprocesses inside a glyphora TUI without touching a real terminal or
  * allowing untrusted escape sequences to escape the cell grid.
  *
  * All dimensions and accumulators are strictly bounded:
  *   - columns and rows are clamped to `1..500`;
  *   - scrollback is clamped to `0..50_000` rows (evicting oldest rows from the top);
  *   - CSI, OSC, DCS, APC, PM and SOS sequences are capped at [[TerminalEmulator.MaxSequence]] UTF-16 code units and
  *     discarded cleanly when exceeded;
  *   - count/repeat parameters (`ICH`, `DCH`, `ECH`, `IL`, `DL`, `SU`, `SD`, cursor motions) are parsed with saturation
  *     and clamped to grid bounds;
  *   - Unicode bidi overrides/isolates and unhandled C0/C1 controls are dropped;
  *   - OSC 8 hyperlinks are stripped of control/bidi characters and restricted to `http`, `https`, and `mailto`;
  *   - OSC 0/2 window titles are stripped of control/bidi characters and capped at [[TerminalEmulator.MaxTitleLength]].
  *
  * Extends [[VersionedState]], so every mutation (`feed`, `reset`, `resize`) bumps `version`, allowing DSL widgets
  * watching this state to schedule redraws automatically when output is fed on the render thread.
  *
  * '''Ownership.''' Mutable and render-thread-only (not thread-safe). Feed subprocess output chunks on the render
  * thread (e.g. via `RenderThread.capture()`).
  */
final class TerminalEmulator private (
    initialWidth: Int,
    initialHeight: Int,
    val maxScrollback: Int,
) extends VersionedState:

  import TerminalEmulator.*

  private var cols: Int = initialWidth
  private var rows: Int = initialHeight

  private var primary: ScreenGrid   = ScreenGrid(cols, rows)
  private var alternate: ScreenGrid = ScreenGrid(cols, rows)
  private var usingAlt: Boolean     = false
  private val scrollback            = ArrayDeque.empty[TermRow]

  private var cursorCol: Int       = 0
  private var cursorRow: Int       = 0
  private var pendingWrap: Boolean = false
  private var activeStyle: Style   = Style.Default
  private var scrollTop: Int       = 0
  private var scrollBottom: Int    = rows - 1

  private var autoWrapFlag: Boolean          = true
  private var cursorVisibleFlag: Boolean     = true
  private var bracketedPasteFlag: Boolean    = false
  private var applicationCursorFlag: Boolean = false
  private var windowTitle: String            = ""

  private var savedPrimary: SavedCursor = SavedCursor.initial
  private var savedAlt: SavedCursor     = SavedCursor.initial

  private var state: ParseState          = ParseState.Ground
  private val sequence                   = StringBuilder()
  private var sequenceLength: Int        = 0
  private var stringLength: Int          = 0
  private var intermediates: Int         = 0
  private var privatePrefix: Char        = 0
  private var pendingHighSurrogate: Char = 0
  private var lastPrintRow: Int          = -1
  private var lastPrintCol: Int          = -1

  private def activeGrid: ScreenGrid = if usingAlt then alternate else primary

  /** Current grid width in display columns (clamped to `1..500`). */
  def width: Int = cols

  /** Current grid height in rows (clamped to `1..500`). */
  def height: Int = rows

  /** Sanitized window title set by OSC 0 or OSC 2. */
  def title: String = windowTitle

  /** Current cursor position (`x` = column, `y` = row, zero-based). */
  def cursor: Position = Position(cursorCol, cursorRow)

  /** Whether the cursor is currently visible (DEC mode 25). */
  def cursorVisible: Boolean = cursorVisibleFlag

  /** Whether bracketed-paste mode is enabled (DEC mode 2004). */
  def bracketedPaste: Boolean = bracketedPasteFlag

  /** Whether application-cursor-keys mode is enabled (DEC mode 1). */
  def applicationCursor: Boolean = applicationCursorFlag

  /** Whether the alternate screen buffer is currently active. */
  def alternateScreen: Boolean = usingAlt

  /** Whether auto-wrap mode (`DECAWM`, DEC mode 7) is enabled. */
  def autoWrap: Boolean = autoWrapFlag

  /** Number of lines currently stored in the primary scrollback ring. */
  def scrollbackSize: Int = scrollback.size

  /** The cell at `(col, row)` on the active screen, or [[Cell.Empty]] if out of bounds. */
  def cellAt(col: Int, row: Int): Cell =
    if col >= 0 && col < cols && row >= 0 && row < rows then activeGrid.row(row).cells(col)
    else Cell.Empty

  /** Feeds a chunk of VT100/xterm output into the terminal state machine. Chunk boundaries may fall anywhere — inside
    * escape sequences, control strings, or UTF-16 surrogate pairs.
    */
  def feed(chunk: String): Unit =
    if chunk.nonEmpty then
      var index = 0
      while index < chunk.length do
        val c = chunk.charAt(index)
        if c == '\u0018' || c == '\u001a' then cancelSequence()
        else
          state match
            case ParseState.Ground          => ground(c)
            case ParseState.Escape          => escape(c)
            case ParseState.EscIntermediate => escIntermediate(c)
            case ParseState.Csi             => csi(c)
            case ParseState.Osc             => controlString(c, keep = true)
            case ParseState.ControlString   => controlString(c, keep = false)
            case ParseState.StringEsc       => stringEsc(c)
        index += 1
      touch()

  /** Full reset (`RIS`, `ESC c`): clears both screens, scrollback, modes, title, cursor, and parser state. */
  def reset(): Unit =
    primary = ScreenGrid(cols, rows)
    alternate = ScreenGrid(cols, rows)
    usingAlt = false
    scrollback.clear()
    cursorCol = 0
    cursorRow = 0
    pendingWrap = false
    activeStyle = Style.Default
    scrollTop = 0
    scrollBottom = rows - 1
    autoWrapFlag = true
    cursorVisibleFlag = true
    bracketedPasteFlag = false
    applicationCursorFlag = false
    windowTitle = ""
    savedPrimary = SavedCursor.initial
    savedAlt = SavedCursor.initial
    cancelSequence()
    pendingHighSurrogate = 0
    invalidateLastPrint()
    touch()

  /** Resizes both screen buffers, clamping dimensions to `1..500`. On vertical shrink of the primary screen, lines
    * above the cursor that no longer fit scroll into scrollback.
    */
  def resize(newCols: Int, newRows: Int): Unit =
    val targetCols = clamp(newCols, MinDimension, MaxDimension)
    val targetRows = clamp(newRows, MinDimension, MaxDimension)
    if targetCols != cols || targetRows != rows then
      if !usingAlt && targetRows < rows && cursorRow >= targetRows then
        val dropCount = cursorRow - targetRows + 1
        var i         = 0
        while i < dropCount do
          pushScrollback(primary.row(i))
          i += 1
        primary.shiftUp(dropCount)
        cursorRow = targetRows - 1
      primary = primary.resized(targetCols, targetRows)
      alternate = alternate.resized(targetCols, targetRows)
      cols = targetCols
      rows = targetRows
      scrollTop = 0
      scrollBottom = rows - 1
      cursorCol = clamp(cursorCol, 0, cols - 1)
      cursorRow = clamp(cursorRow, 0, rows - 1)
      pendingWrap = false
      savedPrimary = savedPrimary.clamped(cols, rows)
      savedAlt = savedAlt.clamped(cols, rows)
      invalidateLastPrint()
      touch()

  /** Renders the visible terminal grid into `area` of `buffer`.
    *
    * When on the primary screen, `scrollOffset` scrolls back into scrollback (`0` = live bottom, clamped to
    * `0..scrollbackSize`). On the alternate screen `scrollOffset` is ignored. The cursor is highlighted with reverse
    * video when `showCursor && cursorVisible && effectiveScroll == 0`.
    */
  def renderTo(area: Rect, buffer: Buffer, scrollOffset: Int = 0, showCursor: Boolean = true): Unit =
    if !area.isEmpty then
      val effectiveScroll = if usingAlt then 0 else clamp(scrollOffset, 0, scrollback.size)
      val drawRows        = math.min(area.height, rows)
      val drawCols        = math.min(area.width, cols)
      val startVirtual    = scrollback.size - effectiveScroll

      var dy = 0
      while dy < drawRows do
        val yLong = area.y.toLong + dy.toLong
        if yLong >= Int.MinValue.toLong && yLong <= Int.MaxValue.toLong then
          val virtualRow = startVirtual + dy
          val sourceRow  =
            if !usingAlt && virtualRow < scrollback.size then scrollback(virtualRow)
            else if !usingAlt then activeGrid.row(virtualRow - scrollback.size)
            else activeGrid.row(dy)
          renderRow(area.x, yLong.toInt, drawCols, sourceRow, buffer)
        dy += 1

      if showCursor && cursorVisibleFlag && effectiveScroll == 0 then
        if cursorRow >= 0 && cursorRow < drawRows && cursorCol >= 0 && cursorCol < drawCols then
          val cxLong = area.x.toLong + cursorCol.toLong
          val cyLong = area.y.toLong + cursorRow.toLong
          if cxLong >= Int.MinValue.toLong && cxLong <= Int.MaxValue.toLong &&
            cyLong >= Int.MinValue.toLong && cyLong <= Int.MaxValue.toLong
          then
            val cx   = cxLong.toInt
            val cy   = cyLong.toInt
            val cell = buffer.get(cx, cy)
            if buffer.isContinuation(cx, cy) && cx > area.x then
              val owner = buffer.get(cx - 1, cy)
              buffer.setStyle(Rect(cx - 1, cy, 1, 1), owner.style.reverse)
            else buffer.setStyle(Rect(cx, cy, 1, 1), cell.style.reverse)

  private def renderRow(originX: Int, y: Int, drawCols: Int, sourceRow: TermRow, buffer: Buffer): Unit =
    val rowCols = math.min(drawCols, sourceRow.cols)
    var dx      = 0
    while dx < rowCols do
      val xLong = originX.toLong + dx.toLong
      if xLong >= Int.MinValue.toLong && xLong <= Int.MaxValue.toLong then
        val x = xLong.toInt
        if sourceRow.continuations(dx) then
          if dx == 0 then buffer.setMeasured(x, y, Cell(" ", sourceRow.cells(0).style), 1)
        else
          val cell   = sourceRow.cells(dx)
          val isWide = dx + 1 < sourceRow.cols && sourceRow.continuations(dx + 1)
          if isWide && (dx + 1 >= drawCols || xLong == Int.MaxValue.toLong) then
            buffer.setMeasured(x, y, Cell(" ", cell.style), 1)
          else buffer.setMeasured(x, y, cell, if isWide then 2 else 1)
      dx += 1
    while dx < drawCols do
      val xLong = originX.toLong + dx.toLong
      if xLong >= Int.MinValue.toLong && xLong <= Int.MaxValue.toLong then
        buffer.setMeasured(xLong.toInt, y, Cell.Empty, 1)
      dx += 1

  private def cancelSequence(): Unit =
    sequence.clear()
    sequenceLength = 0
    stringLength = 0
    intermediates = 0
    privatePrefix = 0
    state = ParseState.Ground

  private def invalidateLastPrint(): Unit =
    lastPrintRow = -1
    lastPrintCol = -1

  private def eraseStyle: Style =
    activeStyle.bg.fold(Style.Default)(Style.bg)

  private def ground(c: Char): Unit =
    if c == Esc then
      pendingHighSurrogate = 0
      sequence.clear()
      sequenceLength = 0
      intermediates = 0
      privatePrefix = 0
      state = ParseState.Escape
    else if c < 0x20 || c == 0x7f then
      pendingHighSurrogate = 0
      executeC0(c)
    else if c >= 0x80 && c <= 0x9f then pendingHighSurrogate = 0
    else if Character.isHighSurrogate(c) then pendingHighSurrogate = c
    else if Character.isLowSurrogate(c) then
      if pendingHighSurrogate != 0 then
        val cp = Character.toCodePoint(pendingHighSurrogate, c)
        pendingHighSurrogate = 0
        printCodePoint(cp)
    else
      pendingHighSurrogate = 0
      printCodePoint(c.toInt)

  private def executeC0(c: Char): Unit =
    c match
      case '\r'                       =>
        cursorCol = 0
        pendingWrap = false
        invalidateLastPrint()
      case '\n' | '\u000b' | '\u000c' =>
        lineFeed()
        pendingWrap = false
        invalidateLastPrint()
      case '\b'                       =>
        if cursorCol > 0 then cursorCol -= 1
        pendingWrap = false
        invalidateLastPrint()
      case '\t'                       =>
        val nextStop = ((cursorCol / TabStop) + 1) * TabStop
        cursorCol = math.min(nextStop, cols - 1)
        pendingWrap = false
        invalidateLastPrint()
      case _                          => ()

  private def escape(c: Char): Unit =
    c match
      case '['                         =>
        sequence.clear()
        sequenceLength = 0
        intermediates = 0
        privatePrefix = 0
        state = ParseState.Csi
      case ']'                         =>
        sequence.clear()
        stringLength = 0
        state = ParseState.Osc
      case 'P' | '_' | '^' | 'X'       =>
        sequence.clear()
        stringLength = 0
        state = ParseState.ControlString
      case '7'                         =>
        saveCursor()
        state = ParseState.Ground
      case '8'                         =>
        restoreCursor()
        state = ParseState.Ground
      case 'D'                         =>
        lineFeed()
        pendingWrap = false
        invalidateLastPrint()
        state = ParseState.Ground
      case 'E'                         =>
        cursorCol = 0
        lineFeed()
        pendingWrap = false
        invalidateLastPrint()
        state = ParseState.Ground
      case 'M'                         =>
        reverseIndex()
        pendingWrap = false
        invalidateLastPrint()
        state = ParseState.Ground
      case 'c'                         =>
        reset()
      case _ if c >= 0x20 && c <= 0x2f =>
        sequenceLength = 1
        state = ParseState.EscIntermediate
      case _ if c >= 0x30 && c <= 0x7e =>
        state = ParseState.Ground
      case _                           =>
        state = ParseState.Ground
        ground(c)

  private def escIntermediate(c: Char): Unit =
    sequenceLength += 1
    if sequenceLength >= MaxSequence then cancelSequence()
    else if c >= 0x20 && c <= 0x2f then ()
    else if c >= 0x30 && c <= 0x7e then state = ParseState.Ground
    else
      state = ParseState.Ground
      ground(c)

  private def csi(c: Char): Unit =
    if c == Esc then
      sequence.clear()
      sequenceLength = 0
      intermediates = 0
      privatePrefix = 0
      state = ParseState.Escape
    else if c >= 0x40 && c <= 0x7e then
      val rawParams = sequence.result()
      val prefix    = privatePrefix
      val inter     = intermediates
      cancelSequence()
      if inter == 0 then dispatchCsi(prefix, rawParams, c)
    else if c >= 0x7f then
      cancelSequence()
      ground(c)
    else if c == '\r' || c == '\n' || c == '\u000b' || c == '\u000c' || c == '\b' || c == '\t' then executeC0(c)
    else
      sequenceLength += 1
      if sequenceLength >= MaxSequence then cancelSequence()
      else if c >= 0x3c && c <= 0x3f then
        if sequence.isEmpty && privatePrefix == 0 then privatePrefix = c
        else privatePrefix = InvalidPrefix // invalid or repeated prefix; dropped in dispatchCsi
      else if c >= 0x30 && c <= 0x3b then sequence.append(c)
      else if c >= 0x20 && c <= 0x2f then intermediates += 1

  private def controlString(c: Char, keep: Boolean): Unit =
    if c == Bel then endControlString()
    else if c == Esc then state = ParseState.StringEsc
    else
      stringLength += 1
      if stringLength >= MaxSequence then cancelSequence()
      else if keep then sequence.append(c)

  private def stringEsc(c: Char): Unit =
    if c == '\\' then endControlString()
    else
      sequence.clear()
      sequenceLength = 0
      intermediates = 0
      privatePrefix = 0
      state = ParseState.Escape
      escape(c)

  private def endControlString(): Unit =
    if sequence.nonEmpty then applyOsc(sequence.result())
    cancelSequence()

  private def applyOsc(payload: String): Unit =
    if payload.startsWith("0;") || payload.startsWith("2;") then
      val sanitized = TerminalText.stripOscControls(payload.drop(2))
      windowTitle = AnsiParser.truncateCluster(sanitized, MaxTitleLength)
    else if payload.startsWith("8;") then
      val afterCode = payload.drop(2)
      val separator = afterCode.indexOf(';')
      if separator >= 0 then
        val rawUri = afterCode.drop(separator + 1)
        activeStyle = sanitizeLink(rawUri).fold(activeStyle.withoutLink)(activeStyle.withLink)

  private def dispatchCsi(prefix: Char, rawParams: String, finalChar: Char): Unit =
    if prefix == '?' then dispatchDecPrivate(rawParams, finalChar)
    else if prefix != 0 then ()
    else
      finalChar match
        case 'm'       => activeStyle = AnsiParser.applySgr(activeStyle, rawParams)
        case 'H' | 'f' =>
          val row = parseParam(rawParams, 0, 1, 1, rows)
          val col = parseParam(rawParams, 1, 1, 1, cols)
          cursorRow = row - 1
          cursorCol = col - 1
          pendingWrap = false
          invalidateLastPrint()
        case 'A'       =>
          val n = parseParam(rawParams, 0, 1, 1, rows)
          cursorRow = math.max(0, cursorRow - n)
          pendingWrap = false
          invalidateLastPrint()
        case 'B'       =>
          val n = parseParam(rawParams, 0, 1, 1, rows)
          cursorRow = math.min(rows - 1, cursorRow + n)
          pendingWrap = false
          invalidateLastPrint()
        case 'C'       =>
          val n = parseParam(rawParams, 0, 1, 1, cols)
          cursorCol = math.min(cols - 1, cursorCol + n)
          pendingWrap = false
          invalidateLastPrint()
        case 'D'       =>
          val n = parseParam(rawParams, 0, 1, 1, cols)
          cursorCol = math.max(0, cursorCol - n)
          pendingWrap = false
          invalidateLastPrint()
        case 'E'       =>
          val n = parseParam(rawParams, 0, 1, 1, rows)
          cursorRow = math.min(rows - 1, cursorRow + n)
          cursorCol = 0
          pendingWrap = false
          invalidateLastPrint()
        case 'F'       =>
          val n = parseParam(rawParams, 0, 1, 1, rows)
          cursorRow = math.max(0, cursorRow - n)
          cursorCol = 0
          pendingWrap = false
          invalidateLastPrint()
        case 'G'       =>
          val col = parseParam(rawParams, 0, 1, 1, cols)
          cursorCol = col - 1
          pendingWrap = false
          invalidateLastPrint()
        case 'd'       =>
          val row = parseParam(rawParams, 0, 1, 1, rows)
          cursorRow = row - 1
          pendingWrap = false
          invalidateLastPrint()
        case 'J'       => eraseInDisplay(parseParamExact(rawParams, 0, 0))
        case 'K'       => eraseInLine(parseParamExact(rawParams, 0, 0))
        case 'L'       => insertLines(parseParam(rawParams, 0, 1, 1, rows))
        case 'M'       => deleteLines(parseParam(rawParams, 0, 1, 1, rows))
        case '@'       => insertChars(parseParam(rawParams, 0, 1, 1, cols))
        case 'P'       => deleteChars(parseParam(rawParams, 0, 1, 1, cols))
        case 'X'       => eraseChars(parseParam(rawParams, 0, 1, 1, cols))
        case 'S'       => scrollUp(parseParam(rawParams, 0, 1, 1, rows))
        case 'T'       => scrollDown(parseParam(rawParams, 0, 1, 1, rows))
        case 'r'       => setScrollRegion(rawParams)
        case 's'       => saveCursor()
        case 'u'       => restoreCursor()
        case _         => ()

  private def dispatchDecPrivate(rawParams: String, finalChar: Char): Unit =
    if finalChar == 'h' || finalChar == 'l' then
      val enable = finalChar == 'h'
      val parts  = rawParams.split(";", -1)
      val limit  = math.min(parts.length, MaxParams)
      var i      = 0
      while i < limit do
        parseIntBounded(parts(i), -1, -1, 100_000) match
          case 1    => applicationCursorFlag = enable
          case 7    =>
            autoWrapFlag = enable
            if !enable then pendingWrap = false
          case 25   => cursorVisibleFlag = enable
          case 47   => switchScreen(toAlt = enable, clearOnEnter = false, restoreCursorOnLeave = false)
          case 1047 => switchScreen(toAlt = enable, clearOnEnter = true, restoreCursorOnLeave = false)
          case 1049 => switchScreen(toAlt = enable, clearOnEnter = true, restoreCursorOnLeave = true)
          case 2004 => bracketedPasteFlag = enable
          case _    => ()
        i += 1

  private def switchScreen(toAlt: Boolean, clearOnEnter: Boolean, restoreCursorOnLeave: Boolean): Unit =
    if toAlt && !usingAlt then
      if restoreCursorOnLeave then savedPrimary = snapshotCursor()
      usingAlt = true
      if clearOnEnter then alternate.clear(Style.Default)
      scrollTop = 0
      scrollBottom = rows - 1
      if clearOnEnter then
        cursorCol = 0
        cursorRow = 0
      pendingWrap = false
      invalidateLastPrint()
    else if !toAlt && usingAlt then
      usingAlt = false
      scrollTop = 0
      scrollBottom = rows - 1
      if restoreCursorOnLeave then applySavedCursor(savedPrimary)
      else
        cursorCol = clamp(cursorCol, 0, cols - 1)
        cursorRow = clamp(cursorRow, 0, rows - 1)
      pendingWrap = false
      invalidateLastPrint()

  private def saveCursor(): Unit =
    val snap = snapshotCursor()
    if usingAlt then savedAlt = snap else savedPrimary = snap

  private def restoreCursor(): Unit =
    applySavedCursor(if usingAlt then savedAlt else savedPrimary)
    invalidateLastPrint()

  private def snapshotCursor(): SavedCursor =
    SavedCursor(cursorCol, cursorRow, activeStyle, autoWrapFlag, pendingWrap)

  private def applySavedCursor(saved: SavedCursor): Unit =
    cursorCol = clamp(saved.col, 0, cols - 1)
    cursorRow = clamp(saved.row, 0, rows - 1)
    activeStyle = saved.style
    autoWrapFlag = saved.autoWrap
    pendingWrap = saved.pendingWrap

  private def setScrollRegion(rawParams: String): Unit =
    val top = parseParam(rawParams, 0, 1, 1, rows) - 1
    val bot = parseParam(rawParams, 1, rows, 1, rows) - 1
    if top < bot then
      scrollTop = top
      scrollBottom = bot
      cursorCol = 0
      cursorRow = 0
      pendingWrap = false
      invalidateLastPrint()

  private def eraseInDisplay(mode: Int): Unit =
    val style = eraseStyle
    mode match
      case 0 =>
        activeGrid.row(cursorRow).eraseRange(cursorCol, cols, style)
        var r = cursorRow + 1
        while r < rows do
          activeGrid.row(r).clear(style)
          r += 1
      case 1 =>
        var r = 0
        while r < cursorRow do
          activeGrid.row(r).clear(style)
          r += 1
        activeGrid.row(cursorRow).eraseRange(0, math.min(cols, cursorCol + 1), style)
      case 2 =>
        activeGrid.clear(style)
      case 3 =>
        scrollback.clear()
      case _ => ()
    invalidateLastPrint()

  private def eraseInLine(mode: Int): Unit =
    val style = eraseStyle
    mode match
      case 0 => activeGrid.row(cursorRow).eraseRange(cursorCol, cols, style)
      case 1 => activeGrid.row(cursorRow).eraseRange(0, math.min(cols, cursorCol + 1), style)
      case 2 => activeGrid.row(cursorRow).clear(style)
      case _ => ()
    invalidateLastPrint()

  private def insertLines(count: Int): Unit =
    if cursorRow >= scrollTop && cursorRow <= scrollBottom then
      val n = math.min(count, scrollBottom - cursorRow + 1)
      activeGrid.scrollRegionDown(cursorRow, scrollBottom, n, eraseStyle)
      invalidateLastPrint()

  private def deleteLines(count: Int): Unit =
    if cursorRow >= scrollTop && cursorRow <= scrollBottom then
      val n = math.min(count, scrollBottom - cursorRow + 1)
      activeGrid.scrollRegionUp(cursorRow, scrollBottom, n, eraseStyle)
      invalidateLastPrint()

  private def insertChars(count: Int): Unit =
    val n = math.min(count, cols - cursorCol)
    activeGrid.row(cursorRow).insertBlanks(cursorCol, n, eraseStyle)
    invalidateLastPrint()

  private def deleteChars(count: Int): Unit =
    val n = math.min(count, cols - cursorCol)
    activeGrid.row(cursorRow).deleteCells(cursorCol, n, eraseStyle)
    invalidateLastPrint()

  private def eraseChars(count: Int): Unit =
    val n = math.min(count, cols - cursorCol)
    activeGrid.row(cursorRow).eraseRange(cursorCol, math.min(cols, cursorCol + n), eraseStyle)
    invalidateLastPrint()

  private def lineFeed(): Unit =
    if cursorRow == scrollBottom then scrollUp(1)
    else if cursorRow < rows - 1 then cursorRow += 1

  private def reverseIndex(): Unit =
    if cursorRow == scrollTop then scrollDown(1)
    else if cursorRow > 0 then cursorRow -= 1

  private def scrollUp(count: Int): Unit =
    val regionHeight = scrollBottom - scrollTop + 1
    val n            = math.min(count, regionHeight)
    if !usingAlt && scrollTop == 0 then
      var i = 0
      while i < n do
        pushScrollback(primary.row(i))
        i += 1
    activeGrid.scrollRegionUp(scrollTop, scrollBottom, n, eraseStyle)
    invalidateLastPrint()

  private def scrollDown(count: Int): Unit =
    val regionHeight = scrollBottom - scrollTop + 1
    val n            = math.min(count, regionHeight)
    activeGrid.scrollRegionDown(scrollTop, scrollBottom, n, eraseStyle)
    invalidateLastPrint()

  private def pushScrollback(row: TermRow): Unit =
    if maxScrollback > 0 then
      scrollback.append(row.copyRow())
      while scrollback.size > maxScrollback do
        val _ = scrollback.removeHead()

  private def printCodePoint(cp: Int): Unit =
    if !TerminalText.isBidiControl(cp) && !Character.isISOControl(cp) then
      if cp >= 0x20 && cp <= 0x7e && !pendingWrap then
        val row = activeGrid.row(cursorRow)
        val sym = CharWidth.asciiSymbol(cp.toChar)
        row.writeNarrow(cursorCol, Cell(sym, activeStyle))
        lastPrintRow = cursorRow
        lastPrintCol = cursorCol
        if cursorCol + 1 < cols then cursorCol += 1
        else pendingWrap = autoWrapFlag
      else
        val ch = if cp >= 0x20 && cp <= 0x7e then CharWidth.asciiSymbol(cp.toChar) else Character.toString(cp)
        if !tryJoinWithPrevious(ch) then
          val w = CharWidth.ofCluster(ch)
          if w > 0 then
            if pendingWrap then
              cursorCol = 0
              lineFeed()
              pendingWrap = false
            writeCluster(ch, w)

  private def tryJoinWithPrevious(ch: String): Boolean =
    if lastPrintRow == cursorRow && lastPrintCol >= 0 && lastPrintCol < cols then
      val row     = activeGrid.row(lastPrintRow)
      val prev    = row.cells(lastPrintCol)
      val prevSym = prev.symbol
      if prevSym.nonEmpty && prevSym.length + ch.length <= AnsiParser.MaxClusterLength then
        val combined = prevSym + ch
        val clusters = CharWidth.graphemeClusters(combined)
        val first    = if clusters.hasNext then clusters.next() else ""
        if first == combined && !clusters.hasNext then
          val oldW = if row.isWideAt(lastPrintCol) then 2 else 1
          val newW = CharWidth.ofCluster(combined)
          if newW == oldW then
            row.cells(lastPrintCol) = Cell(combined, prev.style)
            true
          else if newW == 2 && oldW == 1 && lastPrintCol + 1 < cols then
            row.clearClusterAt(lastPrintCol + 1)
            row.cells(lastPrintCol) = Cell(combined, prev.style)
            row.cells(lastPrintCol + 1) = Cell.Empty
            row.continuations(lastPrintCol + 1) = true
            if cursorCol == lastPrintCol + 1 then
              if lastPrintCol + 2 < cols then cursorCol = lastPrintCol + 2
              else
                cursorCol = cols - 1
                pendingWrap = autoWrapFlag
            true
          else false
        else false
      else false
    else false

  private def writeCluster(cluster: String, width: Int): Unit =
    val bounded = AnsiParser.truncateCluster(cluster, AnsiParser.MaxClusterLength)
    if width == 2 then
      if cols == 1 then
        activeGrid.row(cursorRow).writeNarrow(0, Cell(" ", activeStyle))
        lastPrintRow = cursorRow
        lastPrintCol = 0
        pendingWrap = false
      else if cursorCol == cols - 1 && !autoWrapFlag then
        activeGrid.row(cursorRow).writeNarrow(cols - 1, Cell(" ", activeStyle))
        lastPrintRow = cursorRow
        lastPrintCol = cols - 1
        pendingWrap = false
      else
        if cursorCol == cols - 1 then
          activeGrid.row(cursorRow).writeNarrow(cols - 1, Cell(" ", eraseStyle))
          cursorCol = 0
          lineFeed()
        val row = activeGrid.row(cursorRow)
        row.writeWide(cursorCol, Cell(bounded, activeStyle))
        lastPrintRow = cursorRow
        lastPrintCol = cursorCol
        if cursorCol + 2 < cols then cursorCol += 2
        else
          cursorCol = cols - 1
          pendingWrap = autoWrapFlag
    else
      val row = activeGrid.row(cursorRow)
      row.writeNarrow(cursorCol, Cell(bounded, activeStyle))
      lastPrintRow = cursorRow
      lastPrintCol = cursorCol
      if cursorCol + 1 < cols then cursorCol += 1
      else pendingWrap = autoWrapFlag

object TerminalEmulator:

  /** Minimum terminal width/height in cells. */
  val MinDimension: Int = 1

  /** Maximum terminal width/height in cells. */
  val MaxDimension: Int = 500

  /** Default scrollback ring capacity in rows. */
  val DefaultMaxScrollback: Int = 2000

  /** Hard ceiling on scrollback ring capacity. */
  val MaxScrollbackLimit: Int = 50_000

  /** Maximum UTF-16 code units buffered for a CSI, OSC, DCS, APC, PM, or SOS sequence. */
  val MaxSequence: Int = 4096

  /** Maximum UTF-16 code units retained for OSC 0 / OSC 2 window titles. */
  val MaxTitleLength: Int = 256

  /** Maximum UTF-16 code units retained for OSC 8 hyperlink URIs. */
  val MaxLinkLength: Int = 2048

  /** Constructs a bounded [[TerminalEmulator]], clamping `initialWidth`/`initialHeight` to `1..500` and `maxScrollback`
    * to `0..50_000`.
    */
  def apply(
      initialWidth: Int,
      initialHeight: Int,
      maxScrollback: Int = DefaultMaxScrollback,
  ): TerminalEmulator =
    new TerminalEmulator(
      clamp(initialWidth, MinDimension, MaxDimension),
      clamp(initialHeight, MinDimension, MaxDimension),
      clamp(maxScrollback, 0, MaxScrollbackLimit),
    )

  /** Maximum UTF-16 code units forwarded from pasted text when bracketed-paste encoding is active. */
  val MaxPasteLength: Int = 1024 * 1024

  private val MaxParams: Int      = 32
  private val TabStop: Int        = 8
  private val Esc: Char           = '\u001b'
  private val Bel: Char           = '\u0007'
  private val CsiC1: Char         = '\u009b'
  private val InvalidPrefix: Char = '\uffff'
  private val BracketEnd          = "\u001b[201~"

  private val AllowedLinkSchemes: Set[String] = Set("http", "https", "mailto")

  private enum ParseState:
    case Ground, Escape, EscIntermediate, Csi, Osc, ControlString, StringEsc

  private final case class SavedCursor(
      col: Int,
      row: Int,
      style: Style,
      autoWrap: Boolean,
      pendingWrap: Boolean,
  ):
    def clamped(cols: Int, rows: Int): SavedCursor =
      copy(col = clamp(col, 0, cols - 1), row = clamp(row, 0, rows - 1), pendingWrap = false)

  private object SavedCursor:
    val initial: SavedCursor = SavedCursor(0, 0, Style.Default, autoWrap = true, pendingWrap = false)

  /** Sanitizes an OSC 8 hyperlink URI: strips control/bidi characters, caps length, and allows only `http`, `https`,
    * and `mailto` schemes. Empty or disallowed URIs return `None` (closing any active link).
    */
  private[core] def sanitizeLink(raw: String): Option[String] =
    val cleaned = TerminalText.stripOscControls(raw).trim
    if cleaned.isEmpty then None
    else
      val bounded = AnsiParser.truncateCluster(cleaned, MaxLinkLength)
      val colon   = bounded.indexOf(':')
      if colon > 0 then
        val scheme = bounded.take(colon).toLowerCase(Locale.ROOT)
        Option.when(AllowedLinkSchemes.contains(scheme))(bounded)
      else None

  /** Encodes a [[KeyEvent]] into the VT100/xterm byte sequence expected by a child PTY/shell.
    *
    * Respects `applicationCursor` (DEC mode 1) for unmodified arrows, `Home`, and `End`. Unsupported keys (lock keys,
    * media keys, bare modifiers, invalid function-key numbers) encode to `""`.
    */
  def encodeKey(event: KeyEvent, applicationCursor: Boolean = false): String =
    val shift   = event.modifiers.hasAny(KeyModifiers.Shift)
    val alt     = event.modifiers.hasAny(KeyModifiers.Alt)
    val ctrl    = event.modifiers.hasAny(KeyModifiers.Ctrl)
    val modCode = 1 + (if shift then 1 else 0) + (if alt then 2 else 0) + (if ctrl then 4 else 0)

    event.code match
      case KeyCode.Char(cp) if Character.isValidCodePoint(cp) => encodeChar(cp, ctrl, alt)
      case KeyCode.Enter                                      => if alt then "\u001b\r" else "\r"
      case KeyCode.Escape                                     => if alt then "\u001b\u001b" else "\u001b"
      case KeyCode.Backspace                                  => encodeBackspace(ctrl, alt)
      case KeyCode.Tab                                        => if shift && !ctrl && !alt then "\u001b[Z" else "\t"
      case KeyCode.Up                                         => encodeCursorKey('A', modCode, applicationCursor)
      case KeyCode.Down                                       => encodeCursorKey('B', modCode, applicationCursor)
      case KeyCode.Right                                      => encodeCursorKey('C', modCode, applicationCursor)
      case KeyCode.Left                                       => encodeCursorKey('D', modCode, applicationCursor)
      case KeyCode.Home                                       => encodeCursorKey('H', modCode, applicationCursor)
      case KeyCode.End                                        => encodeCursorKey('F', modCode, applicationCursor)
      case KeyCode.Insert                                     => encodeTildeKey(2, modCode)
      case KeyCode.Delete                                     => encodeTildeKey(3, modCode)
      case KeyCode.PageUp                                     => encodeTildeKey(5, modCode)
      case KeyCode.PageDown                                   => encodeTildeKey(6, modCode)
      case KeyCode.F(n)                                       => encodeFunctionKey(n, modCode)
      case _                                                  => ""

  /** Encodes pasted text for transmission to a child PTY/shell. When `bracketed` is true, strips `CSI 201 ~` breakout
    * sequences (including 8-bit C1 `\u009b`, leading-zero, parameterized, and nested attempts) in linear time, strips
    * any remaining raw `ESC`/C1 controls, caps input at [[MaxPasteLength]], and wraps the text in
    * `ESC [ 200 ~ ... ESC [ 201 ~`.
    */
  def encodePaste(text: String, bracketed: Boolean): String =
    if !bracketed then text
    else
      val bounded = if text.length > MaxPasteLength then AnsiParser.truncateCluster(text, MaxPasteLength) else text
      s"\u001b[200~${stripBreakout(bounded)}$BracketEnd"

  private def encodeChar(cp: Int, ctrl: Boolean, alt: Boolean): String =
    val base =
      if ctrl then encodeCtrlCodePoint(cp)
      else Character.toString(cp)
    if base.isEmpty then ""
    else if alt then s"\u001b$base"
    else base

  private def encodeCtrlCodePoint(cp: Int): String =
    if (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') then (cp & 0x1f).toChar.toString
    else
      cp match
        case '@' | ' ' | '2'       => "\u0000"
        case '[' | '3'             => "\u001b"
        case '\\' | '4'            => "\u001c"
        case ']' | '5'             => "\u001d"
        case '^' | '6'             => "\u001e"
        case '_' | '/' | '7' | '-' => "\u001f"
        case '?' | '8'             => "\u007f"
        case _                     => Character.toString(cp)

  private def encodeBackspace(ctrl: Boolean, alt: Boolean): String =
    val base = if ctrl then "\u0008" else "\u007f"
    if alt then s"\u001b$base" else base

  private def encodeCursorKey(letter: Char, modCode: Int, applicationCursor: Boolean): String =
    if modCode == 1 then
      val prefix = if applicationCursor then "\u001bO" else "\u001b["
      s"$prefix$letter"
    else s"\u001b[1;$modCode$letter"

  private def encodeTildeKey(code: Int, modCode: Int): String =
    if modCode == 1 then s"\u001b[$code~"
    else s"\u001b[$code;$modCode~"

  private def encodeFunctionKey(n: Int, modCode: Int): String =
    n match
      case 1  => encodeSs3OrMod('P', modCode)
      case 2  => encodeSs3OrMod('Q', modCode)
      case 3  => encodeSs3OrMod('R', modCode)
      case 4  => encodeSs3OrMod('S', modCode)
      case 5  => encodeTildeKey(15, modCode)
      case 6  => encodeTildeKey(17, modCode)
      case 7  => encodeTildeKey(18, modCode)
      case 8  => encodeTildeKey(19, modCode)
      case 9  => encodeTildeKey(20, modCode)
      case 10 => encodeTildeKey(21, modCode)
      case 11 => encodeTildeKey(23, modCode)
      case 12 => encodeTildeKey(24, modCode)
      case _  => ""

  private def encodeSs3OrMod(letter: Char, modCode: Int): String =
    if modCode == 1 then s"\u001bO$letter"
    else s"\u001b[1;$modCode$letter"

  /** Linear-time removal of `CSI 0*201(;...)? ~` breakouts (both `ESC [` and 8-bit C1 `\u009b`), collapsing nested
    * attempts such as `\u009b20ESC[201~1~`, followed by stripping any remaining raw `ESC` or C1 control bytes.
    */
  private def stripBreakout(text: String): String =
    val out = StringBuilder(text.length)
    var i   = 0
    while i < text.length do
      val ch = text.charAt(i)
      out.append(ch)
      if ch == '~' then
        val drop = breakoutSuffixLength(out)
        if drop > 0 then out.setLength(out.length - drop)
      i += 1
    stripEscAndC1(out)

  private def breakoutSuffixLength(buf: StringBuilder): Int =
    val len   = buf.length
    var pos   = len - 2
    while pos >= 0 && isCsiParamChar(buf.charAt(pos)) do pos -= 1
    val start =
      if pos >= 0 && buf.charAt(pos) == CsiC1 then pos
      else if pos >= 1 && buf.charAt(pos) == '[' && buf.charAt(pos - 1) == Esc then pos - 1
      else -1
    if start < 0 then 0
    else
      val paramStart = if buf.charAt(start) == CsiC1 then start + 1 else start + 2
      var p          = paramStart
      while p < len - 1 && buf.charAt(p) == '0' do p += 1
      val is201      = p + 3 <= len - 1 &&
        buf.charAt(p) == '2' && buf.charAt(p + 1) == '0' && buf.charAt(p + 2) == '1' &&
        (p + 3 == len - 1 || buf.charAt(p + 3) == ';' || buf.charAt(p + 3) == ':')
      if is201 then len - start else 0

  private def isCsiParamChar(c: Char): Boolean =
    (c >= '0' && c <= '9') || c == ';' || c == ':'

  private def stripEscAndC1(buf: StringBuilder): String =
    val len    = buf.length
    var hasBad = false
    var i      = 0
    while i < len && !hasBad do
      val c = buf.charAt(i)
      if c == Esc || (c >= 0x80 && c <= 0x9f) then hasBad = true
      i += 1
    if !hasBad then buf.result()
    else
      val cleaned = StringBuilder(len)
      var j       = 0
      while j < len do
        val c = buf.charAt(j)
        if c != Esc && !(c >= 0x80 && c <= 0x9f) then cleaned.append(c)
        j += 1
      cleaned.result()

  private def parseParam(rawParams: String, index: Int, default: Int, minVal: Int, maxVal: Int): Int =
    val value  = parseParamExact(rawParams, index, default)
    val zeroed = if value == 0 then default else value
    clamp(zeroed, minVal, maxVal)

  private def parseParamExact(rawParams: String, index: Int, default: Int): Int =
    if rawParams.isEmpty then default
    else
      var currentStart = 0
      var currentIdx   = 0
      var i            = 0
      var result       = default
      var found        = false
      while i <= rawParams.length && !found do
        if i == rawParams.length || rawParams.charAt(i) == ';' then
          if currentIdx == index then
            val part = rawParams.slice(currentStart, i)
            result = parseIntBounded(part, default, 0, MaxDimension * 100)
            found = true
          currentIdx += 1
          currentStart = i + 1
        i += 1
      result

  private def parseIntBounded(part: String, default: Int, minVal: Int, maxVal: Int): Int =
    if part.isEmpty then default
    else
      var acc   = 0L
      var valid = true
      var i     = 0
      while i < part.length && valid do
        val c = part.charAt(i)
        if c >= '0' && c <= '9' then
          if acc <= maxVal.toLong then acc = acc * 10L + (c - '0')
        else valid = false
        i += 1
      if !valid then default
      else clamp(acc.toInt, minVal, maxVal)

  private def clamp(value: Int, minVal: Int, maxVal: Int): Int =
    math.max(minVal, math.min(maxVal, value))

  private final class TermRow(val cols: Int):
    val cells: Array[Cell]            = Array.fill(cols)(Cell.Empty)
    val continuations: Array[Boolean] = new Array[Boolean](cols)

    def isWideAt(col: Int): Boolean =
      col >= 0 && col + 1 < cols && continuations(col + 1)

    def clear(style: Style): Unit =
      val blank = if style == Style.Default then Cell.Empty else Cell(" ", style)
      var i     = 0
      while i < cols do
        cells(i) = blank
        continuations(i) = false
        i += 1

    def clearClusterAt(col: Int): Unit =
      if col >= 0 && col < cols then
        if continuations(col) && col > 0 then
          cells(col - 1) = Cell(" ", cells(col - 1).style)
          cells(col) = Cell.Empty
          continuations(col) = false
        else if col + 1 < cols && continuations(col + 1) then
          cells(col + 1) = Cell(" ", cells(col).style)
          continuations(col + 1) = false

    def writeNarrow(col: Int, cell: Cell): Unit =
      if col >= 0 && col < cols then
        clearClusterAt(col)
        cells(col) = cell
        continuations(col) = false

    def writeWide(col: Int, cell: Cell): Unit =
      if col >= 0 && col + 1 < cols then
        clearClusterAt(col)
        clearClusterAt(col + 1)
        cells(col) = cell
        continuations(col) = false
        cells(col + 1) = Cell.Empty
        continuations(col + 1) = true

    def eraseRange(from: Int, until: Int, style: Style): Unit =
      val start = clamp(from, 0, cols)
      val stop  = clamp(until, start, cols)
      val blank = if style == Style.Default then Cell.Empty else Cell(" ", style)
      if start < stop then
        clearClusterAt(start)
        clearClusterAt(stop - 1)
        var i = start
        while i < stop do
          cells(i) = blank
          continuations(i) = false
          i += 1

    def insertBlanks(at: Int, count: Int, style: Style): Unit =
      if at >= 0 && at < cols && count > 0 then
        val n       = math.min(count, cols - at)
        val blank   = if style == Style.Default then Cell.Empty else Cell(" ", style)
        if continuations(at) then clearClusterAt(at)
        val cutWide = at + n < cols && continuations(cols - n)
        var i       = cols - 1
        while i >= at + n do
          cells(i) = cells(i - n)
          continuations(i) = continuations(i - n)
          i -= 1
        var j       = at
        while j < at + n do
          cells(j) = blank
          continuations(j) = false
          j += 1
        if cutWide then
          cells(cols - 1) = blank
          continuations(cols - 1) = false

    def deleteCells(at: Int, count: Int, style: Style): Unit =
      if at >= 0 && at < cols && count > 0 then
        val n     = math.min(count, cols - at)
        val blank = if style == Style.Default then Cell.Empty else Cell(" ", style)
        if continuations(at) then clearClusterAt(at)
        if at + n < cols && continuations(at + n) then clearClusterAt(at + n)
        var i     = at
        while i < cols - n do
          cells(i) = cells(i + n)
          continuations(i) = continuations(i + n)
          i += 1
        var j     = cols - n
        while j < cols do
          cells(j) = blank
          continuations(j) = false
          j += 1

    def copyRow(): TermRow =
      val cloned = new TermRow(cols)
      System.arraycopy(cells, 0, cloned.cells, 0, cols)
      System.arraycopy(continuations, 0, cloned.continuations, 0, cols)
      cloned

    def resized(newCols: Int): TermRow =
      val next = new TermRow(newCols)
      val copy = math.min(cols, newCols)
      System.arraycopy(cells, 0, next.cells, 0, copy)
      System.arraycopy(continuations, 0, next.continuations, 0, copy)
      if newCols > 0 && copy == newCols && copy < cols && continuations(copy) then
        next.cells(newCols - 1) = Cell(" ", next.cells(newCols - 1).style)
        next.continuations(newCols - 1) = false
      next

  private final class ScreenGrid(val cols: Int, val rows: Int):
    private val grid: Array[TermRow] = Array.tabulate(rows)(_ => new TermRow(cols))

    def row(index: Int): TermRow = grid(index)

    def clear(style: Style): Unit =
      var r = 0
      while r < rows do
        grid(r).clear(style)
        r += 1

    private def reverseSlice(from: Int, to: Int): Unit =
      var lo = from
      var hi = to
      while lo < hi do
        val tmp = grid(lo)
        grid(lo) = grid(hi)
        grid(hi) = tmp
        lo += 1
        hi -= 1

    private def clearRange(from: Int, to: Int, style: Style): Unit =
      var r = from
      while r <= to do
        grid(r).clear(style)
        r += 1

    /** Scrolls rows `top..bottom` up by `count`, recycling and clearing the wrapped `TermRow` instances in place.
      * Callers that retain evicted rows in scrollback must clone them first (see `pushScrollback`).
      */
    def scrollRegionUp(top: Int, bottom: Int, count: Int, style: Style): Unit =
      val height = bottom - top + 1
      val n      = math.min(count, height)
      if n > 0 then
        if n == 1 then
          val recycled = grid(top)
          var r        = top
          while r < bottom do
            grid(r) = grid(r + 1)
            r += 1
          recycled.clear(style)
          grid(bottom) = recycled
        else if n >= height then clearRange(top, bottom, style)
        else
          reverseSlice(top, top + n - 1)
          reverseSlice(top + n, bottom)
          reverseSlice(top, bottom)
          clearRange(bottom - n + 1, bottom, style)

    /** Scrolls rows `top..bottom` down by `count`, recycling and clearing the wrapped `TermRow` instances in place. */
    def scrollRegionDown(top: Int, bottom: Int, count: Int, style: Style): Unit =
      val height = bottom - top + 1
      val n      = math.min(count, height)
      if n > 0 then
        if n == 1 then
          val recycled = grid(bottom)
          var r        = bottom
          while r > top do
            grid(r) = grid(r - 1)
            r -= 1
          recycled.clear(style)
          grid(top) = recycled
        else if n >= height then clearRange(top, bottom, style)
        else
          reverseSlice(top, bottom - n)
          reverseSlice(bottom - n + 1, bottom)
          reverseSlice(top, bottom)
          clearRange(top, top + n - 1, style)

    def shiftUp(count: Int): Unit =
      scrollRegionUp(0, rows - 1, count, Style.Default)

    def resized(newCols: Int, newRows: Int): ScreenGrid =
      val next = new ScreenGrid(newCols, newRows)
      val copy = math.min(rows, newRows)
      var r    = 0
      while r < copy do
        next.grid(r) = grid(r).resized(newCols)
        r += 1
      next
