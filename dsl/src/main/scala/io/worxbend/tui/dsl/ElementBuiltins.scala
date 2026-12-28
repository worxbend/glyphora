package io.worxbend.tui.dsl

import io.worxbend.tui.core.{
  Color,
  KeyCode,
  KeyEvent,
  KeyModifiers,
  Line,
  Modifiers,
  MouseButton,
  MouseEventKind,
  Style,
  Text,
  Widget,
}
import io.worxbend.tui.widgets as w

// ---- the shared built-in vocabulary ----
//
// The small combinators every element reuses for its layout claim, its focus styling, and the framework key and
// mouse behavior it performs while focused. They own no state of their own — each closes over state the *element*
// (and therefore the app) owns — and they are called only from `builtinKeyHandler`/`builtinMouseHandler`, so they run
// on the render thread like every other part of a frame.

/** How far PageUp/PageDown move a scrollable, in rows. One place to change the page step for every scrollable: the
  * running app's `FrameworkKeys.pageStep`, which `TuiApp` installs around each key dispatch (10 outside a run).
  */
private def currentPageStep: Int = FrameworkKeys.current.value.pageStep

/** The divider bounds and keyboard step of every [[SplitPaneElement]]: the split is never driven past these, so neither
  * pane can be collapsed away entirely by a drag or by a held `[`/`]`.
  */
private val MinSplitPercent = 10
private val MaxSplitPercent = 90
private val SplitStep       = 5

private def clampSplit(percent: Int): Int = math.max(MinSplitPercent, math.min(MaxSplitPercent, percent))

/** A key table: the listed keys run their action and consume the event, anything else is declined.
  *
  * The alternative — a `match` ending in `case _ => false` — spells out the same fact once per node, and every one of
  * those matches had to remember to return `true` from each branch.
  */
private def keys(table: PartialFunction[KeyEvent, Unit]): BuiltinKeyHandler =
  event => table.lift(event).isDefined

/** `handler` for unmodified keys only. The navigation vocabularies (arrows, Home/End, Page keys) answer to the bare
  * key, so a focused list or viewport leaves Alt/Ctrl/Shift chords to bubble — to an app binding, or to spatial
  * navigation's Alt+arrow — instead of swallowing them as a plain move.
  */
private def unmodified(handler: BuiltinKeyHandler): BuiltinKeyHandler =
  event => event.modifiers.isEmpty && handler(event)

extension (handler: BuiltinKeyHandler)
  /** This handler's keys first, then `next`'s — how a node layers its own keys over a shared vocabulary. */
  private def orElse(next: BuiltinKeyHandler): BuiltinKeyHandler = event => handler(event) || next(event)

/** Focused interactive elements render with the focus style (the theme's, once the focus pass ran) layered over their
  * own, so the user can see where keystrokes go.
  *
  * The other interaction states layer here too, so every node that reads its style through this one helper shows them
  * without a line of its own: a disabled node draws in the disabled style and nothing else — it cannot be focused,
  * hovered or pressed in any way the user should see — and otherwise the focus cue goes on first, the hover cue over it
  * and the pressed cue over that, each only when the node asked for one and the state holds. Pressed wins over hover
  * because a press is the stronger, briefer signal.
  *
  * A theme component for the node's role ([[StateStyles]], stamped by the focus pass) slots into the same order: its
  * `base` goes *under* the node's own style, and each of its states that says something replaces the cue that state
  * would otherwise take — the theme's `focus`/`disabled` styles, or the node's `.hoverStyle`/`.pressedStyle`. An
  * explicit `.hoverStyle(...)` on the node still wins over the theme's hovered style, because it is the more specific
  * of the two.
  */
private def focusStyled(props: ElementProps): Style =
  val states = props.focusState.component
  val own    = states.base.patch(props.style)
  if props.isDisabled then own.patch(StateStyles.stated(states.disabled).getOrElse(props.focusState.disabledStyle))
  else
    val focused  =
      if props.focused then own.patch(StateStyles.stated(states.focused).getOrElse(props.focusStyle)) else own
    val hoverCue = props.hoverStyle.orElse(StateStyles.stated(states.hovered))
    val pressCue = props.pressedStyle.orElse(StateStyles.stated(states.pressed))
    val hovered  = hoverCue.filter(_ => props.hovered).fold(focused)(focused.patch)
    pressCue.filter(_ => props.pressed).fold(hovered)(hovered.patch)

/** The cursor of a picker-like node — the day a `datePicker` is on, a `timePicker`'s field, a `colorPicker`'s swatch, a
  * `confirmDialog`'s button: the theme's focus cue while the node is focused, and only an underline at rest. The cursor
  * stays findable on an unfocused picker, and moving focus onto it visibly changes it — the cue `pilot.a11yReport`
  * checks every focusable for.
  */
private def cursorCue(props: ElementProps): Style =
  if props.focused then props.focusStyle else Style.Default.underline

/** The node's own style with only its theme component's states layered on — no fallback to the theme's focus cue. For
  * the nodes whose focus cue is something other than a restyled body (a text field's caret, a list's selected row), so
  * a theme can still give them a resting, focused, hovered or disabled look of their own.
  */
private def componentStyled(props: ElementProps): Style =
  val states = props.focusState.component
  if states.isEmpty then props.style
  else
    val own = states.base.patch(props.style)
    if props.isDisabled then own.patch(states.disabled)
    else
      val focused = if props.focused then own.patch(states.focused) else own
      if props.hovered then focused.patch(states.hovered) else focused

/** The selected row's highlight in a "pick a row" collection: the theme's `"list.selected"` component when it has one —
  * merged over `"list"`, as every hierarchical lookup is — and the theme's focus cue otherwise, which is what these
  * collections always drew their selection in.
  */
private def selectedRowStyle(props: ElementProps): Style =
  val theme = props.focusState.theme
  if theme.components.contains(ListRole.Selected.styleName) then theme.style(ListRole.Selected.styleName)
  else props.focusStyle

/** A dialog's body: the factory's theme style with the theme's `"dialog"` component `base` layered over it, and the
  * node's own style over both.
  */
private def dialogBodyStyle(props: ElementProps, themed: Style): Style =
  themed.patch(props.focusState.component.base).patch(props.style)

/** A dialog's selected button: the theme's `"dialog.selected"` component when it has one — its `focused` style while
  * the dialog is focused and says one, its `base` otherwise — and `fallback` when the theme is silent.
  */
private def dialogSelectedStyle(props: ElementProps, fallback: => Style): Style =
  val theme = props.focusState.theme
  if !theme.components.contains(DialogRole.Selected.styleName) then fallback
  else
    val states = theme.component(DialogRole.Selected)
    if props.focused then StateStyles.stated(states.focused).getOrElse(states.base) else states.base

/** The two search highlights a searched node paints in: the theme's `"search.match"` / `"search.current"` components
  * when it has them, and otherwise the theme's `warning` and `error` colours turned into a highlight — the colour as
  * the background under black text (bold for the current match), or the role reversed when it carries no colour.
  */
private[dsl] final case class SearchStyles(matched: Style, current: Style)

private[dsl] object SearchStyles:

  def of(theme: Theme): SearchStyles =
    def highlight(role: Style): Style                         =
      role.fg.fold(role.reverse)(color => Style.Default.withFg(Color.Black).withBg(color))
    def named(role: ComponentRole, fallback: => Style): Style =
      if theme.components.contains(role.styleName) then theme.style(role.styleName) else fallback
    SearchStyles(
      named(SearchRole.Match, highlight(theme.warning)),
      named(SearchRole.Current, highlight(theme.error).bold),
    )

/** The theme colour a severity draws in — the mapping shared by the `notice`/`badge` factories and the toast stack,
  * which reverses it into a padded badge at its own call site.
  */
private[dsl] def noticeLevelStyle(level: w.NoticeLevel)(using theme: Theme): Style =
  level match
    case w.NoticeLevel.Success => theme.success
    case w.NoticeLevel.Info    => theme.accent
    case w.NoticeLevel.Warning => theme.warning
    case w.NoticeLevel.Error   => theme.error

/** A left-button press activates the control (focus already moved on the press).
  *
  * Only the left button. A right-click over a control has to fall through — the handler returns `false`, so the event
  * keeps bubbling — or an application could never put a context menu on a button: the button would fire first.
  */
private def clickActivates(activate: () => Unit): BuiltinMouseHandler =
  (event, _) =>
    if event.kind == MouseEventKind.Down && event.button == MouseButton.Left then
      activate()
      true
    else false

/** Wheel events scroll by one step. */
private def wheelScrolls(up: () => Unit, down: () => Unit): BuiltinMouseHandler =
  (event, _) =>
    event.kind match
      case MouseEventKind.ScrollUp   =>
        up()
        true
      case MouseEventKind.ScrollDown =>
        down()
        true
      case _                         => false

/** Space/Enter activates a two-state control. Only reached while the element is focused — [[EventRouter]] gates every
  * built-in key handler on that.
  */
private def toggleOnActivate(activate: () => Unit): BuiltinKeyHandler =
  // Shift is allowed the way typing allows it; a Ctrl or Alt chord keeps bubbling to whatever bound it
  keys { case event @ KeyEvent(KeyCode.Char(' ') | KeyCode.Enter, _) if isPlainTyping(event) => activate() }

/** The selection key vocabulary shared by every element with a moving highlight (lists, trees, menus, tables): Up/Down
  * move the selection one entry. `next`/`previous` do the moving on the caller-owned state. Anything else is left
  * unconsumed so an element can layer its own keys on top and fall through to this.
  */
private def selectionKeys(next: () => Unit, previous: () => Unit): BuiltinKeyHandler =
  unmodified: event =>
    event.code match
      case KeyCode.Down =>
        next()
        true
      case KeyCode.Up   =>
        previous()
        true
      case _            => false

/** The jump half of the selection vocabulary: Home and End go to the ends of the list, PageUp and PageDown move the
  * highlight [[currentPageStep]] entries at a time.
  *
  * It is a second combinator layered over [[selectionKeys]] with `.orElse` rather than four more thunks on that one,
  * because only the elements whose state addresses a row *by index* can answer these. The tree and menu nodes address a
  * row by the value it shows — a node path, a file path — and have no index to jump to, so they keep the Up/Down pair
  * on its own. Reusing [[currentPageStep]] keeps a list page and a scroll-viewport page the same size.
  */
private def selectionJumpKeys(first: () => Unit, last: () => Unit, by: Int => Unit): BuiltinKeyHandler =
  unmodified(keys {
    case KeyEvent(KeyCode.Home, _)     => first()
    case KeyEvent(KeyCode.End, _)      => last()
    case KeyEvent(KeyCode.PageDown, _) => by(currentPageStep)
    case KeyEvent(KeyCode.PageUp, _)   => by(-currentPageStep)
  })

/** The scrolling key vocabulary shared by every viewport-shaped element: Up/Down move one row, PageUp/PageDown move
  * [[currentPageStep]] rows. `up`/`down` are handed the row count to move and do the scrolling on the caller-owned
  * state; anything else is left unconsumed so it keeps bubbling.
  */
private def scrollKeys(up: Int => Unit, down: Int => Unit): BuiltinKeyHandler =
  unmodified: event =>
    event.code match
      case KeyCode.Up       =>
        up(1)
        true
      case KeyCode.Down     =>
        down(1)
        true
      case KeyCode.PageUp   =>
        up(currentPageStep)
        true
      case KeyCode.PageDown =>
        down(currentPageStep)
        true
      case _                => false

/** The jump half of the scrolling vocabulary: Home and End go to the top and bottom of the content.
  *
  * Layered over [[scrollKeys]] with `.orElse`, the same way [[selectionJumpKeys]] layers over [[selectionKeys]], so a
  * viewport that has no notion of its own bottom can keep the Up/Down/Page pair alone.
  */
private def scrollJumpKeys(first: () => Unit, last: () => Unit): BuiltinKeyHandler =
  unmodified(keys {
    case KeyEvent(KeyCode.Home, _) => first()
    case KeyEvent(KeyCode.End, _)  => last()
  })

/** The caret and erase key vocabulary shared by every single-line text field: Backspace/Delete erase either side of the
  * caret, Left/Right/Home/End move it. `state` is the caller-owned editing state the keys mutate; anything else is left
  * unconsumed, which is what lets a field layer its own `Char` handling on top and fall through to this.
  */
private def cursorKeys(state: w.TextInputState): BuiltinKeyHandler =
  unmodified: event =>
    event.code match
      case KeyCode.Backspace =>
        state.backspace()
        true
      case KeyCode.Delete    =>
        state.delete()
        true
      case KeyCode.Left      =>
        state.moveLeft()
        true
      case KeyCode.Right     =>
        state.moveRight()
        true
      case KeyCode.Home      =>
        state.moveHome()
        true
      case KeyCode.End       =>
        state.moveEnd()
        true
      case _                 => false

/** Whether the event is a plain printable keystroke: no modifiers, or Shift alone, which is how capital letters and
  * shifted symbols arrive. The guard every text field applies before inserting a typed character, so a modified chord
  * keeps bubbling to whatever bound it.
  */
private def isPlainTyping(event: KeyEvent): Boolean =
  event.modifiers.isEmpty || event.modifiers == KeyModifiers.Shift

/** The item `Enter` activates in an open drop-down or context menu: the highlighted one, or the first selectable item
  * when nothing is highlighted yet — `None` when that index is not a selectable item, which the menus read as "close
  * without choosing". Shared by `menuBar` and `contextMenu`, so the two can never disagree about what `Enter` picks.
  */
private def activatableItem(selected: Option[Int], items: Seq[w.MenuEntry]): Option[Int] =
  selected
    .orElse(Some(items.indexWhere(_.selectable)).filter(_ >= 0))
    .filter(i => items.lift(i).exists(_.selectable))

/** `index` clamped into `0 until count` (`count` positive). A selection held in a caller's signal can outlive the
  * option list it indexed — the list shrinks, or the caller writes a negative — and stepping from the stale value would
  * spend key presses on positions nothing draws, or write a negative index back.
  */
private def inRange(index: Int, count: Int): Int = math.max(0, math.min(index, count - 1))

/** Left/Right step from `index` (clamped into range first) through `size` positions, wrapping at both ends, reporting
  * each move to `moveTo`. `size` is by-name because it is derived from the element's current contents, and nothing is
  * consumed when there is nothing to step through — an empty option list or a tab bar with no pages leaves the arrows
  * free to bubble.
  */
private def stepsWrapping(size: => Int, index: Int, moveTo: Int => Unit): BuiltinKeyHandler =
  unmodified: event =>
    val count = size
    if count == 0 then false
    else
      val from = inRange(index, count)
      event.code match
        case KeyCode.Left  =>
          moveTo((from - 1 + count) % count)
          true
        case KeyCode.Right =>
          moveTo((from + 1) % count)
          true
        case _             => false

/** Whether `props` carries `Modifiers.Hidden` directly or through its theme component state. */
private def isHiddenStyled(props: ElementProps): Boolean =
  componentStyled(props).modifiers.hasAny(Modifiers.Hidden)

/** Formats a regular count and noun (`"1 row"`, `"3 rows"`). */
private def countWord(count: Int, singular: String): String =
  if count == 1 then s"1 $singular" else s"$count ${singular}s"

/** Formats a single-selection control's accessible name with clamped position (`"select Small, 1 of 3"`). */
private def indexedSelectionLabel(role: String, labels: Seq[String], selected: Int): String =
  if labels.isEmpty then s"$role, empty"
  else
    val index = inRange(selected, labels.size)
    s"$role ${labels(index)}, ${index + 1} of ${labels.size}"

private def visibleLineText(line: Line): String =
  if line.style.modifiers.hasAny(Modifiers.Hidden) then ""
  else line.spans.iterator.filterNot(_.style.modifiers.hasAny(Modifiers.Hidden)).map(_.content).mkString.trim

/** Plain, non-hidden text of a `ListView` item, flattened to one line for announcements. */
private def visibleItemText(item: String | Line | Text): String =
  item match
    case text: String => text
    case line: Line   => visibleLineText(line)
    case text: Text   =>
      if text.style.modifiers.hasAny(Modifiers.Hidden) then ""
      else text.lines.iterator.map(visibleLineText).filter(_.nonEmpty).mkString(" ")

/** Invisible frame-sized press-to-dismiss scrim placed behind floating menus and drop-downs.
  *
  * Marks itself `layoutOnly` so caret occlusion treats it as transparent and `passesWheelThrough` so scroll wheels
  * reach underlying scrollables; only a press is consumed to dismiss the overlay.
  */
private[dsl] trait ScrimElement extends Element:
  private[dsl] def onDismiss(): Unit
  private[dsl] override def layoutOnly: Boolean                              = true
  private[dsl] override def passesWheelThrough: Boolean                      = true
  def widget: Widget                                                         = (_, _) => ()
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] = Some { (event, _) =>
    event.kind match
      case MouseEventKind.Down =>
        onDismiss()
        true
      case _                   => false
  }
