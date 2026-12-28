package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, KeyCode, KeyEvent, KeyModifiers, Position, Rect, StatefulWidget, Style}

/** Keymap mode for [[TextArea]]. */
enum EditKeymap:
  case Standard, Vim

/** Active Vim editing mode when [[TextAreaOptions.keymap]] is [[EditKeymap.Vim]]. */
enum VimMode:
  case Normal, Insert, Visual

/** Caller-owned multi-line editing state for [[TextArea]]: an [[EditBuffer]] of many lines.
  *
  * The cursor is `(line, column)` in cluster coordinates and can never split a combining sequence or emoji. Edits and
  * line joins re-segment affected lines; a splice inside a newly merged grapheme maps the cursor to that grapheme's end
  * (right affinity), identically for insertion, deletion and either join direction. Undo stores coalesced diffs — see
  * [[EditBuffer]].
  *
  * Control characters other than the `\n` that separates lines are dropped on the way in — by the constructor as well
  * as by [[insert]] — because a control is zero columns wide but still fills a whole `Cell`, so storing one
  * desynchronises the backend's cursor model from the terminal's.
  *
  * Render-thread-only. Every mutation raises `version` (see [[io.worxbend.tui.core.Versioned]]), so a DSL node that
  * paints this state notices a write made outside the event path — a background result applied on the render thread —
  * and schedules the frame that shows it, with no `Signal` write and no `requestRedraw()`.
  *
  * Incremental search lives here too: [[openSearch]], [[updateSearch]] as the query is typed, then [[nextMatch]] and
  * [[previousMatch]]; the widget draws the open prompt and underlines [[matches]].
  */
final class TextAreaState(initial: String = "", killRing: KillRing = KillRing())
    extends EditBuffer(initial, EditBufferMode.MultiLine, killRing):
  import TextAreaState.Match

  private[widgets] var scrollRow: Int = 0

  /** Horizontal scroll offset in *columns*, shared by every line — see [[TextArea.scrolledHorizontally]]. */
  private[widgets] var scrollColumn: Int = 0

  /** Cursor as `(line, column)` in cluster coordinates. */
  def cursor: (Int, Int) = (caret.line, caret.column)

  // --- soft wrap -------------------------------------------------------------------------------------------------

  /** The text width the last render wrapped at; `None` when it did not wrap (or nothing has rendered yet), which is
    * what makes Up and Down move by logical line. Written by [[TextArea.render]].
    */
  private[widgets] var wrapWidth: Option[Int] = None

  // Each line's wrap spans, keyed by the identity of the line's cluster vector: an edit replaces exactly the lines it
  // touches with new vectors and keeps every other one, so a line the edit did not touch — even one it shifted down —
  // finds its spans again, and only edited lines are wrapped anew. Dropped wholesale when the width changes.
  private var wrapCache      = java.util.IdentityHashMap[Vector[String], Vector[(Int, Int)]]()
  private var wrapCacheWidth = -1

  /** How many lines have been wrapped from scratch — an instrumentation hook for the cache above. */
  private[widgets] var wrapComputations: Long = 0L

  private def ensureWrapWidth(width: Int): Unit =
    if width != wrapCacheWidth then
      wrapCache = java.util.IdentityHashMap()
      wrapCacheWidth = width
      rowIndex = None

  /** Keeps only the entries of lines still in the document, so replaced line vectors do not pile up. */
  private def pruneByLiveLines[V <: AnyRef](
      cache: java.util.IdentityHashMap[Vector[String], V]
  ): java.util.IdentityHashMap[Vector[String], V] =
    val kept = java.util.IdentityHashMap[Vector[String], V]()
    clusterLines.foreach { line =>
      val entry = cache.get(line)
      if entry != null then // scalafix:ok DisableSyntax; Java identity map
        val _ = kept.put(line, entry)
    }
    kept

  /** The wrap spans of line `index` at `width`, from the cache when the line is unchanged. */
  private[widgets] def spansOf(index: Int, width: Int): Vector[(Int, Int)] =
    ensureWrapWidth(width)
    val line   = clusterLines(index)
    val cached = wrapCache.get(line)
    if cached != null then cached // scalafix:ok DisableSyntax; `IdentityHashMap.get` answers null for a missing key
    else
      wrapComputations += 1
      val spans = TextArea.wrapSpans(line, width)
      val _     = wrapCache.put(line, spans)
      spans

  private var rowIndex: Option[WrappedLineIndex] = None

  /** Cached row-count prefix sums. Width changes and line-count changes rebuild once; an ordinary edit only updates its
    * touched lines in logarithmic time. Looking up a visible row never constructs the invisible rows.
    */
  private[widgets] def rowsAt(width: Int): WrappedLineIndex =
    ensureWrapWidth(width)
    val index = rowIndex.getOrElse {
      val built = WrappedLineIndex(Array.tabulate(lineCount)(line => spansOf(line, width).size))
      rowIndex = Some(built)
      built
    }
    if wrapCache.size > 2 * lineCount then wrapCache = pruneByLiveLines(wrapCache)
    index

  override protected def textChanged(fromLine: Int, removedLines: Int, insertedLines: Int): Unit =
    if removedLines != insertedLines then rowIndex = None
    else
      rowIndex.foreach { index =>
        (fromLine until fromLine + insertedLines).foreach(line =>
          index.update(line, spansOf(line, wrapCacheWidth).size)
        )
      }

  /** Whether the caret is on the first visual row, not merely the first logical line. */
  def isFirstVisualRow: Boolean = caret.line == 0 && wrapWidth.forall(width => visualRow(width) == 0)

  /** Whether the caret is on the final visual row of the document. */
  def isLastVisualRow: Boolean = caret.line == lineCount - 1 && wrapWidth.forall { width =>
    val spans = spansOf(caret.line, width)
    visualRow(width) == spans.size - 1 + (if phantomRow(width) then 1 else 0)
  }

  private def visualRow(width: Int): Int =
    if phantomRow(width) then spansOf(caret.line, width).size
    else caretSpanIndex(width)

  /** Wrapped span index on `caret.line` containing `caret.column`, or the last span when at end of line. */
  private[widgets] def caretSpanIndex(width: Int): Int =
    val spans = spansOf(caret.line, width)
    spans.indexWhere((start, end) => caret.column >= start && caret.column < end) match
      case -1    => spans.size - 1
      case found => found

  /** Whether the caret stands on an extra empty row below a full final wrapped span of `caret.line`. */
  private[widgets] def phantomRow(width: Int): Boolean =
    val clusters     = clusterLines(caret.line)
    val (start, end) = spansOf(caret.line, width).last
    caret.column == clusters.size && end > start && ClusterRow.visibleWidth(clusters, start, end) >= width

  /** Global visual row index of the phantom row when [[phantomRow]] holds at `width`. */
  private[widgets] def phantomRowIndex(width: Int): Option[Int] =
    Option.when(phantomRow(width))(rowsAt(width).before(caret.line) + spansOf(caret.line, width).size)

  /** Up one row: under soft wrap the visual row above (the line's previous wrapped row, or the last row of the line
    * above), at the same display column; otherwise the line above. A no-op on the first row.
    */
  override def moveUp(select: Boolean = false): Unit =
    wrapWidth.fold(super.moveUp(select))(width => moveByRow(-1, width, select))

  /** Down one row — the mirror of [[moveUp]]. */
  override def moveDown(select: Boolean = false): Unit =
    wrapWidth.fold(super.moveDown(select))(width => moveByRow(1, width, select))

  /** One visual row up (`delta` -1) or down (1) at `width`, keeping the caret's display column within its row. */
  private def moveByRow(delta: Int, width: Int, select: Boolean): Unit =
    val clusters = clusterLines(caret.line)
    val spans    = spansOf(caret.line, width)
    val index    = caretSpanIndex(width)
    val (s, _)   = spans(index)
    // the caret past the end of a full last row stands on a phantom row of its own below it (see `TextArea`)
    val phantom  = phantomRow(width)
    val x        = if phantom then 0 else ClusterRow.visibleWidth(clusters, s, caret.column)
    val target   =
      if phantom && delta < 0 then Some((caret.line, index))
      else if index + delta >= 0 && index + delta < spans.size then Some((caret.line, index + delta))
      else if delta < 0 && caret.line > 0 then Some((caret.line - 1, spansOf(caret.line - 1, width).size - 1))
      else if delta > 0 && caret.line < lineCount - 1 then Some((caret.line + 1, 0))
      else None
    target.foreach { (line, row) =>
      val rows          = spansOf(line, width)
      val (from, until) = rows(row)
      moveTo(
        TextPosition(line, TextAreaState.columnAt(clusterLines(line), from, until, x, row == rows.size - 1)),
        select,
      )
    }

  override def lineCount: Int = super.lineCount

  def newline(): Unit = insert("\n")

  /** Inserts a newline carrying the leading whitespace before the caret (or selection start) onto the new line. */
  def newlineWithIndent(): Unit =
    val start  = selection.fold(caret)(_.start)
    val indent = TextAreaState.leadingWhitespace(clusterLines(start.line).take(start.column))
    insert("\n" + indent)

  /** Toggles `prefix` across the selected lines (or the caret line when nothing is selected) as a single undo step.
    * Removes `prefix` when every non-blank line in the range starts with it after leading whitespace; otherwise inserts
    * it at the minimum leading indent of the non-blank lines (or at column zero on a single blank line).
    */
  def toggleLineComment(prefix: String): Unit =
    if prefix.nonEmpty then
      val (fromLine, toLine) = selection match
        case None                      => (caret.line, caret.line)
        case Some(TextRange(from, to)) =>
          val last = if to.column == 0 && to.line > from.line then to.line - 1 else to.line
          (from.line, last)
      val lines              = clusterLines
      val range              = fromLine to toLine
      val rawLines           = range.map(idx => lines(idx).mkString)
      val nonBlank           = rawLines.filter(line => !line.forall(Character.isWhitespace))
      val removing           =
        nonBlank.nonEmpty && nonBlank.forall { line =>
          val indent = line.takeWhile(Character.isWhitespace).length
          line.startsWith(prefix, indent)
        }
      val minIndent          =
        if nonBlank.isEmpty then 0
        else nonBlank.map(line => line.takeWhile(Character.isWhitespace).length).min
      val updated            =
        if removing then
          rawLines.map { line =>
            if line.forall(Character.isWhitespace) then line
            else
              val indent = line.takeWhile(Character.isWhitespace).length
              line.take(indent) + line.drop(indent + prefix.length)
          }
        else if nonBlank.isEmpty then if range.size == 1 then Seq(prefix + rawLines.head) else rawLines
        else
          rawLines.map { line =>
            if line.forall(Character.isWhitespace) then line
            else line.take(minIndent) + prefix + line.drop(minIndent)
          }
      val originalCaret      = caret
      val prefixClusters     = GraphemeEdit.clustersOf(prefix).size
      val localIdx           = originalCaret.line - fromLine
      val lineDelta          =
        if localIdx >= 0 && localIdx < rawLines.size then
          val lineText = rawLines(localIdx)
          if removing && !lineText.forall(Character.isWhitespace) then
            val indentClusters = TextAreaState.leadingWhitespace(lines(originalCaret.line)).length
            if originalCaret.column > indentClusters then -prefixClusters else 0
          else if !removing && ((nonBlank.isEmpty && range.size == 1) || !lineText.forall(Character.isWhitespace)) then
            prefixClusters
          else 0
        else 0
      breakUndoGroup()
      replaceRange(
        TextPosition(fromLine, 0),
        TextPosition(toLine, lines(toLine).size),
        updated.mkString("\n"),
        EditKind.Other,
      )
      breakUndoGroup()
      moveTo(TextPosition(originalCaret.line, math.max(0, originalCaret.column + lineDelta)))

  /** Matching `()`, `[]`, or `{}` pair adjacent to the caret, within `maxScan` characters, in document order. */
  def matchingBrackets(maxScan: Int = TextArea.MaxBracketScan): Option[(TextPosition, TextPosition)] =
    TextArea.findMatchingBracket(clusterLines, caret, maxScan)

  // --- Vim modal editing -----------------------------------------------------------------------------------------

  private var currentVimMode: VimMode      = VimMode.Normal
  private var vimPendingG: Boolean         = false
  private var vimPendingOp: Option[Char]   = None
  private var vimRegister: String          = ""
  private var vimRegisterLinewise: Boolean = false

  /** Active Vim editing mode; only consulted when [[TextAreaOptions.keymap]] is [[EditKeymap.Vim]]. */
  def vimMode: VimMode = currentVimMode

  /** Switches the active Vim mode, clearing any pending operator or `g` prefix. Leaving [[VimMode.Visual]] clears the
    * selection.
    */
  def setVimMode(mode: VimMode): Unit =
    currentVimMode = mode
    vimPendingG = false
    vimPendingOp = None
    if mode != VimMode.Visual then clearSelection() else touch()

  /** Dispatches one key event under Vim modal rules. Returns `true` when the event was consumed. In [[VimMode.Insert]]
    * only `Esc` is consumed so normal typing, chords, and motion continue through the standard handler.
    */
  def handleVimKey(event: KeyEvent, autoIndent: Boolean = false, editable: Boolean = true): Boolean =
    currentVimMode match
      case VimMode.Insert =>
        event.code match
          case KeyCode.Escape =>
            setVimMode(VimMode.Normal)
            true
          case _              => false
      case VimMode.Normal => handleVimNormal(event, autoIndent, editable)
      case VimMode.Visual => handleVimVisual(event, editable)

  private def isVimChar(event: KeyEvent): Option[Char] =
    val mods = event.modifiers
    event.code match
      case KeyCode.Char(c) if !mods.hasAny(KeyModifiers.Ctrl) && !mods.hasAny(KeyModifiers.Alt) =>
        Some(c.toChar)
      case _                                                                                    => None

  private def moveVimWordForward(select: Boolean): Unit =
    val line = clusterLines(caret.line)
    val next = WordSpans.of(line).find(_._1 > caret.column).map(_._1)
    next match
      case Some(col)                          => moveTo(TextPosition(caret.line, col), select)
      case None if caret.line < lineCount - 1 =>
        val nextLine = clusterLines(caret.line + 1)
        val first    = WordSpans.of(nextLine).headOption.fold(0)(_._1)
        moveTo(TextPosition(caret.line + 1, first), select)
      case None                               => moveTo(TextPosition(caret.line, line.size), select)

  private def moveVimMotion(ch: Char, wasPendingG: Boolean, select: Boolean): Boolean =
    ch match
      case 'h' =>
        if caret.column > 0 then moveLeft(select)
        true
      case 'l' =>
        if caret.column < clusterLines(caret.line).size then moveRight(select)
        true
      case 'j' =>
        moveDown(select)
        true
      case 'k' =>
        moveUp(select)
        true
      case 'w' =>
        moveVimWordForward(select)
        true
      case 'b' =>
        moveWordLeft(select)
        true
      case '0' =>
        moveHome(select)
        true
      case '$' =>
        moveEnd(select)
        true
      case 'G' =>
        moveTo(TextPosition(lineCount - 1, 0), select)
        true
      case 'g' =>
        if wasPendingG then moveToStart(select)
        else vimPendingG = true
        true
      case _   => false

  private def handleVimNormal(event: KeyEvent, autoIndent: Boolean, editable: Boolean): Boolean =
    val wasPendingG  = vimPendingG
    val wasPendingOp = vimPendingOp
    vimPendingG = false
    vimPendingOp = None
    event.code match
      case KeyCode.Escape =>
        val hadPending = wasPendingG || wasPendingOp.isDefined
        if hadPending then touch()
        hadPending
      case KeyCode.Left   => { if caret.column > 0 then moveLeft(); true }
      case KeyCode.Right  => { if caret.column < clusterLines(caret.line).size then moveRight(); true }
      case KeyCode.Up     => { moveUp(); true }
      case KeyCode.Down   => { moveDown(); true }
      case KeyCode.Home   => { moveHome(); true }
      case KeyCode.End    => { moveEnd(); true }
      case _              =>
        isVimChar(event) match
          case Some(ch) =>
            ch match
              case 'd' if wasPendingOp.contains('d') && editable =>
                vimDeleteCurrentLine()
                true
              case 'y' if wasPendingOp.contains('y')             =>
                vimRegister = lineText(caret.line)
                vimRegisterLinewise = true
                true
              case 'd' if editable                               =>
                vimPendingOp = Some('d')
                true
              case 'y'                                           =>
                vimPendingOp = Some('y')
                true
              case 'v'                                           =>
                clearSelection()
                currentVimMode = VimMode.Visual
                touch()
                true
              case 'i' if editable                               =>
                currentVimMode = VimMode.Insert
                touch()
                true
              case 'a' if editable                               =>
                if caret.column < clusterLines(caret.line).size then moveRight()
                currentVimMode = VimMode.Insert
                touch()
                true
              case 'o' if editable                               =>
                moveEnd()
                if autoIndent then newlineWithIndent() else newline()
                currentVimMode = VimMode.Insert
                touch()
                true
              case 'O' if editable                               =>
                val indent = if autoIndent then TextAreaState.leadingWhitespace(clusterLines(caret.line)) else ""
                moveHome()
                insert(indent + "\n")
                moveUp()
                moveEnd()
                currentVimMode = VimMode.Insert
                touch()
                true
              case 'p' if editable                               =>
                vimPaste()
                true
              case 'u' if editable                               =>
                undo()
                true
              case 'x' if editable                               =>
                val line = clusterLines(caret.line)
                if caret.column < line.size then
                  vimRegister = line(caret.column)
                  vimRegisterLinewise = false
                  breakUndoGroup()
                  delete()
                  breakUndoGroup()
                true
              case other                                         => moveVimMotion(other, wasPendingG, select = false)
          case None     => false

  private def handleVimVisual(event: KeyEvent, editable: Boolean): Boolean =
    val wasPendingG = vimPendingG
    vimPendingG = false
    event.code match
      case KeyCode.Escape =>
        setVimMode(VimMode.Normal)
        true
      case KeyCode.Left   => { if caret.column > 0 then moveLeft(select = true); true }
      case KeyCode.Right  => { if caret.column < clusterLines(caret.line).size then moveRight(select = true); true }
      case KeyCode.Up     => { moveUp(select = true); true }
      case KeyCode.Down   => { moveDown(select = true); true }
      case KeyCode.Home   => { moveHome(select = true); true }
      case KeyCode.End    => { moveEnd(select = true); true }
      case _              =>
        isVimChar(event) match
          case Some('v')                   =>
            setVimMode(VimMode.Normal)
            true
          case Some('y')                   =>
            if selection.isDefined then
              vimRegister = selectedText
              vimRegisterLinewise = false
            setVimMode(VimMode.Normal)
            true
          case Some('d' | 'x') if editable =>
            if selection.isDefined then
              vimRegister = selectedText
              vimRegisterLinewise = false
              breakUndoGroup()
              delete()
              breakUndoGroup()
            setVimMode(VimMode.Normal)
            true
          case Some(other)                 => moveVimMotion(other, wasPendingG, select = true)
          case None                        => false

  private def vimDeleteCurrentLine(): Unit =
    val line = caret.line
    vimRegister = lineText(line)
    vimRegisterLinewise = true
    breakUndoGroup()
    if lineCount == 1 then replaceRange(TextPosition(0, 0), TextPosition(0, clusterLines(0).size), "", EditKind.Other)
    else if line < lineCount - 1 then replaceRange(TextPosition(line, 0), TextPosition(line + 1, 0), "", EditKind.Other)
    else
      val prevLen = clusterLines(line - 1).size
      replaceRange(TextPosition(line - 1, prevLen), TextPosition(line, clusterLines(line).size), "", EditKind.Other)
      moveHome()
    breakUndoGroup()

  private def vimPaste(): Unit =
    if vimRegister.nonEmpty || vimRegisterLinewise then
      breakUndoGroup()
      if vimRegisterLinewise then
        val targetLine = caret.line + 1
        moveEnd()
        insert("\n" + vimRegister)
        moveTo(TextPosition(targetLine, 0))
      else
        if caret.column < clusterLines(caret.line).size then moveRight()
        insert(vimRegister)
      breakUndoGroup()

  // --- multi-line lexing ----------------------------------------------------------------------------------------

  // The state each line ends in under `lexedWith`, with the very cluster vector the line had when it was lexed. A line
  // an edit did not touch keeps its vector, so after an edit the prefix of unchanged lines keeps its states and only the
  // lines from the first changed one down are lexed again — and only as far as a drawn row needs.
  private var lexedWith: Option[Lexer]            = None
  private var lexedSource: Vector[Vector[String]] = Vector.empty
  private val lexedLines                          = scala.collection.mutable.ArrayBuffer.empty[Vector[String]]
  private val lexedEnds                           = scala.collection.mutable.ArrayBuffer.empty[LexState]

  /** The [[LexState]] line `line` starts in under `lexer` — the state the line above it ended in. */
  private[widgets] def lexStateBefore(line: Int, lexer: Lexer, syntax: SyntaxTheme): LexState =
    val lines  = clusterLines
    if !lexedWith.exists(_ eq lexer) then
      lexedWith = Some(lexer)
      lexedLines.clear()
      lexedEnds.clear()
    else if !(lexedSource eq lines) then
      var valid = 0
      while valid < lexedLines.size && valid < lines.size && (lexedLines(valid) eq lines(valid)) do valid += 1
      lexedLines.dropRightInPlace(lexedLines.size - valid)
      lexedEnds.dropRightInPlace(lexedEnds.size - valid)
    lexedSource = lines
    val target = math.min(line, lines.size)
    while lexedEnds.size < target do
      val index = lexedEnds.size
      val start = if index == 0 then LexState.Initial else lexedEnds(index - 1)
      lexedEnds += lexer.highlightLine(lines(index).mkString, syntax, start).next
      lexedLines += lines(index)
    if target == 0 then LexState.Initial else lexedEnds(target - 1)

  // Each line's token styles, keyed like `wrapCache` by the identity of the line's cluster vector and checked against
  // the lexer, theme and start state they were lexed with: a repaint — a cursor blink included — lexes only the lines
  // an edit replaced or whose start state moved, and a wrapped line once rather than once per row.
  private var tokenCache = java.util.IdentityHashMap[Vector[String], TextAreaState.TokenStyles]()

  /** How many lines have been lexed for token styles — an instrumentation hook for the cache above. */
  private[widgets] var tokenComputations: Long = 0L

  /** Line `line`'s token styles under `lexer` and `syntax`, from the cache when the line, lexer, theme and start state
    * are the ones they were computed for; otherwise `compute` runs on the line's start state and its answer is kept.
    */
  private[widgets] def tokenStylesOf(line: Int, lexer: Lexer, syntax: SyntaxTheme)(
      compute: LexState => IndexedSeq[Style]
  ): IndexedSeq[Style] =
    val start    = lexStateBefore(line, lexer, syntax)
    val clusters = clusterLines(line)
    val cached   = tokenCache.get(clusters)
    if cached != null && cached.isFor(lexer, syntax, start) then // scalafix:ok DisableSyntax; Java identity map miss
      cached.styles
    else
      tokenComputations += 1
      val styles = compute(start)
      if tokenCache.size > 2 * lineCount then tokenCache = pruneByLiveLines(tokenCache)
      val _      = tokenCache.put(clusters, TextAreaState.TokenStyles(lexer, syntax, start, styles))
      styles

  // --- incremental search ----------------------------------------------------------------------------------------

  private var searchOrigin: Option[TextPosition]                  = None
  private var openQuery: Option[String]                           = None
  private var lastQuery: String                                   = ""
  private var matchCache: Option[(AnyRef, String, Vector[Match])] = None

  /** The query being typed while the search prompt is open (`None` once it closed) — what [[TextArea]] draws on its
    * bottom row as `/query`.
    */
  def search: Option[String] = openQuery

  /** Opens the search prompt with an empty query, remembering the caret so [[cancelSearch]] can return to it. */
  def openSearch(): Unit =
    searchOrigin = Some(caret)
    openQuery = Some("")
    touch()

  /** Sets the open prompt's query and jumps to the first match at or after where the search started, wrapping round;
    * the caret stays at the origin when nothing matches. Case-insensitive unless the query holds a capital letter;
    * matched grapheme by grapheme after NFC normalisation, like every searched view (see [[SearchState]]).
    */
  def updateSearch(query: String): Unit =
    if openQuery.isDefined then
      openQuery = Some(query)
      lastQuery = query
      touch()
      val origin = searchOrigin.getOrElse(caret)
      val found  = matches
      found.find(_.start >= origin).orElse(found.headOption) match
        case Some(hit) => moveTo(hit.start)
        case None      => moveTo(origin)

  /** Closes the prompt, leaving the caret on the match; [[nextMatch]] and [[previousMatch]] keep using the query. */
  def closeSearch(): Unit =
    openQuery = None
    searchOrigin = None
    touch()

  /** Closes the prompt and puts the caret back where the search started. */
  def cancelSearch(): Unit =
    searchOrigin.foreach(origin => moveTo(origin))
    lastQuery = ""
    closeSearch()

  /** Moves to the next match of the last query after the caret, wrapping round; answers whether there was one. */
  def nextMatch(): Boolean =
    val found = matches
    found.find(_.start > caret).orElse(found.headOption).map(hit => moveTo(hit.start)).isDefined

  /** Moves to the previous match of the last query before the caret, wrapping round. */
  def previousMatch(): Boolean =
    val found = matches
    found.findLast(_.start < caret).orElse(found.lastOption).map(hit => moveTo(hit.start)).isDefined

  /** Makes `query` the query [[matches]] answers for, without opening the prompt and without moving `version` — what a
    * [[TextArea]] rendered with a [[SearchState]] does each frame, so a search bar elsewhere drives this area's search.
    * An open `/` prompt keeps its own query.
    */
  private[widgets] def followQuery(query: String): Unit =
    if openQuery.isEmpty then lastQuery = query

  /** Every match of the last query, in document order — what [[TextArea]] underlines. Recomputed only when the text or
    * the query changed since the last call.
    */
  def matches: Vector[Match] =
    if lastQuery.isEmpty then Vector.empty else cachedMatches

  private def cachedMatches: Vector[Match] =
    val lines = clusterLines
    matchCache match
      case Some((seen, query, found)) if (seen eq lines) && query == lastQuery => found
      case _                                                                   =>
        val found = TextAreaState.find(lines, lastQuery)
        matchCache = Some((lines, lastQuery, found))
        found

object TextAreaState:

  /** Leading whitespace prefix of `clusters`. */
  private[widgets] def leadingWhitespace(clusters: Vector[String]): String =
    clusters.takeWhile(_.codePoints().allMatch(Character.isWhitespace)).mkString

  /** The cluster of row `[from, until)` of `clusters` that display column `x` (from the row's start) falls in — the
    * cluster to its left when `x` lands inside a wide one. A row that is not its line's last cannot hold the caret at
    * `until` (that is the next row's start), so the column clamps onto its last cluster.
    */
  private[widgets] def columnAt(clusters: Vector[String], from: Int, until: Int, x: Int, lastRow: Boolean): Int =
    var column = from
    var used   = 0
    while column < until && used + ClusterRow.renderedWidth(clusters(column)) <= x do
      used += ClusterRow.renderedWidth(clusters(column))
      column += 1
    if !lastRow && column == until && until > from then until - 1 else column

  /** Token styles cached for one line, with the lexer, theme and start state they were computed under. */
  private[widgets] final case class TokenStyles(
      lexer: Lexer,
      syntax: SyntaxTheme,
      start: LexState,
      styles: IndexedSeq[Style],
  ):
    def isFor(otherLexer: Lexer, otherSyntax: SyntaxTheme, otherStart: LexState): Boolean =
      (lexer eq otherLexer) && syntax == otherSyntax && start == otherStart

  /** One occurrence of a search query: `[start, end)` on a single line. */
  final case class Match(start: TextPosition, end: TextPosition)

  /** Every match of `query` over `lines`, through the matcher every searched view shares — see [[SearchHighlight]]. */
  private[widgets] def find(lines: Vector[Vector[String]], query: String): Vector[Match] =
    lines.indices.iterator.flatMap { line =>
      SearchHighlight.clusterMatches(lines(line), query).iterator.map { (start, end) =>
        Match(TextPosition(line, start), TextPosition(line, end))
      }
    }.toVector

/** Optional knobs for [[TextArea]]; `TextAreaOptions()` is the plain editor.
  *
  * @param lexer
  *   highlights each visible line through this [[Lexer]], its token styles patched over the editor's `style`; `None`
  *   draws every cell in `style`
  * @param wrap
  *   soft-wraps long lines at the editor's width — after a space where there is one, between graphemes where there is
  *   not — instead of scrolling horizontally. Up/Down then move by wrapped row, keeping the display column.
  * @param lineNumbers
  *   draws a gutter of right-aligned 1-based line numbers, as wide as the largest number plus one column; a wrapped
  *   line's continuation rows leave it blank
  * @param syntax
  *   the token colours the lexer paints with
  * @param selectionStyle
  *   patched over the selected clusters
  * @param matchStyle
  *   patched over every match of the state's search query
  * @param gutterStyle
  *   the line numbers' style
  * @param autoIndent
  *   carries leading whitespace from the current line when Enter inserts a newline
  * @param highlightMatchingBrackets
  *   highlights matching `()`, `[]`, or `{}` pairs adjacent to the caret within [[TextArea.MaxBracketScan]] characters
  * @param lineCommentPrefix
  *   when defined, enables `Ctrl+/` line comment toggling via [[TextAreaState.toggleLineComment]]
  * @param keymap
  *   standard modeless editing or opt-in Vim modal editing ([[EditKeymap.Vim]])
  */
final case class TextAreaOptions(
    lexer: Option[Lexer] = None,
    wrap: Boolean = false,
    lineNumbers: Boolean = false,
    syntax: SyntaxTheme = SyntaxTheme(),
    selectionStyle: Style = Style.Default.reverse,
    matchStyle: Style = Style.Default.underline,
    gutterStyle: Style = Style.Default.dim,
    autoIndent: Boolean = false,
    highlightMatchingBrackets: Boolean = false,
    lineCommentPrefix: Option[String] = None,
    keymap: EditKeymap = EditKeymap.Standard,
)

/** A multi-line text editor view: vertical and horizontal scroll follow the cursor, which renders as a highlighted cell
  * (`showCursor = false` for unfocused areas). Syntax highlighting is opt-in through [[TextAreaOptions.lexer]], soft
  * wrap through [[TextAreaOptions.wrap]] and a line-number gutter through [[TextAreaOptions.lineNumbers]]. An open
  * search ([[TextAreaState.openSearch]]) takes the bottom row for its `/query` prompt.
  *
  * Without wrap only the rows on screen are visited, each frame, so the cost follows the viewport rather than the
  * document. With wrap every line's row count is needed to place the viewport, but each line's wrap is cached on the
  * state and recomputed only when an edit changed the line (or the width changed), so a frame re-wraps only what was
  * edited.
  */
final case class TextArea(
    showCursor: Boolean = true,
    style: Style = Style.Default,
    cursorStyle: Style = Style.Default.reverse,
    options: TextAreaOptions = TextAreaOptions(),
) extends StatefulWidget[TextAreaState]:

  def render(area: Rect, buffer: Buffer, state: TextAreaState): Unit = draw(area, buffer, state, None)

  /** Draws the area searched for `search`'s query — the [[SearchState]] path [[Log]] and [[ScrollView]] take, so a
    * `searchBar` elsewhere drives this editor's search. The area's matches are recorded on `search` in content
    * coordinates (line, display column), painted in `matchStyle` and the current one in `currentMatchStyle`, and each
    * move of the search — a new query, `next`, `previous` — puts the caret on the current match, which scrolls it into
    * view. The editor's own `/` prompt, while open, keeps its own query. Render thread only.
    */
  def render(
      area: Rect,
      buffer: Buffer,
      state: TextAreaState,
      search: SearchState,
      matchStyle: Style = SearchHighlight.DefaultMatchStyle,
      currentMatchStyle: Style = SearchHighlight.DefaultCurrentStyle,
  ): Unit =
    if concealed then
      search.record(Vector.empty, 0)
      draw(area, buffer, state, None)
    else
      state.followQuery(if search.isActive then search.query else "")
      val found                               = state.matches
      val lines                               = state.clusterLines
      def column(position: TextPosition): Int = ClusterRow.visibleWidth(lines(position.line), 0, position.column)
      search.record(
        found.map(hit => SearchMatch(hit.start.line, column(hit.start), column(hit.end) - column(hit.start))),
        state.caret.line,
      )
      search.takeReveal().foreach(_ => search.current.flatMap(found.lift).foreach(hit => state.moveTo(hit.start)))
      val current                             = search.current.flatMap(found.lift)
      draw(area, buffer, state, Some(Highlighting(matchStyle, currentMatchStyle, current)))

  /** The matches on lines `firstLine` to `lastLine`, grouped by line. `matches` is in document order, so the first one
    * is found by binary search and the walk stops past `lastLine`: a frame costs the visible matches, not every match
    * in the document.
    */
  private def matchesByLine(
      matches: Vector[TextAreaState.Match],
      firstLine: Int,
      lastLine: Int,
  ): Map[Int, Vector[TextAreaState.Match]] =
    var low  = 0
    var high = matches.size
    while low < high do
      val middle = (low + high) >>> 1
      if matches(middle).start.line < firstLine then low = middle + 1 else high = middle
    matches.iterator.drop(low).takeWhile(_.start.line <= lastLine).toVector.groupBy(_.start.line)

  /** How a searched render paints its matches: the match styles and which match is current. */
  private final case class Highlighting(matchStyle: Style, currentStyle: Style, current: Option[TextAreaState.Match])

  private def concealed: Boolean = style.modifiers.hasAny(io.worxbend.tui.core.Modifiers.Hidden)

  private def draw(area: Rect, buffer: Buffer, state: TextAreaState, searched: Option[Highlighting]): Unit =
    if !area.isEmpty && concealed then
      var row = area.y
      while row < area.bottom do
        buffer.setString(area.x, row, " " * area.width, style)
        row += 1
    else if !area.isEmpty then
      val layout   = layoutFor(area, state)
      state.wrapWidth = Option.when(options.wrap)(layout.text.width)
      state.scrollRow = layout.scrollRow
      state.scrollColumn = layout.scrollColumn
      val visible  = layout.scrollRow until math.min(layout.rowCount, layout.scrollRow + layout.text.height)
      val found    =
        if visible.isEmpty then Map.empty
        else matchesByLine(state.matches, layout.row(visible.head).line, layout.row(visible.last).line)
      val brackets =
        if options.highlightMatchingBrackets then state.matchingBrackets(TextArea.MaxBracketScan) else None
      visible.foreach { index =>
        val row = layout.row(index)
        renderRow(buffer, layout, row, layout.text.y + index - layout.scrollRow, state, searched, found, brackets)
      }
      for prompt <- layout.prompt; query <- state.search do
        buffer.setString(prompt.x, prompt.y, CharWidth.substringByWidth("/" + query, prompt.width), style)

  /** The rows this editor's text takes at `width` columns, gutter included: one per line without wrap, one per wrapped
    * row with it — counting the extra row the caret claims when it sits past the end of a full row, so a host that
    * sizes the editor by this never hides the caret. The prompt row of an open search is not counted. What a host
    * growing an editor with its content (a chat composer) measures; the wrap spans come from the state's cache.
    */
  def heightAt(width: Int, state: TextAreaState): Int =
    if concealed then 1
    else
      val lines = state.clusterLines
      if !options.wrap then lines.size
      else
        val textWidth = math.max(1, width - gutterWidth(lines.size, width))
        state.rowsAt(textWidth).total + (if state.phantomRow(textWidth) then 1 else 0)

  /** The buffer cell the caret occupies when this editor is drawn into `area` for `state` — the counterpart of
    * `TextInput.caretAt`, for a host that parks the terminal's own cursor on the insertion point. While a search is
    * open, that is the end of the prompt's query.
    *
    * Both scroll offsets are re-solved from the state's current ones with the same rules [[render]] applies, so the
    * answer is the painted cursor's cell whether this is asked before or after the frame was drawn; the state is not
    * written. `None` when `area` is empty or the cell would fall outside it, which is when the painter draws no cursor
    * either. Independent of `showCursor`, for the reason given on `TextInput.caretAt`.
    */
  def caretAt(area: Rect, state: TextAreaState): Option[Position] =
    if area.isEmpty || concealed then None
    else
      val layout = layoutFor(area, state)
      (layout.prompt, state.search) match
        case (Some(prompt), Some(query)) =>
          val x = prompt.x + 1 + ClusterRow.visibleWidth(GraphemeEdit.clustersOf(query), 0, Int.MaxValue)
          Option.when(x < prompt.right)(Position(x, prompt.y))
        case _                           =>
          val text                       = layout.text
          val (cursorLine, cursorColumn) = state.cursor
          val clusters                   = state.clusterLines(cursorLine)
          val (firstCluster, x0)         = rowStart(clusters, layout.row(layout.cursorRow), layout)
          val x                          = x0 + ClusterRow.visibleWidth(clusters, firstCluster, cursorColumn)
          val y                          = text.y + layout.cursorRow - layout.scrollRow
          Option.when(x >= text.x && x < text.right && y >= text.y && y < text.bottom)(Position(x, y))

  /** One screen row of text: clusters `[start, end)` of logical line `line`; `last` marks the line's final row, the one
    * that may show the caret past the end.
    */
  private final case class VisualRow(line: Int, start: Int, end: Int, last: Boolean)

  /** Where everything goes this frame: the text rectangle right of the gutter, the prompt row, the rows and scroll. */
  private final case class Layout(
      text: Rect,
      gutterWidth: Int,
      prompt: Option[Rect],
      rowCount: Int,
      row: Int => VisualRow,
      cursorRow: Int,
      scrollRow: Int,
      scrollColumn: Int,
  )

  private def layoutFor(area: Rect, state: TextAreaState): Layout =
    val lines                      = state.clusterLines
    val (cursorLine, cursorColumn) = state.cursor
    val prompt                     = Option.when(state.search.isDefined)(Rect(area.x, area.bottom - 1, area.width, 1))
    val gutter                     = gutterWidth(lines.size, area.width)
    val text                       =
      Rect(area.x + gutter, area.y, area.width - gutter, math.max(0, area.height - prompt.size))
    if options.wrap then
      val width     = math.max(1, text.width)
      val index     = state.rowsAt(width)
      val extra     = state.phantomRowIndex(width)
      val count     = index.total + extra.size
      val local     = state.caretSpanIndex(width)
      val cursorRow = extra.getOrElse(index.before(cursorLine) + local)
      val row       = (position: Int) =>
        if extra.contains(position) then VisualRow(cursorLine, cursorColumn, cursorColumn, last = true)
        else
          val base         = position - (if extra.exists(_ < position) then 1 else 0)
          val line         = index.lineAt(base)
          val rows         = state.spansOf(line, width)
          val offset       = base - index.before(line)
          val (start, end) = rows(offset)
          VisualRow(line, start, end, offset == rows.size - 1 && !(line == cursorLine && extra.isDefined))
      val scrollRow = ScrollWindow.offsetFor(state.scrollRow, Some(cursorRow), count, text.height)
      Layout(text, gutter, prompt, count, row, cursorRow, scrollRow, 0)
    else
      val scrollRow = ScrollWindow.offsetFor(state.scrollRow, Some(cursorLine), lines.size, text.height)
      val row       = (index: Int) => VisualRow(index, 0, lines(index).size, last = true)
      Layout(text, gutter, prompt, lines.size, row, cursorLine, scrollRow, scrolledHorizontally(state, text.width))

  /** Columns the line-number gutter takes at `width`: the digits of `lineCount` plus a space, or none when line numbers
    * are off or the gutter would leave no room for text.
    */
  private def gutterWidth(lineCount: Int, width: Int): Int =
    val digits = lineCount.toString.length
    if options.lineNumbers && digits + 1 < width then digits + 1 else 0

  private def covers(row: VisualRow, column: Int): Boolean =
    (column >= row.start && column < row.end) || (row.last && column == row.end)

  // Without wrap the offset is a column count shared by every line, and this line's clusters may not have a boundary
  // there: a cluster straddling the offset is skipped and the row starts that much further right, so the columns of
  // all the lines still line up. Counting the offset in clusters instead scrolled a line of wide characters roughly
  // twice as far as the ASCII lines around it, and often clean off the screen.
  private def rowStart(clusters: Vector[String], row: VisualRow, layout: Layout): (Int, Int) =
    if options.wrap then (row.start, layout.text.x)
    else
      val (first, from) = ClusterRow.clusterAtColumn(clusters, layout.scrollColumn)
      (first, layout.text.x + (from - layout.scrollColumn))

  /** Paints one row and its gutter cell. The blank one past the last cluster is left untouched unless the cursor sits
    * on it, so an editor does not paint its own background over whatever is behind the end of a short line — see
    * [[ClusterRow.draw]] for the wide-glyph and cursor rules.
    */
  private def renderRow(
      buffer: Buffer,
      layout: Layout,
      row: VisualRow,
      y: Int,
      state: TextAreaState,
      searched: Option[Highlighting],
      found: Map[Int, Vector[TextAreaState.Match]],
      brackets: Option[(TextPosition, TextPosition)],
  ): Unit =
    val (cursorLine, cursorColumn) = state.cursor
    val clusters                   = state.clusterLines(row.line)
    if layout.gutterWidth > 0 then
      val number = if row.start == 0 then (row.line + 1).toString else ""
      buffer.setString(
        layout.text.x - layout.gutterWidth,
        y,
        " " * (layout.gutterWidth - 1 - number.length) + number,
        options.gutterStyle,
      )
    val (firstCluster, x0)         = rowStart(clusters, row, layout)
    ClusterRow.draw(
      buffer,
      x0 = x0,
      y = y,
      right = layout.text.right,
      clusters = clusters,
      scroll = firstCluster,
      cursorAt = cursorColumn,
      showCursor = showCursor && row.line == cursorLine && covers(row, cursorColumn),
      style = style,
      cursorStyle = cursorStyle,
      paintEndCell = false,
      tokenStyles = options.lexer.fold(IndexedSeq.empty)(lexer =>
        state.tokenStylesOf(row.line, lexer, options.syntax)(start => tokenStyles(clusters, lexer, start))
      ),
      highlights =
        highlightsOn(row.line, clusters.size, state, searched, found.getOrElse(row.line, Vector.empty), brackets),
      until = if row.last then clusters.size + 1 else row.end,
    )

  /** Search matches `onLine` (those of `line`), matching brackets, then the selection over them, as cluster ranges of
    * `line`.
    */
  private def highlightsOn(
      line: Int,
      size: Int,
      state: TextAreaState,
      searched: Option[Highlighting],
      onLine: Vector[TextAreaState.Match],
      brackets: Option[(TextPosition, TextPosition)],
  ): Seq[ClusterRow.Highlight] =
    def styleOf(hit: TextAreaState.Match): Style = searched match
      case Some(painting) => if painting.current.contains(hit) then painting.currentStyle else painting.matchStyle
      case None           => options.matchStyle
    val found                                    =
      onLine.map(hit => ClusterRow.Highlight(hit.start.column, hit.end.column, styleOf(hit))).toList
    val bracketHighlights                        = brackets.toList.flatMap { (first, second) =>
      val onFirst  =
        Option.when(first.line == line)(ClusterRow.Highlight(first.column, first.column + 1, options.matchStyle))
      val onSecond =
        Option.when(second.line == line)(ClusterRow.Highlight(second.column, second.column + 1, options.matchStyle))
      onFirst.toList ++ onSecond.toList
    }
    val selection                                = state.selection.toList.collect {
      case TextRange(from, to) if from.line <= line && to.line >= line =>
        val start = if from.line == line then from.column else 0
        val end   = if to.line == line then to.column else size
        ClusterRow.Highlight(start, end, options.selectionStyle)
    }
    found ++ bracketHighlights ++ selection

  /** One style per cluster from `lexer`, or none when its spans do not segment back into the same clusters — a lexer
    * that rewrote the text has its styling ignored rather than painted onto the wrong cells.
    */
  private def tokenStyles(clusters: Vector[String], lexer: Lexer, start: LexState): IndexedSeq[Style] =
    val graphemes =
      lexer.highlightLine(clusters.mkString, options.syntax, start).line.styledGraphemes(Style.Default).toVector
    if graphemes.map(_.cluster) == clusters then graphemes.map(_.style) else IndexedSeq.empty

  /** Scrolls all lines left just enough that the cursor's column, measured on the cursor's own line, stays visible. The
    * rule and the reason it reserves the cursor cluster's display width rather than a flat column both live in
    * [[ClusterRow.scrolledTo]]; every line is drawn at this one offset, so the cursor's line is the one that decides
    * it.
    *
    * The offset is carried between frames as a number of *columns*, because that is the only unit the lines have in
    * common: a cluster index means a different distance on a line of wide characters than on a line of ASCII. The
    * solver works in cluster indices on the cursor's own line, so the offset is converted into that line's clusters on
    * the way in and back into columns on the way out.
    */
  private def scrolledHorizontally(state: TextAreaState, width: Int): Int =
    val (cursorLine, cursorColumn) = state.cursor
    val clusters                   = state.clusterLines(cursorLine)
    val (scrollFrom, _)            = ClusterRow.clusterAtColumn(clusters, state.scrollColumn)
    val scrolledTo                 = ClusterRow.scrolledTo(clusters, scrollFrom, cursorColumn, width)
    ClusterRow.columnOfCluster(clusters, scrolledTo)

object TextArea:

  /** Maximum number of characters scanned from the caret when matching `()`, `[]`, or `{}`. */
  val MaxBracketScan: Int = 16_384

  /** Finds the matching `()`, `[]`, or `{}` pair adjacent to `caret` (preferring the cluster under the caret, then the
    * one immediately before it), scanning at most `maxScan` characters. Returns the pair in document order, or `None`
    * when unmatched or beyond `maxScan`.
    */
  def findMatchingBracket(
      lines: Vector[Vector[String]],
      caret: TextPosition,
      maxScan: Int = MaxBracketScan,
  ): Option[(TextPosition, TextPosition)] =
    if lines.isEmpty || maxScan <= 0 || caret.line < 0 || caret.line >= lines.size then None
    else
      val line      = lines(caret.line)
      val candidate =
        if caret.column >= 0 && caret.column < line.size && isBracket(line(caret.column)) then
          Some((TextPosition(caret.line, caret.column), line(caret.column).charAt(0)))
        else if caret.column > 0 && caret.column - 1 < line.size && isBracket(line(caret.column - 1)) then
          Some((TextPosition(caret.line, caret.column - 1), line(caret.column - 1).charAt(0)))
        else None
      candidate.flatMap { (origin, ch) =>
        ch match
          case '(' => scanForward(lines, origin, '(', ')', maxScan).map(other => (origin, other))
          case '[' => scanForward(lines, origin, '[', ']', maxScan).map(other => (origin, other))
          case '{' => scanForward(lines, origin, '{', '}', maxScan).map(other => (origin, other))
          case ')' => scanBackward(lines, origin, ')', '(', maxScan).map(other => (other, origin))
          case ']' => scanBackward(lines, origin, ']', '[', maxScan).map(other => (other, origin))
          case '}' => scanBackward(lines, origin, '}', '{', maxScan).map(other => (other, origin))
          case _   => None
      }

  private def isBracket(cluster: String): Boolean =
    if cluster.length != 1 then false
    else
      cluster.charAt(0) match
        case '(' | ')' | '[' | ']' | '{' | '}' => true
        case _                                 => false

  private def scanForward(
      lines: Vector[Vector[String]],
      origin: TextPosition,
      open: Char,
      close: Char,
      maxScan: Int,
  ): Option[TextPosition] =
    var line    = origin.line
    var col     = origin.column + 1
    var depth   = 1
    var scanned = 0
    var found   = Option.empty[TextPosition]
    while found.isEmpty && line < lines.size && scanned <= maxScan do
      val row = lines(line)
      while found.isEmpty && col < row.size && scanned <= maxScan do
        val cluster = row(col)
        scanned += cluster.length
        if scanned <= maxScan then
          if cluster.length == 1 then
            val c = cluster.charAt(0)
            if c == open then depth += 1
            else if c == close then
              depth -= 1
              if depth == 0 then found = Some(TextPosition(line, col))
          col += 1
      if found.isEmpty then
        line += 1
        col = 0
        scanned += 1 // line break
    found

  private def scanBackward(
      lines: Vector[Vector[String]],
      origin: TextPosition,
      close: Char,
      open: Char,
      maxScan: Int,
  ): Option[TextPosition] =
    var line    = origin.line
    var col     = origin.column - 1
    var depth   = 1
    var scanned = 0
    var found   = Option.empty[TextPosition]
    while found.isEmpty && line >= 0 && scanned <= maxScan do
      val row = lines(line)
      while found.isEmpty && col >= 0 && scanned <= maxScan do
        val cluster = row(col)
        scanned += cluster.length
        if scanned <= maxScan then
          if cluster.length == 1 then
            val c = cluster.charAt(0)
            if c == close then depth += 1
            else if c == open then
              depth -= 1
              if depth == 0 then found = Some(TextPosition(line, col))
          col -= 1
      if found.isEmpty then
        line -= 1
        if line >= 0 then col = lines(line).size - 1
        scanned += 1 // line break
    found

  /** Greedy soft wrap of one line into `[start, end)` cluster spans of at most `width` columns: a span that would
    * overflow ends after its last whitespace cluster when it has one, otherwise between graphemes. A cluster wider than
    * `width` gets a span of its own (which the painter then refuses). An empty line is one empty span.
    */
  private[widgets] def wrapSpans(clusters: Vector[String], width: Int): Vector[(Int, Int)] =
    if clusters.isEmpty || width <= 0 then Vector((0, clusters.size))
    else
      val spans = Vector.newBuilder[(Int, Int)]
      var start = 0
      while start < clusters.size do
        var end  = start
        var used = 0
        while end < clusters.size && used + ClusterRow.renderedWidth(clusters(end)) <= width do
          used += ClusterRow.renderedWidth(clusters(end))
          end += 1
        if end < clusters.size then
          val space = (end until start by -1).find(k => clusters(k - 1).codePoints().allMatch(Character.isWhitespace))
          end = space.getOrElse(end)
        if end == start then end = start + 1
        spans += ((start, end))
        start = end
      spans.result()
