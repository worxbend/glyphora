package io.worxbend.tui.widgets

import io.worxbend.tui.core.{CharWidth, Line, Span, Style}

import scala.collection.mutable

/** Names one run of context in a patch — the `segment`th part of hunk `hunk` of file `file` — so an expanded run stays
  * expanded while the same patch is redrawn.
  */
private[widgets] final case class DiffFold(file: Int, hunk: Int, segment: Int)

/** One kind of diff line, for the renderer. */
private[widgets] enum DiffKind:
  case Context, Added, Removed

/** One side of a body row: its kind, its line number on that side, and its text, already styled. */
private[widgets] final case class DiffSide(kind: DiffKind, number: Option[Int], text: Line)

/** One row of a laid-out [[DiffView]]. `Body` is a unified row with its old and new numbers; `Pair` a split row. */
private[widgets] enum DiffRow:
  case Notice(text: String)
  case FileHeader(title: String)
  case HunkHeader(text: String)
  case Collapsed(count: Int, fold: DiffFold)
  case Body(side: DiffSide, numbers: Seq[Option[Int]])
  case Pair(left: Option[DiffSide], right: Option[DiffSide])

private[widgets] object DiffRow:

  /** A hunk, cut into runs of context and blocks of change; a change is removed lines followed by added ones. */
  private enum Segment:
    case Unchanged(lines: Seq[(Int, Int, String)])
    case Changed(removed: Seq[(Int, String)], added: Seq[(Int, String)])

  /** Digits in the largest line number any hunk of `patch` reaches, so every gutter lines up. */
  def gutterWidth(patch: Patch): Int =
    var largest = 0
    var hasHunk = false
    val files   = patch.files.iterator
    while files.hasNext do
      val hunks = files.next().hunks.iterator
      while hunks.hasNext do
        val h     = hunks.next()
        var oldC  = 0
        var newC  = 0
        val lines = h.lines.iterator
        while lines.hasNext do
          lines.next() match
            case DiffLine.Context(_) => oldC += 1; newC += 1
            case DiffLine.Added(_)   => newC += 1
            case DiffLine.Removed(_) => oldC += 1
        val end   = math.max(h.oldStart + oldC - 1, h.newStart + newC - 1)
        if !hasHunk || end > largest then
          largest = end
          hasHunk = true
    if !hasHunk then 1 else math.max(1, largest.toString.length)

  /** The widest line text among `rows`, in columns — how far a [[DiffViewState]] may scroll sideways. */
  def widestText(rows: IndexedSeq[DiffRow]): Int =
    rows.iterator
      .map {
        case Body(side, _)     => side.text.width
        case Pair(left, right) => math.max(left.fold(0)(_.text.width), right.fold(0)(_.text.width))
        case _                 => 0
      }
      .maxOption
      .getOrElse(0)

  /** The indices of every hunk header among `rows` — the stops [[DiffViewState.nextHunk]] and its siblings jump to. */
  def hunkRows(rows: IndexedSeq[DiffRow]): IndexedSeq[Int] =
    rows.indices.filter { index =>
      rows(index) match
        case HunkHeader(_) => true
        case _             => false
    }

  def layout(patch: Patch, options: DiffViewOptions, expanded: Set[DiffFold]): IndexedSeq[DiffRow] =
    val out       = Vector.newBuilder[DiffRow]
    if patch.approximate then out += Notice(options.approximateNotice)
    val files     = patch.files.iterator
    var fileIndex = 0
    while files.hasNext do
      val file      = files.next()
      val title     = (file.oldPath, file.newPath) match
        case (Some(before), Some(after)) if before != after => Some(s"$before → $after")
        case (before, after)                                => after.orElse(before)
      val lexer     = options.lexer.orElse(if options.lexerFromPath then lexerFor(file) else None)
      title.foreach(t => out += FileHeader(t))
      val hunks     = file.hunks.iterator
      var hunkIndex = 0
      while hunks.hasNext do
        val hunk = hunks.next()
        out += HunkHeader(Patch.header(hunk))
        out ++= body(hunk, options, lexer, expanded, DiffFold(fileIndex, hunkIndex, _))
        hunkIndex += 1
      fileIndex += 1
    out.result()

  /** The built-in lexer the extension of `file`'s path names — its new path, or its old one for a deleted file. */
  private def lexerFor(file: FilePatch): Option[Lexer] =
    file.newPath.orElse(file.oldPath).flatMap { path =>
      val name = path.drop(path.lastIndexOf('/') + 1)
      val dot  = name.lastIndexOf('.')
      Option.when(dot > 0 && dot < name.length - 1)(name.drop(dot + 1)).flatMap(Lexer.forName)
    }

  private def segments(hunk: Hunk): Seq[Segment] =
    val out                  = Vector.newBuilder[Segment]
    var oldLine              = hunk.oldStart
    var newLine              = hunk.newStart
    var context              = Vector.empty[(Int, Int, String)]
    var removed              = Vector.empty[(Int, String)]
    var added                = Vector.empty[(Int, String)]
    def flushChange(): Unit  =
      if removed.nonEmpty || added.nonEmpty then out += Segment.Changed(removed, added)
      removed = Vector.empty
      added = Vector.empty
    def flushContext(): Unit =
      if context.nonEmpty then out += Segment.Unchanged(context)
      context = Vector.empty
    hunk.lines.foreach {
      case DiffLine.Context(text) =>
        flushChange()
        context :+= ((oldLine, newLine, text))
        oldLine += 1
        newLine += 1
      case DiffLine.Removed(text) =>
        flushContext()
        if added.nonEmpty then flushChange()
        removed :+= ((oldLine, text))
        oldLine += 1
      case DiffLine.Added(text)   =>
        flushContext()
        added :+= ((newLine, text))
        newLine += 1
    }
    flushChange()
    flushContext()
    out.result()

  private def body(
      hunk: Hunk,
      options: DiffViewOptions,
      lexer: Option[Lexer],
      expanded: Set[DiffFold],
      foldAt: Int => DiffFold,
  ): Seq[DiffRow] =
    val parts = segments(hunk)
    parts.zipWithIndex.flatMap {
      case (Segment.Unchanged(lines), index)    =>
        val fold = foldAt(index)
        val keep = if expanded.contains(fold) then None else options.contextLines
        folded(lines, keep, leading = index == 0, trailing = index == parts.size - 1).map {
          case Left(count) => Collapsed(count, fold)
          case Right(line) => contextRow(line, options, lexer)
        }
      case (Segment.Changed(removed, added), _) => changeRows(removed, added, options, lexer)
    }

  /** One unchanged line, numbered on both sides. */
  private def contextRow(line: (Int, Int, String), options: DiffViewOptions, lexer: Option[Lexer]): DiffRow =
    val (oldLine, newLine, text) = line
    val side = DiffSide(DiffKind.Context, None, styled(text, Style.Default, Set.empty, Style.Default, options, lexer))
    options.layout match
      case DiffLayout.Unified => Body(side, Seq(Some(oldLine), Some(newLine)))
      case DiffLayout.Split   => Pair(Some(side.copy(number = Some(oldLine))), Some(side.copy(number = Some(newLine))))

  /** A change block: removed lines above added ones (unified) or beside them (split), with changed words marked. */
  private def changeRows(
      removed: Seq[(Int, String)],
      added: Seq[(Int, String)],
      options: DiffViewOptions,
      lexer: Option[Lexer],
  ): Seq[DiffRow] =
    val marks    = wordMarks(removed, added, options)
    val oldSides = removed.zipWithIndex.map { case ((line, text), index) =>
      DiffSide(
        DiffKind.Removed,
        Some(line),
        styled(text, options.deletedStyle, marks(index)._1, options.deletedEmphasis, options, lexer),
      )
    }
    val newSides = added.zipWithIndex.map { case ((line, text), index) =>
      DiffSide(
        DiffKind.Added,
        Some(line),
        styled(text, options.insertedStyle, marks(index)._2, options.insertedEmphasis, options, lexer),
      )
    }
    options.layout match
      case DiffLayout.Unified =>
        oldSides.map(side => Body(side, Seq(side.number, None))) ++
          newSides.map(side => Body(side, Seq(None, side.number)))
      case DiffLayout.Split   =>
        (0 until math.max(oldSides.size, newSides.size)).map(index => Pair(oldSides.lift(index), newSides.lift(index)))

  /** Per row of a change block, the changed-word offsets on the removed and the added line; empty where a line has no
    * counterpart or word highlighting is off.
    */
  private def wordMarks(
      removed: Seq[(Int, String)],
      added: Seq[(Int, String)],
      options: DiffViewOptions,
  ): IndexedSeq[(Set[Int], Set[Int])] =
    (0 until math.max(removed.size, added.size)).map { index =>
      if options.wordHighlight && index < removed.size && index < added.size then
        changedWords(removed(index)._2, added(index)._2)
      else (Set.empty[Int], Set.empty[Int])
    }

  /** The lines of a context run to keep, with `Left(count)` where `count` hidden lines fold into one row. A leading run
    * keeps its last `keep` lines, a trailing one its first, a run between changes both; folding one line into a row
    * saves nothing, so a run is folded only when it would hide at least two.
    */
  private def folded[A](lines: Seq[A], keep: Option[Int], leading: Boolean, trailing: Boolean): Seq[Either[Int, A]] =
    keep match
      case None    => lines.map(Right(_))
      case Some(n) =>
        val head   = if leading && !trailing then 0 else n
        val tail   = if trailing then 0 else n
        val hidden = lines.size - head - tail
        if hidden < 2 then lines.map(Right(_))
        else (lines.take(head).map(Right(_)) :+ Left(hidden)) ++ lines.takeRight(tail).map(Right(_))

  /** A token of a line for the word diff: a run of letters, digits and `_`, a run of whitespace, or one other cluster.
    * Each token remembers the UTF-16 offset it starts at, which is what the styled spans are cut on.
    */
  private def tokens(text: String): IndexedSeq[(String, Int)] =
    val out     = Vector.newBuilder[(String, Int)]
    val current = StringBuilder()
    var start   = 0
    var at      = 0
    var kind    = -1
    CharWidth.graphemeClusters(text).foreach { cluster =>
      val first     = cluster.codePointAt(0)
      val clusterOf =
        if Character.isLetterOrDigit(first) || first == '_' then 0
        else if Character.isWhitespace(first) then 1
        else 2
      if current.nonEmpty && (clusterOf != kind || clusterOf == 2) then
        out += ((current.result(), start))
        current.clear()
        start = at
      current.append(cluster)
      kind = clusterOf
      at += cluster.length
    }
    if current.nonEmpty then out += ((current.result(), start))
    out.result()

  /** The UTF-16 offsets of the characters that differ between a removed line and the added line that replaced it, found
    * by a word-level Myers diff — on the removed side and on the added side.
    */
  private def changedWords(before: String, after: String): (Set[Int], Set[Int]) =
    // Tokenization and offset sets are bounded too, not just Myers' quadratic trace. Minified/generated
    // one-line replacements retain their ordinary inserted/deleted tint without word-level emphasis.
    if before.length > 16384 || after.length > 16384 then (Set.empty, Set.empty)
    else
      val oldTokens = tokens(before)
      val newTokens = tokens(after)
      if oldTokens.size > 2048 || newTokens.size > 2048 then (Set.empty, Set.empty)
      else
        val (edits, exact) = MyersDiff.diffBounded(oldTokens.map(_._1), newTokens.map(_._1), 256)
        if !exact then (Set.empty, Set.empty)
        else
          val deleted  = Set.newBuilder[Int]
          val inserted = Set.newBuilder[Int]
          val it       = edits.iterator
          while it.hasNext do
            val edit = it.next()
            edit.op match
              case MyersDiff.Op.Delete => addTokenOffsets(deleted, oldTokens(edit.oldIndex))
              case MyersDiff.Op.Insert => addTokenOffsets(inserted, newTokens(edit.newIndex))
              case MyersDiff.Op.Equal  => ()
          (deleted.result(), inserted.result())

  private def addTokenOffsets(builder: mutable.Builder[Int, Set[Int]], token: (String, Int)): Unit =
    val start = token._2
    val end   = start + token._1.length
    var i     = start
    while i < end do
      builder += i
      i += 1

  /** `text` as spans: the lexer's styles (or none) over `tint`, with `emphasis` laid over the characters in `marked`.
    * Neighbouring characters that end up in the same style share a span.
    */
  private def styled(
      text: String,
      tint: Style,
      marked: Set[Int],
      emphasis: Style,
      options: DiffViewOptions,
      lexer: Option[Lexer],
  ): Line =
    val lexed = lexer.fold(Seq(Span.raw(text)))(_.highlightLine(text, options.syntaxTheme).spans)
    if marked.isEmpty then
      val out = Vector.newBuilder[Span]
      lexed.foreach { span =>
        if span.content.nonEmpty then out += Span(span.content, tint.patch(span.style))
      }
      Line(out.result())
    else
      val spans        = Vector.newBuilder[Span]
      val run          = StringBuilder()
      var hasStyle     = false
      var currentStyle = Style.Default
      var offset       = 0
      lexed.foreach { span =>
        val content  = span.content
        val base     = tint.patch(span.style)
        val emphBase = base.patch(emphasis)
        var i        = 0
        val len      = content.length
        while i < len do
          val current = if marked.contains(offset) then emphBase else base
          if hasStyle && current != currentStyle && run.nonEmpty then
            spans += Span(run.result(), currentStyle)
            run.clear()
          run.append(content.charAt(i))
          currentStyle = current
          hasStyle = true
          offset += 1
          i += 1
      }
      if run.nonEmpty then spans += Span(run.result(), currentStyle)
      Line(spans.result())
