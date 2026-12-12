package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, StatefulWidget, Style, VersionedState, Widget}

/** Caller-owned scroll offset for a [[ScrollView]].
  *
  * Render-thread-only. Every mutation raises `version` (see [[io.worxbend.tui.core.Versioned]]), so a DSL node that
  * paints this state notices a write made outside the event path — a background result applied on the render thread —
  * and schedules the frame that shows it, with no `Signal` write and no `requestRedraw()`.
  */
final class ScrollViewState extends VersionedState:
  def offset: Int = offsetValue

  def offset_=(value: Int): Unit =
    offsetValue = value
    touch()

  private var offsetValue: Int                 = 0
  private[widgets] var lastViewportHeight: Int = 1
  private[widgets] var lastContentHeight: Int  = 0

  /** The furthest down the content can be scrolled: the last row of content, less a viewport's worth.
    *
    * Both figures are recorded by the most recent render, because the state has no way of knowing the size of an area
    * it has never been drawn into. On a state that has never rendered this is `0`, so every move below is a no-op until
    * the first frame — which is the right answer, since there is no content to move over yet.
    */
  private[widgets] def maxOffset: Int = math.max(0, lastContentHeight - lastViewportHeight)

  /** Whether the view shows the last row of the content as of the most recent render — scrolled all the way down, or
    * content that fits. `true` on a state that has never rendered. What a follow-the-tail view asks before new content
    * arrives: at the end, it moves to the new end; scrolled up, it stays.
    */
  def isAtEnd: Boolean = offset >= maxOffset

  /** Moves the offset `delta` rows — negative is toward the top — and clamps it into the scrollable range. Every other
    * move on this class goes through here, so there is one owner of the clamp.
    */
  def scrollBy(delta: Int): Unit =
    offset = math.max(0L, math.min(maxOffset.toLong, offset.toLong + delta)).toInt

  /** Scrolls so that content row `row` is the first one visible, clamped into the scrollable range. */
  def scrollTo(row: Int): Unit =
    offset = math.max(0, math.min(maxOffset, row))

  /** Scrolls as little as possible to bring content rows `top` until `top + height` into view: a range below the window
    * ends at its bottom edge, a range above it starts at its top edge, and a range already visible changes nothing. A
    * range taller than the viewport is left alone while any of it is in view — it cannot fit, and jumping to its first
    * row would yank away the part the reader is looking at (a click into a tall pane focuses it) — and otherwise shows
    * its first row. Clamped into the scrollable range like every other move, and — like them — a no-op before the first
    * render has recorded the viewport.
    *
    * This replaces the hand-written `scrollTo` arithmetic a view used to do to keep a selection on screen; the DSL's
    * `scrollView` calls it for the focused child and for elements marked `.ensureVisible`.
    */
  def reveal(top: Int, height: Int): Unit =
    val bottom    = top.toLong + math.max(0, height).toLong
    val windowEnd = offset.toLong + lastViewportHeight.toLong
    val overlaps  = top.toLong < windowEnd && bottom > offset.toLong
    if height > lastViewportHeight && overlaps then ()
    else if top < offset then scrollTo(top)
    else if bottom > windowEnd then
      val target =
        math.max(Int.MinValue.toLong, math.min(Int.MaxValue.toLong, math.min(top.toLong, bottom - lastViewportHeight)))
      scrollTo(target.toInt)

  /** The identity of the last visibility request the DSL's `scrollView` acted on, so a request that persists across
    * frames scrolls once rather than pinning the view; `None` once no request is present. Written only by the DSL.
    */
  private[tui] var revealedRequest: Option[String] = None

  /** The visibility request the DSL's focus pass found under this view for the coming frame (the focused child's, or
    * the first `.ensureVisible` mark's), so the view can scroll to it *before* it paints. Written only by the DSL.
    */
  private[tui] var pendingReveal: Option[String] = None

  /** Where each request the last paint could have made landed, in content coordinates — every focusable and every mark
    * under this view, by request identity. What [[pendingReveal]] is looked up in. Written only by the DSL.
    */
  private[tui] var placements: String => Option[Rect] = _ => None

  /** Set when the DSL moved the offset *after* this frame painted (a request it could not place beforehand), so the
    * frame that shows the new offset is owed even though the version was read after the paint. Written only by the DSL.
    */
  private[tui] var owesFrame: Boolean = false

  /** The viewport height the last render recorded, at least one row. */
  private[tui] def viewportRows: Int = math.max(1, lastViewportHeight)

  def scrollUp(count: Int = 1): Unit =
    scrollBy(-count)

  def scrollDown(count: Int = 1): Unit =
    scrollBy(count)

  /** Jumps to the top of the content — the Home key's move. */
  def first(): Unit =
    offset = 0

  /** Jumps to the bottom of the content — the End key's move. A no-op before the first render, which is when the
    * content and viewport heights this depends on are first recorded.
    */
  def last(): Unit =
    offset = maxOffset

  /** Scrolls up by one viewport — the PageUp move. Falls back to a single row before the first render, so a key press
    * that arrives early still does something rather than nothing.
    */
  def pageUp(): Unit =
    scrollBy(-math.max(1, lastViewportHeight))

  /** Scrolls down by one viewport — the PageDown move, the mirror of [[pageUp]]. */
  def pageDown(): Unit =
    scrollBy(math.max(1, lastViewportHeight))

/** A vertically scrollable window over content taller than the viewport.
  *
  * Each frame the content is handed its full `contentHeight` rect — it lays itself out as if all of it were on screen —
  * but the offscreen buffer it draws into covers only the scrolled-to window, so rows above and below are clipped by
  * the buffer's own bounds instead of being drawn and thrown away. That keeps the per-frame cost proportional to the
  * viewport rather than to the document: a 10 000-row content used to allocate two 2-million-element arrays and fill
  * them on every keystroke. The window is then blitted into place and a scrollbar drawn on the right edge when the
  * content overflows. Content height is explicit (the caller knows its data) — an intrinsic-measure pass is future
  * work.
  *
  * `contentIdentity` matters only to a searched view: it is an equality-comparable stand-in for what `content` draws,
  * for a caller that rebuilds the content widget every frame (the DSL does). `None` means the content widget itself is
  * the identity. Two renders whose identity, size and query are equal reuse the matches the first one found.
  */
final case class ScrollView(
    content: Widget,
    contentHeight: Int,
    showScrollbar: Boolean = true,
    contentIdentity: Option[Any] = None,
    matchStyle: Style = SearchHighlight.DefaultMatchStyle,
    currentMatchStyle: Style = SearchHighlight.DefaultCurrentStyle,
) extends StatefulWidget[ScrollViewState]:

  def render(area: Rect, buffer: Buffer, state: ScrollViewState): Unit = paint(area, buffer, state, None)

  /** Draws the view searched for `search`'s query: matches below and above the fold are found too, every match is
    * highlighted in `matchStyle` (the current one in `currentMatchStyle`), and the view scrolls to the current match
    * once per query change or step. Finding them costs one paint of the whole content, paid once per query and content
    * (see `contentIdentity`): later frames reuse the matches and paint only the window, like an unsearched view. Render
    * thread only.
    */
  def render(area: Rect, buffer: Buffer, state: ScrollViewState, search: SearchState): Unit =
    paint(area, buffer, state, Some(search))

  private def paint(area: Rect, buffer: Buffer, state: ScrollViewState, search: Option[SearchState]): Unit =
    if !area.isEmpty then
      if contentHeight <= 0 then
        state.lastViewportHeight = area.height
        state.lastContentHeight = 0
        if state.offset != 0 then state.offset = 0
        search.foreach(_.record(Vector.empty, 0))
      else
        state.lastViewportHeight = area.height
        state.lastContentHeight = contentHeight
        val clamped        = math.max(0, math.min(state.offset, contentHeight - area.height))
        if clamped != state.offset then state.offset = clamped
        val overflows      = contentHeight > area.height
        val scrollbarWidth = if showScrollbar && overflows then 1 else 0
        val contentWidth   = area.width - scrollbarWidth
        if contentWidth <= 0 then search.foreach(_.record(Vector.empty, 0))
        else
          val document  = Rect(0, 0, contentWidth, contentHeight)
          val offscreen = search.filter(_.isActive) match
            case Some(active) => searchedOffscreen(active, state, area, contentWidth, document)
            case None         =>
              search.foreach(_.record(Vector.empty, 0))
              windowedOffscreen(state, area, contentWidth, document)
          buffer.blit(offscreen, area.position, windowOf(state, area, contentWidth))
          if scrollbarWidth == 1 then Scrollbar(contentHeight, state.offset).render(area, buffer)

  /** Finds the matches (from the cache, or by painting the whole document once), records them and scrolls to the
    * current one, then highlights them in whichever buffer that path painted.
    */
  private def searchedOffscreen(
      active: SearchState,
      state: ScrollViewState,
      area: Rect,
      contentWidth: Int,
      document: Rect,
  ): Buffer =
    val key              = (contentIdentity.getOrElse(content), contentWidth, contentHeight)
    val (found, painted) = active.cachedMatches(key) match
      case Some(cached) => (cached, None)
      case None         =>
        val whole   = Buffer(document)
        content.render(document, whole)
        val matches = SearchHighlight.find(SearchHighlight.glyphsIn(whole, document), active.query)
        active.remember(key, matches)
        (matches, Some(whole))
    active.record(found, state.offset)
    active.takeReveal().foreach(hit => state.reveal(hit.row, 1))
    // the window is taken only now, after the reveal may have moved the offset
    val offscreen        = painted.getOrElse(windowedOffscreen(state, area, contentWidth, document))
    SearchHighlight.paint(offscreen, offscreen.area, 0, 0, active, matchStyle, currentMatchStyle)
    offscreen

  /** Paints only the scrolled-to window, in the content's own coordinate space: rows `state.offset` up to the
    * viewport's bottom. The content still receives the whole `contentHeight` rect, so anything that positions itself
    * relative to the document (a header at row 0, a footer at the last row) lands where it always did; the buffer clips
    * the rest.
    */
  private def windowedOffscreen(state: ScrollViewState, area: Rect, contentWidth: Int, document: Rect): Buffer =
    val windowed = Buffer(windowOf(state, area, contentWidth))
    content.render(document, windowed)
    windowed

  private def windowOf(state: ScrollViewState, area: Rect, contentWidth: Int): Rect =
    Rect(0, state.offset, contentWidth, math.min(area.height, contentHeight - state.offset))
