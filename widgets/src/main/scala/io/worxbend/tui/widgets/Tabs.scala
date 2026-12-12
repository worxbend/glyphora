package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, CharWidth, Line, Measured, Rect, Style, Widget}

/** A single-row tab bar: titles separated by a divider, the selected title highlighted.
  *
  * Each title can be given its own left and right padding, and the padding belongs to the tab rather than to the
  * divider: `highlightStyle` covers it, so a reversed highlight paints a bar the full width of the padded tab instead
  * of hugging the glyphs of the title. That distinction is what separates `▏ Tab ▕` from `▏Tab▕` on screen, and it is
  * also why padding cannot be expressed by widening the divider — a divider is drawn between tabs, so the first and the
  * last tab would get none of it, and no part of it would ever be highlighted.
  *
  * `selected` is an index into `titles`. Any value outside that range — [[Tabs.NoSelection]] is the name for one —
  * highlights no tab at all, which is what a tab bar should look like before anything has been opened or while the
  * focus is somewhere else entirely. That is part of this widget's contract and is covered by its tests, rather than an
  * out-of-range index happening to match nothing.
  *
  * Both paddings are empty by default, which draws exactly what this widget drew before they existed: the default
  * `divider` carries its own blanks. For the padded look, set the divider to a bare `"│"` and both paddings to `" "` —
  * or call [[Tabs.padded]], which does that for you.
  */
final case class Tabs(
    titles: Seq[Line],
    selected: Int = 0,
    style: Style = Style.Default,
    highlightStyle: Style = Style.Default.reverse,
    divider: String = " │ ",
    paddingLeft: String = "",
    paddingRight: String = "",
) extends Widget
    with Measured:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty then
      val cursor = RowCursor(buffer, area.y, area.x, area.right)
      val it     = titles.iterator
      var index  = 0
      while it.hasNext do
        val title    = it.next()
        val tabStyle = if index == selected then style.patch(highlightStyle) else style
        cursor.write(paddingLeft, tabStyle)
        cursor.skip(LineRenderer.render(buffer, cursor.at, area.y, title, cursor.remaining, tabStyle))
        cursor.write(paddingRight, tabStyle)
        if it.hasNext then cursor.write(divider, style)
        index += 1

  /** The columns this bar needs to draw every tab in full: each title inside its padding, plus one divider between
    * neighbours. A tab bar is always one row and its width never depends on how many rows it is given, so `height` is
    * ignored.
    *
    * Answering this lets a `row(...)` size a tab bar from its own content instead of the caller hardcoding a constraint
    * that has to be edited every time a tab is renamed.
    */
  override def widthAt(height: Int): Option[Int] =
    val padding  = CharWidth.of(paddingLeft) + CharWidth.of(paddingRight)
    val dividers = math.max(0, titles.size - 1) * CharWidth.of(divider)
    Some(titles.map(title => title.width + padding).sum + dividers)

  /** A tab bar is always one row, whatever `width` it is given. */
  override def heightAt(width: Int): Option[Int] =
    val _ = width
    Some(1)

object Tabs:

  /** The `selected` value that highlights no tab.
    *
    * Any out-of-range index does the same thing; this one exists so a call site can say what it means. Writing
    * `Tabs(titles, Tabs.NoSelection)` states the intent, where `Tabs(titles, -1)` leaves the next reader working out
    * whether the `-1` is deliberate or a bug in whatever computed it.
    */
  val NoSelection: Int = -1

  /** The padded look: a bare `│` between tabs and one blank column inside each tab, so the highlight of the selected
    * tab covers a column either side of its title rather than stopping at the glyphs.
    */
  def padded(
      titles: Seq[Line],
      selected: Int = 0,
      style: Style = Style.Default,
      highlightStyle: Style = Style.Default.reverse,
  ): Tabs =
    Tabs(titles, selected, style, highlightStyle, divider = "│", paddingLeft = " ", paddingRight = " ")
