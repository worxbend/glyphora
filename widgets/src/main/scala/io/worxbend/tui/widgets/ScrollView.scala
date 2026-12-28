package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Direction, Rect, StatefulWidget, Style, VersionedState, Widget}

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

  /** Horizontal scroll offset in columns (0 is the left edge). */
  def offsetX: Int = offsetXValue

  def offsetX_=(value: Int): Unit =
    if value != offsetXValue then
      offsetXValue = value
      touch()

  /** Alias for [[offsetX]]: the current horizontal scroll offset in columns. */
  def scrollX: Int = offsetXValue

  private var offsetValue: Int                 = 0
  private var offsetXValue: Int                = 0
  private[widgets] var lastViewportHeight: Int = 1
  private[widgets] var lastContentHeight: Int  = 0
  private[widgets] var lastViewportWidth: Int  = 1
  private[widgets] var lastContentWidth: Int   = 0

  /** The content width recorded by the most recent render (or set by the caller before rendering). */
  def contentWidth: Int = lastContentWidth

  def contentWidth_=(value: Int): Unit =
    val clamped = math.max(0, value)
    if clamped != lastContentWidth then
      lastContentWidth = clamped
      touch()

  /** The viewport width recorded by the most recent render (or set by the caller before rendering). */
  def viewportWidth: Int = lastViewportWidth

  def viewportWidth_=(value: Int): Unit =
    val clamped = math.max(0, value)
    if clamped != lastViewportWidth then
      lastViewportWidth = clamped
      touch()

  /** The furthest down the content can be scrolled: the last row of content, less a viewport's worth.
    *
    * Both figures are recorded by the most recent render, because the state has no way of knowing the size of an area
    * it has never been drawn into. On a state that has never rendered this is `0`, so every move below is a no-op until
    * the first frame — which is the right answer, since there is no content to move over yet.
    */
  private[widgets] def maxOffset: Int = math.max(0, lastContentHeight - lastViewportHeight)

  /** The furthest right the content can be scrolled: content width less viewport width, floored at 0. */
  def maxScrollX: Int = math.max(0, lastContentWidth - lastViewportWidth)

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

  /** Moves the horizontal offset `delta` columns — negative is toward the left — and clamps it to `0..maxScrollX`. */
  def scrollByX(delta: Int): Unit =
    offsetX = math.max(0L, math.min(maxScrollX.toLong, offsetX.toLong + delta)).toInt

  /** Scrolls so that content row `row` is the first one visible, clamped into the scrollable range. */
  def scrollTo(row: Int): Unit =
    offset = math.max(0, math.min(maxOffset, row))

  /** Scrolls horizontally so that content column `x` is at the left edge, clamped into `0..maxScrollX`. */
  def scrollToX(x: Int): Unit =
    offsetX = math.max(0, math.min(maxScrollX, x))

  def scrollRight(delta: Int = 1): Unit =
    scrollByX(delta)

  def scrollLeft(delta: Int = 1): Unit =
    scrollByX(-delta)

  /** Jumps to the left edge horizontally. */
  def firstX(): Unit =
    offsetX = 0

  /** Jumps to the right edge horizontally. */
  def lastX(): Unit =
    offsetX = maxScrollX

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

  /** Horizontal counterpart to [[reveal]]: scrolls as little as possible to bring columns `left` until `left + width`
    * into view, leaving a range wider than the viewport alone while any part of it overlaps the window.
    */
  def revealX(left: Int, width: Int): Unit =
    val right     = left.toLong + math.max(0, width).toLong
    val windowEnd = offsetX.toLong + lastViewportWidth.toLong
    val overlaps  = left.toLong < windowEnd && right > offsetX.toLong
    if width > lastViewportWidth && overlaps then ()
    else if left < offsetX then scrollToX(left)
    else if right > windowEnd then
      val target =
        math.max(Int.MinValue.toLong, math.min(Int.MaxValue.toLong, math.min(left.toLong, right - lastViewportWidth)))
      scrollToX(target.toInt)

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

  /** The viewport width the last render recorded, at least one column. */
  private[tui] def viewportCols: Int = math.max(1, lastViewportWidth)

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

/** A vertically (and optionally horizontally) scrollable window over content larger than the viewport.
  *
  * Each frame the content is handed its full `contentHeight` (and `contentWidth` when declared) rect — it lays itself
  * out as if all of it were on screen — but the offscreen buffer it draws into covers only the scrolled-to window (plus
  * a one-column gutter on each horizontally scrolled edge so wide graphemes cut by the window boundary are blanked in
  * their own style by `Buffer.blit`). That keeps the per-frame cost proportional to the viewport rather than to the
  * document. The window is then blitted into place and scrollbars are drawn on the right/bottom edges when the content
  * overflows, leaving the bottom-right corner clean when both scrollbars show.
  *
  * `contentIdentity` matters only to a searched view: it is an equality-comparable stand-in for what `content` draws,
  * for a caller that rebuilds the content widget every frame (the DSL does). `None` means the content widget itself is
  * the identity. Two renders whose identity, size and query are equal reuse the matches the first one found.
  */
final case class ScrollView(
    content: Widget,
    contentHeight: Int,
    showScrollbar: Boolean = true,
    showHorizontalScrollbar: Boolean = true,
    contentWidth: Option[Int] = None,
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
        state.lastViewportWidth = area.width
        state.lastContentWidth = 0
        if state.offset != 0 then state.offset = 0
        if state.offsetX != 0 then state.offsetX = 0
        search.foreach(_.record(Vector.empty, 0))
      else
        val rawContentWidth            = contentWidth.filter(_ > 0)
        val (viewW, viewH, vBar, hBar) =
          ScrollView.viewportLayout(area, contentHeight, rawContentWidth, showScrollbar, showHorizontalScrollbar)
        state.lastViewportHeight = viewH
        state.lastContentHeight = contentHeight
        state.lastViewportWidth = viewW
        state.lastContentWidth = rawContentWidth.getOrElse(viewW)
        val clampedY                   = math.max(0, math.min(state.offset, math.max(0, contentHeight - viewH)))
        if clampedY != state.offset then state.offset = clampedY
        val clampedX                   = math.max(0, math.min(state.offsetX, state.maxScrollX))
        if clampedX != state.offsetX then state.offsetX = clampedX
        val effectiveContentW          = rawContentWidth.fold(viewW)(w => math.max(viewW, w))
        if viewW <= 0 || viewH <= 0 then
          search.foreach(_.record(Vector.empty, 0))
          paintScrollbars(area, buffer, state, effectiveContentW, viewW, viewH, vBar, hBar)
        else
          val document  = Rect(0, 0, effectiveContentW, contentHeight)
          val offscreen = search.filter(_.isActive) match
            case Some(active) =>
              searchedOffscreen(
                active,
                state,
                viewW,
                viewH,
                effectiveContentW,
                rawContentWidth.exists(_ > viewW),
                document,
              )
            case None         =>
              search.foreach(_.record(Vector.empty, 0))
              windowedOffscreen(state, viewW, viewH, effectiveContentW, document)
          val window    = windowOf(state, viewW, viewH, effectiveContentW)
          buffer.blit(offscreen, area.position, window)
          paintScrollbars(area, buffer, state, effectiveContentW, viewW, viewH, vBar, hBar)

  private def paintScrollbars(
      area: Rect,
      buffer: Buffer,
      state: ScrollViewState,
      effectiveContentW: Int,
      viewW: Int,
      viewH: Int,
      vBar: Int,
      hBar: Int,
  ): Unit =
    if vBar == 1 && viewH > 0 then
      Scrollbar(contentHeight, state.offset, ScrollbarOptions(viewportLength = Some(viewH)))
        .render(Rect(area.x, area.y, area.width, viewH), buffer)
    if hBar == 1 && viewW > 0 then
      Scrollbar(
        effectiveContentW,
        state.offsetX,
        ScrollbarOptions(orientation = Direction.Horizontal, viewportLength = Some(viewW)),
      ).render(Rect(area.x, area.bottom - 1, viewW, 1), buffer)
    if vBar == 1 && hBar == 1 then buffer.set(area.right - 1, area.bottom - 1, Cell.Empty)

  /** Finds the matches (from the cache, or by painting the whole document once), records them and scrolls to the
    * current one, then highlights them in whichever buffer that path painted.
    */
  private def searchedOffscreen(
      active: SearchState,
      state: ScrollViewState,
      viewW: Int,
      viewH: Int,
      effectiveContentW: Int,
      scrollsX: Boolean,
      document: Rect,
  ): Buffer =
    val key              = (contentIdentity.getOrElse(content), effectiveContentW, contentHeight)
    val (found, painted) = active.cachedMatches(key) match
      case Some(cached) => (cached, None)
      case None         =>
        require(
          document.cellCount <= ScrollView.MaxSearchCells,
          s"ScrollView search area $document covers ${document.cellCount} cells, exceeding MaxSearchCells (${ScrollView.MaxSearchCells})",
        )
        val whole   = Buffer(document)
        content.render(document, whole)
        val matches = SearchHighlight.find(SearchHighlight.glyphsIn(whole, document), active.query)
        active.remember(key, matches)
        (matches, Some(whole))
    active.record(found, state.offset)
    active.takeReveal().foreach { hit =>
      state.reveal(hit.row, 1)
      if scrollsX then state.revealX(hit.column, hit.width)
    }
    // the window is taken only now, after the reveal may have moved the offset
    val offscreen        = painted.getOrElse(windowedOffscreen(state, viewW, viewH, effectiveContentW, document))
    SearchHighlight.paint(offscreen, offscreen.area, 0, 0, active, matchStyle, currentMatchStyle)
    offscreen

  /** Paints only the scrolled-to window, in the content's own coordinate space, with a one-column horizontal gutter on
    * each scrolled edge so wide graphemes straddling the window boundary land in the buffer and are blanked in their
    * own style by `Buffer.blit`.
    */
  private def windowedOffscreen(
      state: ScrollViewState,
      viewW: Int,
      viewH: Int,
      effectiveContentW: Int,
      document: Rect,
  ): Buffer =
    val padLeft  = if state.offsetX > 0 then 1 else 0
    val padRight = if state.offsetX.toLong + viewW.toLong < effectiveContentW.toLong then 1 else 0
    val bufX     = state.offsetX - padLeft
    val bufW     = math
      .max(0L, math.min(effectiveContentW.toLong - bufX.toLong, viewW.toLong + padLeft.toLong + padRight.toLong))
      .toInt
    val bufH     = math.max(0L, math.min(viewH.toLong, contentHeight.toLong - state.offset.toLong)).toInt
    val windowed = Buffer(Rect(bufX, state.offset, bufW, bufH))
    content.render(document, windowed)
    windowed

  private def windowOf(state: ScrollViewState, viewW: Int, viewH: Int, effectiveContentW: Int): Rect =
    Rect(
      state.offsetX,
      state.offset,
      math.min(viewW, effectiveContentW - state.offsetX),
      math.min(viewH, contentHeight - state.offset),
    )

object ScrollView:

  /** Maximum number of cells allocated for a full-document search scan to prevent heap exhaustion on extreme sizes. */
  val MaxSearchCells: Long = 4_000_000L

  /** Computes `(viewportWidth, viewportHeight, verticalBarWidth, horizontalBarHeight)` for `area`, resolving mutual
    * scrollbar overflow (adding one bar shrinks the opposite axis by one cell, which can tip that axis into overflow).
    */
  private[tui] def viewportLayout(
      area: Rect,
      contentHeight: Int,
      contentWidth: Option[Int],
      showScrollbar: Boolean,
      showHorizontalScrollbar: Boolean,
  ): (Int, Int, Int, Int) =
    val rawW = contentWidth.filter(_ > 0)
    var vBar = 0
    var hBar = 0
    var pass = 0
    while pass < 3 do
      val nextV = if showScrollbar && contentHeight > math.max(0, area.height - hBar) then 1 else 0
      val nextH = if showHorizontalScrollbar && rawW.exists(_ > math.max(0, area.width - vBar)) then 1 else 0
      if nextV == vBar && nextH == hBar then pass = 3
      else
        vBar = nextV
        hBar = nextH
        pass += 1
    (math.max(0, area.width - vBar), math.max(0, area.height - hBar), vBar, hBar)
