package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, StatefulWidget, Style, VersionedState}

import java.nio.file.Path
import scala.collection.mutable

/** Caller-owned, render-thread-confined directory snapshots and interaction state.
  *
  * Construction, navigation and painting perform no filesystem IO. Call [[beginLoad]] on the owner thread, acquire
  * `DirectoryListing.load(request.directory)` on a worker, then [[install]] on the owner thread and request a redraw.
  * Never mutate this state from the worker. [[directoriesToLoad]] reports visible unloaded branches; loading and failed
  * branches are excluded until explicitly retried. [[loadVisible]] is a blocking convenience for small local trees, to
  * call explicitly outside painting, not a background pre-warm of mutable state.
  *
  * Links outside root are followed; this is not a sandbox. Cycle checks use only snapshot identities along the current
  * ancestor chain, so sibling aliases remain independently browsable. Selection, expansion and scroll are caller-owned.
  */
final class DirectoryTreeState(val root: Path) extends VersionedState:
  private final case class View(
      entries: Vector[(Path, Boolean)],
      paths: Vector[Path],
      indices: Map[Path, Int],
      missing: Vector[Path],
  )
  private var cached: Option[View] = None
  def selected: Option[Path]       = selectedValue

  def selected_=(value: Option[Path]): Unit =
    selectedValue = value
    touch()

  private var selectedValue: Option[Path] = None
  def offset: Int                         = offsetValue

  def offset_=(value: Int): Unit =
    offsetValue = value
    touch()

  private var offsetValue: Int    = 0
  val expanded: mutable.Set[Path] = new TreeExpansion(() => { cached = None; touch() })
  private val listings            = DirectoryListings()

  /** Pure lookup; an unloaded, loading or failed branch has no children. */
  def childrenOf(directory: Path): Vector[Path] = listings.childrenOf(directory)

  def loadState(directory: Path): DirectoryLoadState = listings.loadState(directory)

  /** Starts or supersedes a generation; call on the owning render thread, not the worker. */
  def beginLoad(directory: Path): DirectoryLoadRequest =
    invalidate(Some(directory))
    val request = listings.begin(directory)
    touch()
    request

  /** Installs only the latest outstanding generation from this state. False means stale, foreign or mismatched data. A
    * completion is single-use. Errors remain observable through [[loadState]] and render as an empty branch.
    */
  def install(request: DirectoryLoadRequest, result: Either[Throwable, DirectoryListing]): Boolean =
    val installed = listings.install(request, result)
    if installed then
      cached = None
      touch()
    installed

  /** Drops snapshots and retires in-flight generations. Loading resumes only on an explicit request. */
  def invalidate(directory: Option[Path] = None): Unit =
    cached = None
    listings.invalidate(directory)
    touch()

  /** Visible unloaded directories, with cycles suppressed using acquired identities. Does not start work. */
  def directoriesToLoad: Vector[Path] =
    view.missing

  /** Explicit blocking migration helper. Call only on the owner thread, before painting; never on a worker. For slow
    * filesystems prefer beginLoad / DirectoryListing.load / install. Failed branches are not retried here.
    */
  def loadVisible(): Unit =
    var pending = directoriesToLoad
    while pending.nonEmpty do
      pending.foreach { directory =>
        val request = beginLoad(directory)
        val _       = install(request, DirectoryListing.load(directory))
      }
      pending = directoriesToLoad

  def selectNext(): Unit     = moveSelection(+1)
  def selectPrevious(): Unit = moveSelection(-1)

  /** Selects the first visible entry — the Home key's move. A no-op on an empty tree. */
  def selectFirst(): Unit =
    val visible = view
    if visible.paths.nonEmpty then selected = Selection.first(visible.paths.size).map(visible.paths(_))

  /** Selects the last visible entry — the End key's move. A no-op on an empty tree. Like [[TreeState.selectLast]], it
    * leaves `offset` alone: the next render scrolls the selection into view.
    */
  def selectLast(): Unit =
    val visible = view
    if visible.paths.nonEmpty then selected = Selection.last(visible.paths.size).map(visible.paths(_))

  /** Moves the selection `delta` visible entries, clamped at both ends — the screenful jump PageUp and PageDown make. A
    * negative `delta` moves toward the first entry. A no-op on an empty tree.
    */
  def selectBy(delta: Int): Unit = moveSelection(delta)

  /** Expands/collapses a known directory. Schedule acquisition of newly visible branches separately. */
  def toggle(): Unit =
    val _ = view
    selected
      .filter(path => path == root || listings.isKnownDirectory(path))
      .foreach { path =>
        if expanded.contains(path) then expanded -= path else expanded += path
      }

  def visiblePaths(): Vector[Path] = view.paths

  private[widgets] def visibleEntries(): Vector[(Path, Boolean)] = view.entries

  private[widgets] def selectedIndex: Option[Int] = selected.flatMap(view.indices.get)

  /** Retains only the current snapshot/expansion generation; acquisition changes and direct set mutations retire it. */
  private def view: View =
    val visible = cachedView
    if visible.paths.isEmpty && (selectedValue.nonEmpty || offsetValue != 0) then
      selectedValue = None
      offsetValue = 0
      touch()
    visible

  private def cachedView: View = cached match
    case Some(visible) => visible
    case None          =>
      val visible = snapshotWalk()
      cached = Some(visible)
      visible

  private def snapshotWalk(): View =
    val visible = Vector.newBuilder[(Path, Boolean)]
    val missing = Vector.newBuilder[Path]
    val stack   = scala.collection.mutable.ArrayDeque[(Path, Set[Path], Int)]()
    stack.prepend((root, Set.empty, 0))
    while stack.nonEmpty do
      val (directory, ancestors, index) = stack.removeHead()
      listings.get(directory) match
        case None          =>
          if index == 0 && loadState(directory) == DirectoryLoadState.Unloaded then missing += directory
        case Some(listing) =>
          if index < listing.entries.size then
            stack.prepend((directory, ancestors, index + 1))
            val entry = listing.entries(index)
            visible += ((entry.path, entry.isDirectory))
            val chain = ancestors + listing.identity
            if entry.isDirectory && expanded.contains(entry.path) && !chain.contains(entry.identity) then
              stack.prepend((entry.path, chain, 0))
    val entries = visible.result()
    val paths   = entries.map(_._1)
    View(entries, paths, paths.iterator.zipWithIndex.toMap, missing.result())

  private def moveSelection(delta: Int): Unit =
    val visible = view
    if visible.paths.nonEmpty then
      selected = Selection.by(selectedIndex, visible.paths.size, delta).map(visible.paths(_))

/** A filesystem browser — [[Tree]] with the filesystem as its node source: lazy-loaded directory listings with
  * expand/collapse markers, `/`-suffixed directory names, selection highlight, and scroll-to-selection.
  */
final case class DirectoryTree(
    style: Style = Style.Default,
    highlightStyle: Style = Style.Default.reverse,
) extends StatefulWidget[DirectoryTreeState]:

  def render(area: Rect, buffer: Buffer, state: DirectoryTreeState): Unit =
    if !area.isEmpty then
      val visible       = state.visibleEntries()
      val selectedIndex = state.selectedIndex
      val nextOffset    = TreeRows.render(
        area,
        buffer,
        visible,
        state.offset,
        selectedIndex,
        (path, _) => state.selected.contains(path),
        (path, isDir) => rowText(path, isDir, state),
        style,
        highlightStyle,
      )
      if nextOffset != state.offset then state.offset = nextOffset

  private def rowText(path: Path, isDirectory: Boolean, state: DirectoryTreeState): String =
    val depth  = state.root.relativize(path).getNameCount - 1
    val indent = "  ".repeat(math.max(0, depth))
    val name   = path.getFileName.toString
    if isDirectory then
      val marker = if state.expanded.contains(path) then "▾ " else "▸ "
      s"$indent$marker$name/"
    else s"$indent  $name"
