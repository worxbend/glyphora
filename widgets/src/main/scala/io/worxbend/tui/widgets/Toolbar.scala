package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Measured, Rect, Style, VersionedState, Widget}

/** Caller-owned state of a toolbar's overflow menu: whether the popup listing the controls that did not fit is open.
  *
  * The [[Toolbar]] widget itself only draws the `»` marker; the DSL's `toolbar(state)(buttons*)` opens this popup when
  * the marker is clicked and floats the hidden controls in it.
  *
  * Render-thread-only. Every mutation raises `version` (see [[io.worxbend.tui.core.Versioned]]), so a write made
  * outside the event path is painted too, with no `Signal` write.
  */
final class ToolbarState extends VersionedState:

  private var openValue: Boolean = false

  /** Whether the overflow menu shows. */
  def open: Boolean = openValue

  /** Opens the overflow menu when it is closed and closes it when it is open. */
  def toggle(): Unit =
    openValue = !openValue
    touch()

  /** Closes the overflow menu. */
  def close(): Unit =
    openValue = false
    touch()

  /** The indices of the controls the toolbar left out the last time it was drawn — what the overflow menu lists. Empty
    * until the first draw, and whenever everything fit.
    */
  def hidden: Seq[Int] = hiddenValue

  private var hiddenValue: Seq[Int] = Seq.empty

  /** Records what the toolbar left out while drawing. An observation of the frame rather than a change to the state, so
    * it does not raise `version` — a redraw that records the same thing must not schedule another redraw.
    */
  private[tui] def recordHidden(indices: Seq[Int]): Unit = hiddenValue = indices

object Toolbar:

  /** The half-open range of drawn item indices. */
  final case class Window(start: Int, end: Int)

  /** An item index and its drawn rectangle in the caller's coordinate space. */
  final case class Placement(index: Int, rect: Rect)

/** A one-row strip of controls, drawn on the first row of its area — a toolbar, a segmented button group — laid left to
  * right at each item's natural width ([[io.worxbend.tui.core.Measured#widthAt Measured.widthAt]]; an item that cannot
  * say takes one column), `gap` blank columns apart, with `divider` drawn in the middle of every gap when given (`gap =
  * 0, divider = Some("│")` joins the items into one segmented control).
  *
  * When the items do not all fit, the strip shows the window of them that does and marks what is cut off: `»` in the
  * last column when items follow, `« ` at the start when items precede. The window starts at the first item, unless the
  * `focus` item would fall outside it — then it ends at the focus item, so the control the keyboard is on is always on
  * screen. [[window]] and [[placements]] replay the same arithmetic for a caller doing its own hit testing.
  *
  * Stateless and immutable; render-thread use only, like every widget.
  */
final case class Toolbar(
    items: Seq[Widget],
    focus: Option[Int] = None,
    gap: Int = 1,
    divider: Option[String] = None,
    style: Style = Style.Default,
    dividerStyle: Style = Style.Default.dim,
    overflowBefore: String = "« ",
    overflowAfter: String = "»",
) extends Widget
    with Measured:

  private val safeGap: Int      = math.max(0, gap)
  private val dividerWidth: Int = divider.fold(0)(CharWidth.of)

  /** Columns between two neighbours: the gap, or a gap either side of the divider. */
  private val between: Int = if divider.isDefined then 2 * safeGap + dividerWidth else safeGap

  private val beforeWidth: Int = CharWidth.of(overflowBefore)
  private val afterWidth: Int  = CharWidth.of(overflowAfter)

  /** Each item's natural width, measured once per call so a frame asks every child only once. */
  private def widths: IndexedSeq[Int] =
    items.iterator.map(item => LayoutItem.widthOf(item, 1).fold(1)(math.max(0, _))).toIndexedSeq

  override def widthAt(height: Int): Option[Int] =
    val _ = height
    Some(span(widths))

  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(1)

  /** The half-open range of items drawn at `width` columns. */
  def window(width: Int): Toolbar.Window = windowOf(widths, width)

  /** The items [[window]] leaves out at `width` columns, in order — those before the window, then those after it. */
  def hidden(width: Int): Seq[Int] =
    val Toolbar.Window(start, end) = window(width)
    (0 until start) ++ (end until items.size)

  /** Each drawn item with the rectangle it is drawn into, inside `area`. */
  def placements(area: Rect): Seq[Toolbar.Placement] =
    if area.isEmpty then Seq.empty
    else
      val sizes = widths
      placementsOf(area, sizes, windowOf(sizes, area.width))

  private def windowOf(sizes: IndexedSeq[Int], width: Int): Toolbar.Window =
    if span(sizes) <= width then Toolbar.Window(0, sizes.size)
    else
      val fromStart = fitForward(sizes, width - afterWidth)
      focus.filter(index => index >= fromStart && index < sizes.size) match
        case Some(index) => windowEndingAt(sizes, index, width)
        case None        => Toolbar.Window(0, math.max(1, fromStart).min(sizes.size))

  /** The widest window ending at the `index` item that fits `width` beside the overflow markers. */
  private def windowEndingAt(sizes: IndexedSeq[Int], index: Int, width: Int): Toolbar.Window =
    val end   = index + 1
    val room  = width - beforeWidth - (if end < sizes.size then afterWidth else 0)
    var start = index
    var used  = sizes(index).toLong
    while start > 0 && used + between + sizes(start - 1) <= room do
      used += between + sizes(start - 1)
      start -= 1
    Toolbar.Window(start, end)

  private def placementsOf(area: Rect, sizes: IndexedSeq[Int], window: Toolbar.Window): Seq[Toolbar.Placement] =
    val limit = area.right - (if window.end < sizes.size then afterWidth else 0)
    var x     = area.x + (if window.start > 0 then beforeWidth else 0)
    (window.start until window.end).map { index =>
      if index > window.start then x += between
      val placed = Rect(x, area.y, math.max(0, math.min(sizes(index), limit - x)), 1)
      x += sizes(index)
      Toolbar.Placement(index, placed)
    }

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      val sizes                      = widths
      val Toolbar.Window(start, end) = windowOf(sizes, area.width)
      val dividerAttr                = style.patch(dividerStyle)
      if start > 0 then buffer.setString(area.x, area.y, overflowBefore, dividerAttr, area.width)
      val limit                      = area.right - (if end < sizes.size then afterWidth else 0)
      var x                          = area.x + (if start > 0 then beforeWidth else 0)
      var index                      = start
      val it                         = items.iterator.drop(start)
      while index < end && it.hasNext do
        val item  = it.next()
        if index > start then
          x += between
          divider match
            case Some(glyph) =>
              val dividerX = x - safeGap - dividerWidth
              if dividerX >= area.x && dividerX < area.right then
                buffer.setString(dividerX, area.y, glyph, dividerAttr, area.right - dividerX)
            case None        => ()
        val size  = sizes(index)
        val width = math.max(0, math.min(size, limit - x))
        if width > 0 then item.render(Rect(x, area.y, width, 1), buffer)
        x += size
        index += 1
      if end < sizes.size then
        val markerX = math.max(area.x, area.right - afterWidth)
        buffer.setString(markerX, area.y, overflowAfter, dividerAttr, area.right - markerX)

  /** Columns `sizes` take laid out with the gaps between them. */
  private def span(sizes: Seq[Int]): Int = sizes.sum + between * math.max(0, sizes.size - 1)

  /** How many items from the first fit in `room` columns. */
  private def fitForward(sizes: IndexedSeq[Int], room: Int): Int =
    var end  = 0
    var used = -between.toLong
    while end < sizes.size && used + between + sizes(end) <= room do
      used += between + sizes(end)
      end += 1
    end
