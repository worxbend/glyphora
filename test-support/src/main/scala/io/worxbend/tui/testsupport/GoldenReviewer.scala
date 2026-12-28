package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{Buffer, Cell, Color, Event, KeyCode, KeyEvent, KeyModifiers, Rect, Style, Widget}
import io.worxbend.tui.runtime.{EventOutcome, RunnerError, TerminalRunner}
import io.worxbend.tui.terminal.Backend

import java.io.IOException
import java.nio.file.{Files, LinkOption, Path}

/** A single golden-frame mismatch queued for interactive review. */
final case class GoldenDiff(name: String, fixturePath: Path, expected: String, actual: String)

/** The reviewer's verdict for one [[GoldenDiff]]. */
enum ReviewDecision:
  case Pending, Accepted, Rejected

/** How expected and actual lines are laid out inside the reviewer viewport. */
enum DiffViewMode:
  case SideBySide, Unified

/** Aggregate counts of decisions in a [[GoldenReviewSession]]. */
final case class ReviewSummary(accepted: Int, rejected: Int, pending: Int):
  /** Total number of diffs covered by this summary. */
  def total: Int = accepted + rejected + pending

/** Stateful, pure-buffer interactive reviewer for [[GoldenDiff]] entries.
  *
  * Depends only on `tui-core`, `tui-terminal`, and `tui-runtime` so `tui-test` stays free of `tui-dsl` and
  * `tui-widgets`.
  *
  * Accepting a diff writes [[GoldenDiff.actual]] verbatim through [[SafeFixtureName.writeUtf8ContainedNoFollow]] using
  * a temporary file and atomic rename after checking for parent traversal (`..`), symbolic links along every segment
  * below the trusted root (`baseDirectory` when provided; otherwise `cwd` for relative paths, the system temporary
  * directory when inside it, or the filesystem root), and canonical containment. Passing `baseDirectory` is strongly
  * recommended.
  *
  * Ownership and threading: mutable session state is confined to the caller's thread (or the runner's render thread
  * during [[run]]). Not thread-safe.
  */
final class GoldenReviewSession(
    val diffs: IndexedSeq[GoldenDiff],
    baseDirectory: Option[Path] = None,
):

  private val decisionsBuffer: Array[ReviewDecision] = Array.fill(diffs.size)(ReviewDecision.Pending)
  private var activeIndex: Int                       = 0
  private var mode: DiffViewMode                     = DiffViewMode.SideBySide
  private var scroll: Int                            = 0
  private var errorMessage: Option[String]           = None

  /** Index of the currently selected diff, or `0` when [[diffs]] is empty. */
  def currentIndex: Int = activeIndex

  /** The currently selected diff, or `None` when [[diffs]] is empty. */
  def current: Option[GoldenDiff] =
    if diffs.isEmpty then None else Some(diffs(activeIndex))

  /** Decision recorded for the diff at `index`, or `None` if `index` is out of range. */
  def decisionAt(index: Int): Option[ReviewDecision] =
    if index >= 0 && index < decisionsBuffer.length then Some(decisionsBuffer(index)) else None

  /** Decision recorded for the currently selected diff, or `None` when [[diffs]] is empty. */
  def currentDecision: Option[ReviewDecision] = decisionAt(activeIndex)

  /** Immutable snapshot of every diff's decision in order. */
  def decisions: IndexedSeq[ReviewDecision] = decisionsBuffer.toIndexedSeq

  /** Current diff layout mode (`SideBySide` or `Unified`). */
  def viewMode: DiffViewMode = mode

  /** Current vertical line scroll offset within the active diff. */
  def scrollOffset: Int = scroll

  /** Most recent write/validation failure, cleared by the next navigation or successful action. */
  def lastError: Option[String] = errorMessage

  /** Moves selection to the next diff (clamped to the last entry). */
  def next(): Unit =
    if activeIndex + 1 < diffs.size then
      activeIndex += 1
      scroll = 0
      errorMessage = None

  /** Moves selection to the previous diff (clamped to the first entry). */
  def previous(): Unit =
    if activeIndex > 0 then
      activeIndex -= 1
      scroll = 0
      errorMessage = None

  /** Moves selection to `index`, clamped to `[0, diffs.size - 1]` when non-empty. */
  def select(index: Int): Unit =
    if diffs.nonEmpty then
      activeIndex = math.max(0, math.min(diffs.size - 1, index))
      scroll = 0
      errorMessage = None

  /** Toggles between [[DiffViewMode.SideBySide]] and [[DiffViewMode.Unified]]. */
  def toggleMode(): Unit =
    mode = mode match
      case DiffViewMode.SideBySide => DiffViewMode.Unified
      case DiffViewMode.Unified    => DiffViewMode.SideBySide
    scroll = 0

  /** Scrolls the diff viewport down by `lines` rows. */
  def scrollDown(lines: Int = 1): Unit =
    if lines > 0 then scroll = math.min(Int.MaxValue - lines, scroll) + lines

  /** Scrolls the diff viewport up by `lines` rows, clamped to `0`. */
  def scrollUp(lines: Int = 1): Unit =
    if lines > 0 then scroll = math.max(0, scroll - lines)

  /** Writes the current diff's `actual` text to `fixturePath` and marks it [[ReviewDecision.Accepted]].
    *
    * Refuses paths containing `..`, invalid single-segment filenames, symbolic links, directories, or destinations
    * escaping `baseDirectory` (CWE-22 / CWE-59). On refusal the file and decision remain unchanged and [[lastError]]
    * records the reason.
    */
  def acceptCurrent(): Either[String, Unit] =
    current match
      case None       =>
        val message = "no diff selected"
        errorMessage = Some(message)
        Left(message)
      case Some(diff) =>
        GoldenReviewSession.writeFixtureSafely(diff.fixturePath, baseDirectory, diff.actual) match
          case Right(())     =>
            decisionsBuffer(activeIndex) = ReviewDecision.Accepted
            errorMessage = None
            Right(())
          case Left(message) =>
            errorMessage = Some(message)
            Left(message)

  /** Marks the current diff as [[ReviewDecision.Rejected]] without touching the fixture file. */
  def rejectCurrent(): Unit =
    if diffs.nonEmpty then
      decisionsBuffer(activeIndex) = ReviewDecision.Rejected
      errorMessage = None

  /** Advances to the next diff without changing the current diff's decision. */
  def skipCurrent(): Unit = next()

  /** Counts of accepted, rejected, and pending diffs across the session. */
  def summary: ReviewSummary =
    var accepted = 0
    var rejected = 0
    var pending  = 0
    var i        = 0
    while i < decisionsBuffer.length do
      decisionsBuffer(i) match
        case ReviewDecision.Accepted => accepted += 1
        case ReviewDecision.Rejected => rejected += 1
        case ReviewDecision.Pending  => pending += 1
      i += 1
    ReviewSummary(accepted = accepted, rejected = rejected, pending = pending)

  /** Handles one input event; returns `false` when the user requested quit (`q`, `Esc`, `Ctrl+C`, interrupt, or EOF).
    */
  def handleEvent(event: Event): Boolean =
    event match
      case Event.Interrupt | Event.EndOfInput                                             => false
      case Event.Key(KeyEvent(KeyCode.Escape, _))                                         => false
      case Event.Key(KeyEvent(KeyCode.Char('q'), mods)) if mods == KeyModifiers.None      => false
      case Event.Key(KeyEvent(KeyCode.Char('c'), mods)) if mods.hasAny(KeyModifiers.Ctrl) => false
      case Event.Key(KeyEvent(KeyCode.Char('j'), mods)) if mods == KeyModifiers.None      =>
        next()
        true
      case Event.Key(KeyEvent(KeyCode.Down, _))                                           =>
        next()
        true
      case Event.Key(KeyEvent(KeyCode.Char('k'), mods)) if mods == KeyModifiers.None      =>
        previous()
        true
      case Event.Key(KeyEvent(KeyCode.Up, _))                                             =>
        previous()
        true
      case Event.Key(KeyEvent(KeyCode.Char('a'), mods)) if mods == KeyModifiers.None      =>
        val _ = acceptCurrent()
        true
      case Event.Key(KeyEvent(KeyCode.Char('r'), mods)) if mods == KeyModifiers.None      =>
        rejectCurrent()
        true
      case Event.Key(KeyEvent(KeyCode.Char('s'), mods)) if mods == KeyModifiers.None      =>
        skipCurrent()
        true
      case Event.Key(KeyEvent(KeyCode.Char('m'), mods)) if mods == KeyModifiers.None      =>
        toggleMode()
        true
      case Event.Key(KeyEvent(KeyCode.PageDown, _))                                       =>
        scrollDown(5)
        true
      case Event.Key(KeyEvent(KeyCode.Char('d'), mods)) if mods.hasAny(KeyModifiers.Ctrl) =>
        scrollDown(5)
        true
      case Event.Key(KeyEvent(KeyCode.PageUp, _))                                         =>
        scrollUp(5)
        true
      case Event.Key(KeyEvent(KeyCode.Char('u'), mods)) if mods.hasAny(KeyModifiers.Ctrl) =>
        scrollUp(5)
        true
      case _                                                                              => true

  /** Renders header, diff viewport (side-by-side or unified), optional error line, and key-hint footer inside `area`.
    * Safe for empty or tiny rectangles.
    */
  def render(area: Rect, buffer: Buffer): Unit =
    if area.isEmpty then ()
    else
      renderHeader(area, buffer)
      if area.height >= 2 then renderFooter(area, buffer)
      if area.height >= 3 then
        val bodyTop    = area.y + 1
        val bodyHeight = area.height - 2
        val bodyRect   = Rect(area.x, bodyTop, area.width, bodyHeight)
        renderBody(bodyRect, buffer)

  /** Runs this review session interactively against `backend` using [[TerminalRunner]]. */
  def run(backend: Backend): Either[RunnerError, ReviewSummary] =
    val runner = TerminalRunner(backend)
    runner
      .run(
        onStart = _ => (),
        handleEvent = (event, handle) =>
          if !handleEvent(event) then
            handle.quit()
            EventOutcome.Ignored
          else EventOutcome.Redraw,
        render = frame =>
          val view: Widget = (area, buffer) => render(area, buffer)
          frame.renderWidget(view, frame.area),
      )
      .map(_ => summary)

  private def renderHeader(area: Rect, buffer: Buffer): Unit =
    val headerStyle = Style.of(Color.White, Color.Blue).bold
    buffer.fill(Rect(area.x, area.y, area.width, 1), Cell(" ", headerStyle))
    val counter     = if diffs.isEmpty then "0/0" else s"${activeIndex + 1}/${diffs.size}"
    val label       = current match
      case None       => s"Golden Review [$counter] (empty)"
      case Some(diff) =>
        val decision = decisionsBuffer(activeIndex) match
          case ReviewDecision.Pending  => "PENDING"
          case ReviewDecision.Accepted => "ACCEPTED"
          case ReviewDecision.Rejected => "REJECTED"
        val modeName = mode match
          case DiffViewMode.SideBySide => "SideBySide"
          case DiffViewMode.Unified    => "Unified"
        s"Golden Review [$counter] ${diff.name} [$decision] ($modeName)"
    val _           = buffer.setString(area.x, area.y, label, headerStyle, area.width)

  private def renderFooter(area: Rect, buffer: Buffer): Unit =
    val footerY     = area.bottom - 1
    val footerStyle = Style.of(Color.White, Color.BrightBlack)
    buffer.fill(Rect(area.x, footerY, area.width, 1), Cell(" ", footerStyle))
    val counts      = summary
    val hints       =
      s"j/k ↑/↓: nav  a: accept  r: reject  s: skip  m: mode  q: quit  |  +${counts.accepted} -${counts.rejected} ?${counts.pending}"
    val _           = buffer.setString(area.x, footerY, hints, footerStyle, area.width)

  private def renderBody(area: Rect, buffer: Buffer): Unit =
    val contentArea = errorMessage match
      case Some(msg) if area.height >= 2 =>
        val errStyle = Style.of(Color.White, Color.Red).bold
        buffer.fill(Rect(area.x, area.y, area.width, 1), Cell(" ", errStyle))
        val _        = buffer.setString(area.x, area.y, s"Error: $msg", errStyle, area.width)
        Rect(area.x, area.y + 1, area.width, area.height - 1)
      case Some(msg)                     =>
        val errStyle = Style.of(Color.White, Color.Red).bold
        buffer.fill(area, Cell(" ", errStyle))
        val _        = buffer.setString(area.x, area.y, s"Error: $msg", errStyle, area.width)
        Rect(area.x, area.y, 0, 0)
      case None                          => area
    if !contentArea.isEmpty then
      current match
        case None       =>
          val _ = buffer.setString(
            contentArea.x,
            contentArea.y,
            "No golden diffs to review.",
            Style.Default.dim,
            contentArea.width,
          )
        case Some(diff) =>
          mode match
            case DiffViewMode.SideBySide => renderSideBySide(contentArea, buffer, diff)
            case DiffViewMode.Unified    => renderUnified(contentArea, buffer, diff)

  private def renderSideBySide(area: Rect, buffer: Buffer, diff: GoldenDiff): Unit =
    val hasSeparator = area.width >= 3
    val leftWidth    = if hasSeparator then (area.width - 1) / 2 else area.width
    val rightWidth   = if hasSeparator then area.width - 1 - leftWidth else 0
    val sepX         = area.x + leftWidth
    val rightX       = sepX + 1
    val hasSubHeader = area.height >= 2
    val rowsArea     =
      if hasSubHeader then
        val titleStyle = Style.Default.bold.dim
        val _          = buffer.setString(area.x, area.y, "expected", titleStyle, leftWidth)
        if hasSeparator then
          val _ = buffer.setString(sepX, area.y, "│", Style.Default.dim, 1)
          val _ = buffer.setString(rightX, area.y, "actual", titleStyle, rightWidth)
        Rect(area.x, area.y + 1, area.width, area.height - 1)
      else area
    val expected     = GoldenReviewSession.splitLines(diff.expected)
    val actual       = GoldenReviewSession.splitLines(diff.actual)
    val totalLines   = math.max(expected.length, actual.length)
    val startLine    = math.min(scroll, math.max(0, totalLines - rowsArea.height))
    var row          = 0
    while row < rowsArea.height && startLine + row < totalLines do
      val idx      = startLine + row
      val y        = rowsArea.y + row
      val expOpt   = if idx < expected.length then Some(expected(idx)) else None
      val actOpt   = if idx < actual.length then Some(actual(idx)) else None
      val same     = expOpt == actOpt
      val expStyle = if same then Style.Default else Style.fg(Color.Red)
      val actStyle = if same then Style.Default else Style.fg(Color.Green)
      expOpt.foreach(line => buffer.setString(rowsArea.x, y, line, expStyle, leftWidth))
      if hasSeparator then
        val _ = buffer.setString(sepX, y, "│", Style.Default.dim, 1)
        actOpt.foreach(line => buffer.setString(rightX, y, line, actStyle, rightWidth))
      row += 1

  private def renderUnified(area: Rect, buffer: Buffer, diff: GoldenDiff): Unit =
    val lines     = GoldenReviewSession.unifiedDiff(diff.expected, diff.actual)
    val startLine = math.min(scroll, math.max(0, lines.size - area.height))
    var row       = 0
    while row < area.height && startLine + row < lines.size do
      val entry           = lines(startLine + row)
      val (prefix, style) = entry.kind match
        case GoldenReviewSession.DiffLineKind.Context => ("  ", Style.Default)
        case GoldenReviewSession.DiffLineKind.Removed => ("- ", Style.fg(Color.Red))
        case GoldenReviewSession.DiffLineKind.Added   => ("+ ", Style.fg(Color.Green))
      val _               = buffer.setString(area.x, area.y + row, s"$prefix${entry.text}", style, area.width)
      row += 1

object GoldenReviewSession:

  private[testsupport] enum DiffLineKind:
    case Context, Removed, Added

  private[testsupport] final case class DiffLine(kind: DiffLineKind, text: String)

  private val MaxLcsCells: Long = 40_000L

  private[testsupport] def splitLines(text: String): Array[String] =
    text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1)

  /** Computes unified diff lines using LCS for bounded inputs, falling back to index-aligned output when the frame size
    * would exceed [[MaxLcsCells]].
    */
  private[testsupport] def unifiedDiff(expected: String, actual: String): Vector[DiffLine] =
    val left  = splitLines(expected)
    val right = splitLines(actual)
    if left.length.toLong * right.length.toLong > MaxLcsCells then indexAlignedDiff(left, right)
    else lcsDiff(left, right)

  private def indexAlignedDiff(left: Array[String], right: Array[String]): Vector[DiffLine] =
    val maxLen  = math.max(left.length, right.length)
    val builder = Vector.newBuilder[DiffLine]
    var i       = 0
    while i < maxLen do
      val l = if i < left.length then Some(left(i)) else None
      val r = if i < right.length then Some(right(i)) else None
      (l, r) match
        case (Some(a), Some(b)) if a == b => builder += DiffLine(DiffLineKind.Context, a)
        case (Some(a), Some(b))           =>
          builder += DiffLine(DiffLineKind.Removed, a)
          builder += DiffLine(DiffLineKind.Added, b)
        case (Some(a), None)              => builder += DiffLine(DiffLineKind.Removed, a)
        case (None, Some(b))              => builder += DiffLine(DiffLineKind.Added, b)
        case (None, None)                 => ()
      i += 1
    builder.result()

  private def lcsDiff(left: Array[String], right: Array[String]): Vector[DiffLine] =
    val m       = left.length
    val n       = right.length
    val dp      = Array.ofDim[Int](m + 1, n + 1)
    var i       = m - 1
    while i >= 0 do
      var j = n - 1
      while j >= 0 do
        dp(i)(j) =
          if left(i) == right(j) then dp(i + 1)(j + 1) + 1
          else math.max(dp(i + 1)(j), dp(i)(j + 1))
        j -= 1
      i -= 1
    val builder = Vector.newBuilder[DiffLine]
    var x       = 0
    var y       = 0
    while x < m || y < n do
      if x < m && y < n && left(x) == right(y) then
        builder += DiffLine(DiffLineKind.Context, left(x))
        x += 1
        y += 1
      else if x < m && (y == n || dp(x + 1)(y) >= dp(x)(y + 1)) then
        builder += DiffLine(DiffLineKind.Removed, left(x))
        x += 1
      else
        builder += DiffLine(DiffLineKind.Added, right(y))
        y += 1
    builder.result()

  /** Writes `content` to `fixturePath` only after verifying it contains no `..`, has a valid single-segment filename,
    * traverses no symbolic link below the trusted root (`baseDirectory` when supplied; otherwise `cwd` for relative
    * paths, the system temporary directory when inside it, or the filesystem root), is not an existing non-regular
    * file, and writes atomically via a temporary file and rename.
    */
  private[testsupport] def writeFixtureSafely(
      fixturePath: Path,
      baseDirectory: Option[Path],
      content: String,
  ): Either[String, Unit] =
    if hasParentTraversal(fixturePath) then Left(s"refusing path with parent traversal: $fixturePath")
    else
      val normalizedTarget = fixturePath.toAbsolutePath.normalize
      (Option(normalizedTarget.getParent), Option(normalizedTarget.getFileName).map(_.toString)) match
        case (None, _) | (_, None)                                   =>
          Left(s"invalid fixture path: $fixturePath")
        case (Some(_), Some(name)) if !SafeFixtureName.isValid(name) =>
          Left(s"invalid fixture filename '$name': expected a single safe segment")
        case (Some(parent), Some(fileName))                          =>
          baseDirectory match
            case Some(base) => writeInsideBase(base, normalizedTarget, parent, fileName, content)
            case None       => writeInsideParent(fixturePath, normalizedTarget, parent, fileName, content)

  private def writeInsideBase(
      baseDirectory: Path,
      target: Path,
      parent: Path,
      fileName: String,
      content: String,
  ): Either[String, Unit] =
    val normalizedBase = baseDirectory.toAbsolutePath.normalize
    if !target.startsWith(normalizedBase) || target == normalizedBase then
      Left(s"fixture path escapes base directory: $target")
    else
      try
        if !Files.exists(normalizedBase, LinkOption.NOFOLLOW_LINKS) then
          val _ = Files.createDirectories(normalizedBase)
        val _ = SafeFixtureName.writeUtf8ContainedNoFollow(
          normalizedBase,
          relativeSegments(normalizedBase, parent),
          fileName,
          content,
        )
        Right(())
      catch
        case error: (IOException | SecurityException | IllegalArgumentException) =>
          Left(s"failed to write fixture $target: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}")

  private def writeInsideParent(
      originalPath: Path,
      target: Path,
      parent: Path,
      fileName: String,
      content: String,
  ): Either[String, Unit] =
    implicitAnchor(originalPath, target) match
      case None         => Left(s"invalid fixture path: $originalPath")
      case Some(anchor) =>
        try
          val _ = SafeFixtureName.writeUtf8ContainedNoFollow(
            anchor,
            relativeSegments(anchor, parent),
            fileName,
            content,
          )
          Right(())
        catch
          case error: (IOException | SecurityException | IllegalArgumentException) =>
            Left(
              s"failed to write fixture $target: ${Option(error.getMessage).getOrElse(error.getClass.getSimpleName)}"
            )

  private def implicitAnchor(originalPath: Path, normalizedTarget: Path): Option[Path] =
    val cwd = Path.of("").toAbsolutePath.normalize
    if !originalPath.isAbsolute then
      Some(cwd).filter(root => normalizedTarget.startsWith(root) && normalizedTarget != root)
    else
      val tmpDir = Option(System.getProperty("java.io.tmpdir"))
        .filter(_.nonEmpty)
        .map(path => Path.of(path).toAbsolutePath.normalize)
      tmpDir
        .filter(root => normalizedTarget.startsWith(root) && normalizedTarget != root)
        .orElse(Option(normalizedTarget.getRoot))

  private def relativeSegments(anchor: Path, parent: Path): Seq[String] =
    if parent == anchor then Seq.empty
    else
      val rel = anchor.relativize(parent)
      (0 until rel.getNameCount).map(i => rel.getName(i).toString)

  private def hasParentTraversal(path: Path): Boolean =
    var i     = 0
    var found = false
    while !found && i < path.getNameCount do
      if path.getName(i).toString == ".." then found = true
      i += 1
    found

/** Entry-point helpers for running an interactive [[GoldenReviewSession]]. */
object GoldenReviewer:

  /** Runs an interactive review session over `diffs` using `backend`, restricting writes to `baseDirectory`. */
  def run(
      diffs: IndexedSeq[GoldenDiff],
      baseDirectory: Path,
      backend: Backend,
  ): Either[RunnerError, ReviewSummary] =
    GoldenReviewSession(diffs, Some(baseDirectory)).run(backend)
