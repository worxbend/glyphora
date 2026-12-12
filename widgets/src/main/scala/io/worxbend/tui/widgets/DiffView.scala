package io.worxbend.tui.widgets

import io.worxbend.tui.core.{
  Alignment,
  Buffer,
  CharWidth,
  Color,
  Line,
  Measured,
  Rect,
  Span,
  StatefulWidget,
  Style,
  Versioned,
}

/** How a [[DiffView]] lays a hunk out: one column with `-` lines above their `+` replacements (`Unified`, what `git
  * diff` prints), or the old file on the left and the new one on the right with a replaced line beside its replacement
  * (`Split`).
  */
enum DiffLayout:
  case Unified, Split

/** Everything about a [[DiffView]] past the patch it draws; `DiffViewOptions()` is the plain unified view.
  *
  * `contextLines = Some(n)` keeps `n` unchanged lines next to each change and folds every longer run of context into a
  * single `… 12 unchanged lines` row — the way to show a [[Patch.of]] computed with a large context without the reader
  * scrolling past the whole file; `None` shows every context line the patch holds. `wordHighlight` marks, on a removed
  * line and the added line that replaced it, the words that actually changed, in the `*Emphasis` styles. This optional
  * emphasis is skipped above 16384 UTF-16 units per line, 2048 tokens per line or 256 word edits; the ordinary line
  * tint remains, and a generated one-line replacement cannot exhaust the render thread's word-diff budget. `lexer`
  * highlights the text of every line through a [[Lexer]] in `syntaxTheme`, with the line's inserted or deleted style
  * underneath, so a theme whose `insertedStyle` is a background keeps the syntax colours on top of it. With no `lexer`,
  * `lexerFromPath` picks one per file from the extension of the path in its header (`.scala`, `.ts`, `.py`, `.yaml`, …,
  * through [[Lexer.forName]]); a file with no path or an extension no built-in lexer claims is drawn unhighlighted.
  * Each line is lexed on its own — a block comment spanning lines is not followed across them.
  *
  * Styles: `style` is the base of the whole view; `insertedStyle`/`deletedStyle` colour added and removed lines, marker
  * included; the emphasis styles are laid over those for changed words; the rest colour the file and hunk headers, the
  * line-number gutter (and the split view's divider) and the folded-context rows. `separator` is the split view's
  * divider and `collapsedGlyph` leads a folded-context row; `approximateNotice` is the first row of a patch marked
  * [[Patch.approximate]].
  */
final case class DiffViewOptions(
    layout: DiffLayout = DiffLayout.Unified,
    lineNumbers: Boolean = true,
    contextLines: Option[Int] = None,
    wordHighlight: Boolean = true,
    lexer: Option[Lexer] = None,
    lexerFromPath: Boolean = true,
    style: Style = Style.Default,
    insertedStyle: Style = Style.Default.withFg(Color.Green),
    deletedStyle: Style = Style.Default.withFg(Color.Red),
    insertedEmphasis: Style = Style.Default.bold.reverse,
    deletedEmphasis: Style = Style.Default.bold.reverse,
    fileHeaderStyle: Style = Style.Default.bold,
    hunkHeaderStyle: Style = Style.Default.withFg(Color.Cyan),
    lineNumberStyle: Style = Style.Default.dim,
    collapsedStyle: Style = Style.Default.dim.italic,
    syntaxTheme: SyntaxTheme = SyntaxTheme(),
    separator: String = "│",
    collapsedGlyph: String = "…",
    approximateNotice: String = "… too many changes to compare line by line",
):
  contextLines.foreach(n => require(n >= 0, s"contextLines must not be negative, was $n"))

/** Caller-owned [[DiffView]] state: the scroll offset (the first visible row), hunk navigation, which folded context
  * runs the reader expanded, and the horizontal scroll of the line text.
  *
  * [[nextHunk]] and [[previousHunk]] put a hunk's header on the top row, even when that leaves blank rows below the
  * last hunk — a reader stepping through hunks wants each one at the same place. [[expandAt]] opens the folded run on a
  * laid-out row (what a click on it does), [[expandFirstVisible]] the first one on screen (what Enter does), and
  * [[collapseAll]] folds them again. [[scrollRight]] and [[scrollLeft]] move every line's text sideways by columns —
  * the gutter, the markers and the headers stay put — up to the widest line. The rows of the hunks and the size of the
  * viewport are recorded by the most recent render, so every move is a no-op before the first frame. The state also
  * keeps the laid-out rows of the last patch it drew, so a view redrawn every frame does not diff its changed lines
  * again until the patch (by reference), the options or the expanded runs change.
  *
  * Render-thread-only. Every mutation raises `version` (see [[io.worxbend.tui.core.Versioned]]), so a DSL node that
  * paints this state notices a write made outside the event path and schedules the frame that shows it. The scrolling
  * itself — offset, clamp, page moves — is a [[ScrollViewState]] inside, so a diff and a scroll view page alike.
  */
final class DiffViewState extends Versioned:

  /** The scrolling half: the offset, the recorded viewport and content heights, and the clamped moves. */
  private val scroll: ScrollViewState = ScrollViewState()

  private var mutations: Long = 0L

  def version: Long = scroll.version + mutations

  def offset: Int = scroll.offset

  def offset_=(value: Int): Unit = scroll.offset = value

  private[widgets] var hunkRows: IndexedSeq[Int]      = IndexedSeq.empty
  private[widgets] var cache: Option[DiffLayoutCache] = None
  private[widgets] var expanded: Set[DiffFold]        = Set.empty
  private var columnValue: Int                        = 0

  /** How many columns every line's text is scrolled to the left. */
  def column: Int = columnValue

  /** Scrolls the line text `count` columns further right, stopping with the widest line's last column on screen. */
  def scrollRight(count: Int = 4): Unit = moveColumn(columnValue.toLong + math.max(0, count))

  /** Scrolls the line text `count` columns back towards its start. */
  def scrollLeft(count: Int = 4): Unit = moveColumn(columnValue.toLong - math.max(0, count))

  private[widgets] def clampColumn(): Unit = moveColumn(columnValue.toLong)

  private def moveColumn(target: Long): Unit =
    val widest  = cache.fold(0)(_.widestText)
    val clamped = math.max(0L, math.min(target, (widest - 1).toLong)).toInt
    if clamped != columnValue then
      columnValue = clamped
      mutations += 1

  /** Expands the folded context run on laid-out row `row` (the row index the view's `offset` counts in); answers
    * whether that row was a fold.
    */
  def expandAt(row: Int): Boolean =
    cache.flatMap(_.rows.lift(row)) match
      case Some(DiffRow.Collapsed(_, fold)) =>
        expanded += fold
        mutations += 1
        true
      case _                                => false

  /** Expands the first folded run on screen — on the rows the last frame showed; answers whether there was one. */
  def expandFirstVisible(): Boolean =
    val rows  = cache.fold(IndexedSeq.empty[DiffRow])(_.rows)
    val start = math.max(0, offset)
    val end   = math.min(rows.size.toLong, start.toLong + math.max(0, scroll.viewportRows)).toInt
    (start until end)
      .find { row =>
        rows(row) match
          case DiffRow.Collapsed(_, _) => true
          case _                       => false
      }
      .exists(expandAt)

  /** Folds every run the reader expanded back up. */
  def collapseAll(): Unit =
    if expanded.nonEmpty then
      expanded = Set.empty
      mutations += 1

  /** Records the size of the frame just drawn, which every clamped move is measured against. */
  private[widgets] def recordFrame(contentHeight: Int, viewportHeight: Int): Unit =
    scroll.lastContentHeight = contentHeight
    scroll.lastViewportHeight = viewportHeight

  /** The index of the hunk whose header is at or above the top row, or `None` above the first hunk. */
  def currentHunk: Option[Int] =
    val index = hunkRows.lastIndexWhere(_ <= offset)
    Option.when(index >= 0)(index)

  /** Scrolls the next hunk's header to the top row; past the last hunk, nothing moves. */
  def nextHunk(): Unit = hunkRows.find(_ > offset).foreach(row => offset = row)

  /** Scrolls the previous hunk's header — the one above the top row — to the top row. */
  def previousHunk(): Unit = hunkRows.findLast(_ < offset).foreach(row => offset = row)

  def scrollUp(count: Int = 1): Unit = scroll.scrollUp(count)

  /** Scrolls `count` rows towards the end, stopping once the last row is at the bottom of the viewport. An offset a
    * hunk jump left further down than that stays where it is.
    */
  def scrollDown(count: Int = 1): Unit = if offset < scroll.maxOffset then scroll.scrollDown(count)

  /** Scrolls up by one viewport — the PageUp move. */
  def pageUp(): Unit = scroll.pageUp()

  /** Scrolls down by one viewport — the PageDown move; like [[scrollDown]], it never pulls a hunk jump back up. */
  def pageDown(): Unit = if offset < scroll.maxOffset then scroll.pageDown()

  def first(): Unit = scroll.first()

  def last(): Unit = scroll.last()

  private[widgets] def layoutCacheFor(patch: Patch, options: DiffViewOptions): DiffLayoutCache =
    cache match
      case Some(laid) if (laid.patch eq patch) && laid.options == options && laid.expanded == expanded => laid
      case _                                                                                           =>
        val rows = DiffRow.layout(patch, options, expanded)
        val laid = DiffLayoutCache(
          patch,
          options,
          expanded,
          rows,
          DiffRow.widestText(rows),
          DiffRow.gutterWidth(patch),
        )
        cache = Some(laid)
        hunkRows = DiffRow.hunkRows(rows)
        laid

  private[widgets] def rowsFor(patch: Patch, options: DiffViewOptions): IndexedSeq[DiffRow] =
    layoutCacheFor(patch, options).rows

/** The rows a [[DiffViewState]] laid out last, with what they were laid out for and the widest line text among them. */
private[widgets] final case class DiffLayoutCache(
    patch: Patch,
    options: DiffViewOptions,
    expanded: Set[DiffFold],
    rows: IndexedSeq[DiffRow],
    widestText: Int,
    gutterWidth: Int,
)

/** A unified diff, drawn as `git diff` prints it or side by side — the review pane of a coding agent, a commit browser,
  * a "what changed" panel. `patch` comes from [[Patch.parse]] (git's own output) or [[Patch.of]] (two texts).
  *
  * Each file with a path is headed by it (`old → new` for a rename), each hunk by its `@@` line, and each line carries
  * its old and new line numbers. Unified mode lists a change's removed lines above its added ones; split mode puts the
  * old side left of the [[DiffViewOptions.separator]] and the new side right of it, a replaced line beside its
  * replacement and the longer side of an uneven change against blank rows. Columns are measured with
  * [[io.worxbend.tui.core.CharWidth]], so CJK and emoji keep both halves aligned; a line too long for its column is
  * clipped. See [[DiffViewOptions]] for folding context, word highlighting and syntax highlighting.
  *
  * Scrolling and hunk navigation live in the caller-owned [[DiffViewState]]; the widget value is immutable. It measures
  * its height — one row per header, line and folded run — through [[io.worxbend.tui.core.Measured Measured]].
  */
final case class DiffView(patch: Patch, options: DiffViewOptions = DiffViewOptions())
    extends StatefulWidget[DiffViewState]
    with Measured:

  private lazy val rows: IndexedSeq[DiffRow] = DiffRow.layout(patch, options, Set.empty)

  /** The rows with every context run folded as `options` folds it — see [[heightAt(width:Int,state*]] for the rows a
    * state with expanded runs draws.
    */
  override def heightAt(width: Int): Option[Int] = Some(rows.size)

  /** The rows this view draws for `state`, the runs its reader expanded included. */
  def heightAt(width: Int, state: DiffViewState): Int =
    val _ = width
    state.rowsFor(patch, options).size

  def render(area: Rect, buffer: Buffer, state: DiffViewState): Unit =
    val laid       = state.layoutCacheFor(patch, options)
    val laidOut    = laid.rows
    state.clampColumn()
    state.recordFrame(laidOut.size, math.max(1, area.height))
    val nextOffset = math.max(0, math.min(state.offset, laidOut.size - 1))
    if nextOffset != state.offset then state.offset = nextOffset
    if !area.isEmpty then
      buffer.setStyle(area, options.style)
      val gutter = laid.gutterWidth
      val limit  = math.min(area.height, laidOut.size - state.offset)
      var row    = 0
      while row < limit do
        drawRow(buffer, area, area.y + row, laidOut(state.offset + row), gutter, state.column)
        row += 1

  private def drawRow(buffer: Buffer, area: Rect, y: Int, row: DiffRow, gutter: Int, column: Int): Unit =
    def full(line: Line): Unit =
      val _ = LineRenderer.render(buffer, area.x, y, line, area.width, options.style)
    row match
      case DiffRow.Notice(text)        => full(Line.styled(text, options.collapsedStyle))
      case DiffRow.FileHeader(title)   => full(Line.styled(title, options.fileHeaderStyle))
      case DiffRow.HunkHeader(text)    => full(Line.styled(text, options.hunkHeaderStyle))
      case DiffRow.Collapsed(count, _) =>
        val noun = if count == 1 then "line" else "lines"
        full(Line.styled(s"${options.collapsedGlyph} $count unchanged $noun", options.collapsedStyle))
      case DiffRow.Body(side, numbers) =>
        val textAt = drawGutter(buffer, area.x, y, area.width, numbers, gutter)
        drawSide(buffer, textAt, y, area.x + area.width - textAt, side, column)
      case DiffRow.Pair(left, right)   =>
        val separatorWidth = CharWidth.of(options.separator)
        val leftWidth      = math.max(0, area.width - separatorWidth) / 2
        val rightX         = area.x + leftWidth + separatorWidth
        val rightWidth     = math.max(0, area.x + area.width - rightX)
        left.foreach(side => drawNumbered(buffer, area.x, y, leftWidth, side, gutter, column))
        val _              = LineRenderer.render(
          buffer,
          area.x + leftWidth,
          y,
          Line.styled(options.separator, options.lineNumberStyle),
          math.min(separatorWidth, area.width - leftWidth),
          options.style,
        )
        right.foreach(side => drawNumbered(buffer, rightX, y, rightWidth, side, gutter, column))

  private def drawNumbered(buffer: Buffer, x: Int, y: Int, width: Int, side: DiffSide, gutter: Int, column: Int): Unit =
    val textAt = drawGutterOne(buffer, x, y, width, side.number, gutter)
    drawSide(buffer, textAt, y, x + width - textAt, side, column)

  private def drawGutterOne(buffer: Buffer, x: Int, y: Int, width: Int, number: Option[Int], gutter: Int): Int =
    if !options.lineNumbers || width <= 0 then x
    else
      val sb = StringBuilder(gutter + 1)
      appendPaddedNumber(sb, number, gutter)
      sb.append(' ')
      renderGutterText(buffer, x, y, width, sb.result())

  /** Writes the right-aligned line numbers (`None` is a blank column) and returns the column the marker starts at. */
  private def drawGutter(buffer: Buffer, x: Int, y: Int, width: Int, numbers: Seq[Option[Int]], gutter: Int): Int =
    if !options.lineNumbers || width <= 0 then x
    else
      val sb = StringBuilder(math.max(1, numbers.size * (gutter + 1)))
      if numbers.isEmpty then sb.append(' ')
      else
        val it = numbers.iterator
        while it.hasNext do
          appendPaddedNumber(sb, it.next(), gutter)
          sb.append(' ')
      renderGutterText(buffer, x, y, width, sb.result())

  private def appendPaddedNumber(sb: StringBuilder, number: Option[Int], gutter: Int): Unit =
    number match
      case Some(n) =>
        val digits = n.toString
        var pad    = math.max(0, gutter - digits.length)
        while pad > 0 do
          sb.append(' ')
          pad -= 1
        sb.append(digits)
      case None    =>
        var pad = gutter
        while pad > 0 do
          sb.append(' ')
          pad -= 1

  private def renderGutterText(buffer: Buffer, x: Int, y: Int, width: Int, text: String): Int =
    val written = LineRenderer.render(buffer, x, y, Line.styled(text, options.lineNumberStyle), width, options.style)
    x + written

  /** The marker, then the text scrolled `column` columns to the left; the marker never scrolls. */
  private def drawSide(buffer: Buffer, x: Int, y: Int, width: Int, side: DiffSide, column: Int): Unit =
    if width > 0 then
      val (marker, tint) = side.kind match
        case DiffKind.Context => (" ", Style.Default)
        case DiffKind.Added   => ("+", options.insertedStyle)
        case DiffKind.Removed => ("-", options.deletedStyle)
      if side.kind != DiffKind.Context then buffer.setStyle(Rect(x, y, width, 1), options.style.patch(tint))
      val markerWidth    = LineRenderer.render(buffer, x, y, Line(Seq(Span(marker, tint))), width, options.style)
      if width > markerWidth then
        val _ = LineRenderer.render(
          buffer,
          x + markerWidth,
          y,
          side.text,
          width - markerWidth,
          options.style,
          Alignment.Left,
          column,
        )
