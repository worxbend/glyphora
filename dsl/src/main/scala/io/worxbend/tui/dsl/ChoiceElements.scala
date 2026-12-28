package io.worxbend.tui.dsl

import io.worxbend.tui.core.{
  Buffer,
  Color,
  KeyCode,
  KeyEvent,
  KeyModifiers,
  MouseButton,
  MouseEvent,
  MouseEventKind,
  Rect,
  Text,
  Versioned,
  Widget,
}
import io.worxbend.tui.terminal.PointerShape
import io.worxbend.tui.widgets as w

/** A labelled checkbox. Space/Enter (or a click) flips it while focused.
  *
  * The node holds the *value* the view read, not the signal behind it: the factory does the tracked read, so the view's
  * scope subscribes and any writer at all — a background load, another control — repaints the checkbox. `onChange`
  * carries the new value back to whoever owns the state.
  */
final case class CheckboxElement(
    label: String,
    checked: Boolean,
    onChange: Boolean => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = CheckboxElement
  override def debugName: String      = "checkbox"
  override def accessibleName: String = s"checkbox $label, ${if checked then "checked" else "unchecked"}"
  def widget: Widget                  = w.Checkbox(label, checked, focusStyled(props))
  private[dsl] def withProps(props: ElementProps): CheckboxElement           = copy(props = props)
  private[dsl] override def claim: SizeClaim                                 = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     =
    Some(toggleOnActivate(() => onChange(!checked)))
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some(clickActivates(() => onChange(!checked)))

/** A labelled on/off switch — a [[CheckboxElement]] in switch clothing, with the same Space/Enter/click activation. */
final case class ToggleElement(
    label: String,
    on: Boolean,
    onChange: Boolean => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = ToggleElement
  override def debugName: String                                 = "toggle"
  override def accessibleName: String                            = s"toggle $label, ${if on then "on" else "off"}"
  def widget: Widget                                             = w.Toggle(label, on, focusStyled(props))
  private[dsl] def withProps(props: ElementProps): ToggleElement = copy(props = props)
  private[dsl] override def claim: SizeClaim                     = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     =
    Some(toggleOnActivate(() => onChange(!on)))
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some(clickActivates(() => onChange(!on)))

/** A one-row option cycler. Left/Right step through `options` while focused (wrapping at both ends) and a click
  * advances one; the selection is an index into `options`, so it survives nothing but a stable option list.
  */
final case class SelectElement(
    options: Seq[String],
    selected: Int,
    onSelect: Int => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = SelectElement
  override def debugName: String      = "select"
  override def accessibleName: String = indexedSelectionLabel("select", options, selected)
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some(clickActivates(() => if options.nonEmpty then onSelect((inRange(selected, options.size) + 1) % options.size)))
  def widget: Widget = w.Select(options, selected, focusStyled(props))
  private[dsl] def withProps(props: ElementProps): SelectElement             = copy(props = props)
  private[dsl] override def claim: SizeClaim                                 = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     =
    Some(stepsWrapping(options.size, selected, onSelect))

/** A collapsed option chooser: one row showing the option in force, and, while open, the whole option list floating
  * beneath it as a bordered popup.
  *
  * The difference from [[SelectElement]] is what happens with a long list. `select` steps one option per keystroke and
  * never shows more than the current one, so choosing the thirtieth of forty options takes thirty keystrokes and the
  * user cannot see what they are choosing between. A dropdown shows the list.
  *
  * Keys while focused. Closed: Enter, Space or Down opens the list. Open: Up/Down move the highlight, Enter commits it
  * through `onSelect`, Escape closes without changing anything, and Tab closes it on its way to the next control. Note
  * that an open dropdown *consumes* Escape — an app that binds Escape globally will not see it while a list is showing,
  * which is the same bargain any modal makes and the reason the highlight is not the committed value.
  *
  * A click on the closed row opens the list; a click on an option commits it; a click anywhere else — the row itself
  * included — closes the list without committing, and is spent on that: the control under the pointer does not also
  * receive it, unless the dropdown is built with [[passThroughOutside]]. The wheel over the list moves the highlight.
  *
  * The list is drawn through the frame root, the way [[PortalElement]] draws, so the node claims one row whether the
  * list is open or not and nothing around it moves when it opens. The popup sits under the row when the frame has room
  * for it there and above the row when it does not, and is clipped to the frame — never to the panel or pane the row
  * sits in. Rendered outside a host, with no frame root to float through, the list paints in place under the row,
  * clipped only by the buffer.
  *
  * `floating` is the framework's slot: the focus pass hands back the decorated scrim and list nodes through it, so the
  * mouse router can find the list where it was painted. Application code never sets it.
  */
final case class DropdownElement(
    options: Seq[String],
    selected: Int,
    state: w.DropdownState,
    onSelect: Int => Unit,
    maxVisibleRows: Int = 8,
    props: ElementProps = ElementProps(focusable = true),
    floating: Seq[Element] = Seq.empty,
    outsidePassesThrough: Boolean = false,
) extends Element:
  type Self = DropdownElement

  /** Caps how many options the open popup shows at once; a longer list scrolls past it as the highlight moves. */
  def maxVisibleRows(rows: Int): DropdownElement = copy(maxVisibleRows = rows)

  /** This dropdown with a click outside its open list *not* spent on closing it: the list closes and the click goes on
    * to the control under the pointer, as if no list had been showing — for a toolbar of pickers where a click on the
    * next picker should open it at once. Esc, Tab and a click on the row itself still close the list as before.
    */
  def passThroughOutside: DropdownElement = copy(outsidePassesThrough = true)

  /** The caller-owned state this node paints, watched for writes made between frames. */
  override private[dsl] def watchedStates: Seq[Versioned] = Seq(state)
  override def debugName: String                          = "dropdown"
  override def accessibleName: String                     =
    if options.isEmpty then "dropdown, empty"
    else s"${indexedSelectionLabel("dropdown", options, selected)}, ${if state.open then "expanded" else "collapsed"}"

  private def dropdownWidget: w.Dropdown =
    w.Dropdown(options, selected, maxVisibleRows, focusStyled(props), props.focusStyle)

  /** While the list shows: the click-outside scrim and then the list, in paint order, so the list is painted last and
    * wins the pointer over the scrim. Both are children for event routing only — the node paints them itself, through
    * the portal queue, because where they go is only known at render time.
    */
  override def children: Seq[Element] =
    if floating.nonEmpty then floating
    else if state.open && options.nonEmpty then
      Seq(
        DropdownScrimElement(state, outsidePassesThrough),
        DropdownPopupElement(dropdownWidget, options, state, onSelect),
      )
    else Seq.empty

  def widget: Widget =
    val dropdown = dropdownWidget
    (area, buffer) =>
      if !area.isEmpty then
        dropdown.render(Rect(area.x, area.y, area.width, 1), buffer, state)
        children match
          case Seq(scrim, popup) if !props.inert => floatList(area, buffer, dropdown.popupHeight, scrim, popup)
          case _                                 => ()

  /** Places the list under the row, or above it when the frame has less room below than the list needs — whichever side
    * has more room when neither fits, clipped to that room — and hands scrim and list to the frame root.
    *
    * The arithmetic runs in screen space, because room is a property of the frame, and is converted back to this node's
    * own coordinates on the way out: [[PortalQueue.offer]] translates a *local* rectangle, and translation is a pure
    * offset, so the difference between the node's screen rectangle and its local one is the shift to undo.
    */
  private def floatList(area: Rect, buffer: Buffer, popupRows: Int, scrim: Element, popup: Element): Unit =
    val screen = FrameCoordinates.translate(area)
    // no frame root: there is nothing to run out of room against, so the list opens below as it always did
    val frame  = FrameCoordinates.frameBoundary.getOrElse(Rect(screen.x, screen.y, area.width, 1 + popupRows))
    val target = Popups.placeVertically(screen, frame, screen.x, area.width, popupRows)
    if !target.isEmpty && !FrameCoordinates.visible(Rect(area.x, area.y, area.width, 1)).isEmpty then
      floating.headOption.flatMap(DropdownScrimElement.unwrap).foreach(_.setRowScreen(screen))
      Popups.float(area, buffer, target, Seq(scrim -> frame), popup)

  private[dsl] def withProps(props: ElementProps): DropdownElement                = copy(props = props)
  private[dsl] override def withChildren(children: Seq[Element]): DropdownElement = copy(floating = children)

  /** One row, open or closed: the list floats over the frame, so the container above never makes room for it. */
  private[dsl] override def claim: SizeClaim = SizeClaim.OneRow

  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     = Some(handleKey)
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] = Some(handleMouse)

  private def handleKey(event: KeyEvent): Boolean =
    if !state.open then openingKey(event)
    else
      event match
        case KeyEvent(KeyCode.Enter | KeyCode.Char(' '), _) if isPlainTyping(event) =>
          state.highlighted.filter(options.indices.contains).foreach(onSelect)
          state.close()
          true
        case KeyEvent(KeyCode.Escape, _)                                            =>
          state.close()
          true
        case KeyEvent(KeyCode.Down, mods) if mods.isEmpty                           =>
          state.selectNext(options)
          true
        case KeyEvent(KeyCode.Up, mods) if mods.isEmpty                             =>
          state.selectPrevious(options)
          true
        // closed, and deliberately *not* consumed: focus traversal still happens, so the list never stays floating
        // over a control that has the keyboard
        case KeyEvent(KeyCode.Tab, _)                                               =>
          state.close()
          false
        case _                                                                      => false

  /** Anything else is left alone while closed, so Tab still reaches focus traversal and an app binding still sees its
    * own keys — a closed dropdown is a label, and should behave like one.
    */
  private def openingKey(event: KeyEvent): Boolean =
    event match
      case KeyEvent(KeyCode.Down, mods) if mods.isEmpty && options.nonEmpty                           =>
        state.openAt(selected)
        true
      case KeyEvent(KeyCode.Enter | KeyCode.Char(' '), _) if isPlainTyping(event) && options.nonEmpty =>
        state.openAt(selected)
        true
      case _                                                                                          => false

  /** The row's own mouse behaviour. A left press on the row toggles the list; when `passThroughOutside` is on, the
    * scrim's press observer closes the open list before this handler runs, so a left press that just dismissed it stays
    * closed rather than reopening at once.
    */
  private def handleMouse(event: MouseEvent, area: Rect): Boolean =
    val _ = area
    event.kind match
      case MouseEventKind.ScrollUp if state.open                   =>
        state.selectPrevious(options)
        true
      case MouseEventKind.ScrollDown if state.open                 =>
        state.selectNext(options)
        true
      case MouseEventKind.Down if event.button == MouseButton.Left =>
        val dismissedByScrim = floating.headOption.flatMap(DropdownScrimElement.unwrap).exists(_.takeRowLeftDismissal())
        if state.open then state.close()
        else if !dismissedByScrim && options.nonEmpty then state.openAt(selected)
        true
      case _                                                       => false

/** The floating option list of an open [[DropdownElement]]: the popup alone, drawn through the frame root at the
  * rectangle the dropdown chose for it, with the mouse behaviour that used to belong to the popup rows of the node — a
  * press on an option commits it and closes the list, the wheel moves the highlight. Not focusable: the keyboard stays
  * with the row.
  *
  * Built by the dropdown each frame it is open, never by application code; `w.Dropdown` is passed in so the list is
  * drawn with the row's own styles.
  */
private[dsl] final case class DropdownPopupElement(
    dropdown: w.Dropdown,
    options: Seq[String],
    state: w.DropdownState,
    onSelect: Int => Unit,
    props: ElementProps = ElementProps(),
) extends Element:
  type Self = DropdownPopupElement
  override def debugName: String = "dropdownPopup"
  def widget: Widget             = (area, buffer) => dropdown.renderPopup(area, buffer, state)
  private[dsl] def withProps(props: ElementProps): DropdownPopupElement      = copy(props = props)
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] = Some(handleMouse)

  /** Rows of the popup above its first option: the top border. */
  private val PopupHeaderRows = 1

  /** The popup's top and bottom border rows together — the rows of its area that hold no option. */
  private val PopupBorderRows = 2

  /** The border rows are consumed and commit nothing; a press on an option row commits the option that row shows, which
    * is the state's own arithmetic — `highlightAt` adds the list's scroll offset.
    */
  private def handleMouse(event: MouseEvent, area: Rect): Boolean =
    event.kind match
      case MouseEventKind.ScrollUp                                 =>
        state.selectPrevious(options)
        true
      case MouseEventKind.ScrollDown                               =>
        state.selectNext(options)
        true
      case MouseEventKind.Down if event.button == MouseButton.Left =>
        val row = event.position.y - area.y - PopupHeaderRows
        if row >= 0 && row < area.height - PopupBorderRows then
          state.highlightAt(row, options.size).foreach { index =>
            onSelect(index)
            state.close()
          }
        true
      case _                                                       => false

/** The invisible, frame-sized layer an open [[DropdownElement]] floats under its list: it paints nothing and exists so
  * that a press anywhere outside the list closes the list — and goes no further, the way a click outside a menu is
  * spent on dismissing it. Painted before the list, so the list wins the pointer on its own cells. Everything but a
  * press is declined, so the wheel still reaches whatever scrolls beneath. With `passThrough` the scrim is a
  * pass-through layer ([[Element.passesPointerThrough]]): it closes the list and the press goes on to what is beneath.
  */
private[dsl] final case class DropdownScrimElement(
    state: w.DropdownState,
    passThrough: Boolean = false,
    props: ElementProps = ElementProps(),
) extends ScrimElement:
  type Self = DropdownScrimElement
  private var rowScreen: Option[Rect]   = None
  private var dismissedRowLeft: Boolean = false

  private[dsl] def setRowScreen(rect: Rect): Unit =
    rowScreen = Some(rect)
    dismissedRowLeft = false

  private[dsl] def takeRowLeftDismissal(): Boolean =
    val hit = dismissedRowLeft
    dismissedRowLeft = false
    hit

  private[dsl] def onDismiss(): Unit                                         = state.close()
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] = Some { (event, _) =>
    event.kind match
      case MouseEventKind.Down =>
        val wasOpen = state.open
        onDismiss()
        dismissedRowLeft =
          wasOpen && passThrough && event.button == MouseButton.Left && rowScreen.exists(_.contains(event.position))
        true
      case _                   => false
  }
  override def debugName: String                                             = "dropdownScrim"
  private[dsl] override def passesPointerThrough: Boolean                    = passThrough
  private[dsl] def withProps(props: ElementProps): DropdownScrimElement      = copy(props = props)

private[dsl] object DropdownScrimElement:
  @annotation.tailrec
  def unwrap(element: Element): Option[DropdownScrimElement] =
    element match
      case scrim: DropdownScrimElement  => Some(scrim)
      case decorator: DecoratingElement => unwrap(decorator.inner)
      case _                            => None

/** Mutually exclusive options: Up/Down move the selection while focused, and a left click on an option's row selects
  * it. A right or middle press is left to bubble, so a `contextMenu` around the group still opens.
  */
final case class RadioGroupElement(
    options: Seq[String],
    selected: Int,
    onSelect: Int => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = RadioGroupElement
  override def debugName: String      = "radioGroup"
  override def accessibleName: String = indexedSelectionLabel("radio group", options, selected)
  def widget: Widget                  = w.RadioGroup(options, selected, props.style, focusStyled(props).bold)
  private[dsl] def withProps(props: ElementProps): RadioGroupElement         = copy(props = props)
  private[dsl] override def claim: SizeClaim                                 = SizeClaim.rows(math.max(1, options.size))
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     =
    if options.isEmpty then None
    else
      Some(
        unmodified(keys {
          case KeyEvent(KeyCode.Down, _) => onSelect(math.min(inRange(selected, options.size) + 1, options.size - 1))
          case KeyEvent(KeyCode.Up, _)   => onSelect(math.max(inRange(selected, options.size) - 1, 0))
        })
      )
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Option.when(options.nonEmpty)(selectClickedOption)

  /** The group draws one option per row from the top of its area, as many as fit. */
  private def selectClickedOption(event: MouseEvent, area: Rect): Boolean =
    val row = event.position.y - area.y
    val hit = event.kind == MouseEventKind.Down && event.button == MouseButton.Left &&
      row >= 0 && row < math.min(options.size, area.height)
    if hit then onSelect(row)
    hit

/** A value slider: Left/Right adjust by `range.step`, Home/End jump to the bounds, while focused.
  *
  * The bounds and the step arrive together as a [[io.worxbend.tui.widgets.SliderRange]]. That is what keeps the key
  * handler honest: it consumes Left/Right by construction, so a zero step would swallow both arrows and do nothing with
  * them, and a negative one would reverse them.
  */
final case class SliderElement(
    value: Int,
    onChange: Int => Unit,
    range: w.SliderRange = w.SliderRange.Percent,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = SliderElement
  override def debugName: String      = "slider"
  override def accessibleName: String = s"slider ${range.clamp(value.toLong)}, ${range.min} to ${range.max}"

  /** Columns the slider's chrome takes off the draggable track: the two end caps and the knob itself. An area no wider
    * than this has no room for a movable knob, so a drag there changes nothing.
    */
  private val SliderChromeWidth = 3

  /** How far in from the area's left edge the draggable track starts — one column, past the `├` end cap. */
  private val SliderTrackInset = 1

  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some { (event, area) =>
      event.kind match
        case MouseEventKind.Down | MouseEventKind.Drag if event.button == MouseButton.Left =>
          if area.width > SliderChromeWidth then
            val position = event.position.x.toLong - area.x.toLong - SliderTrackInset
            onChange(range.valueAt(position, area.width - SliderChromeWidth))
          true
        case _                                                                             => false
    }
  def widget: Widget = w.Slider(value, range, props.style, focusStyled(props).bold)
  private[dsl] def withProps(props: ElementProps): SliderElement             = copy(props = props)
  private[dsl] override def claim: SizeClaim                                 = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     =
    Some(
      unmodified(keys {
        case KeyEvent(KeyCode.Left, _)  => onChange(range.clamp(value.toLong - range.step.toLong))
        case KeyEvent(KeyCode.Right, _) => onChange(range.clamp(value.toLong + range.step.toLong))
        case KeyEvent(KeyCode.Home, _)  => onChange(range.min)
        case KeyEvent(KeyCode.End, _)   => onChange(range.max)
      })
    )

/** A page indicator: Left/Right change the page while focused. */
final case class PaginatorElement(
    current: Int,
    total: Int,
    onChange: Int => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = PaginatorElement
  override def debugName: String = "paginator"
  def widget: Widget             = w.Paginator(current, total, props.style, focusStyled(props).bold)
  private[dsl] def withProps(props: ElementProps): PaginatorElement      = copy(props = props)
  private[dsl] override def claim: SizeClaim                             = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    if total <= 0 then None
    else
      val clamped = inRange(current, total)
      Some(
        unmodified(keys {
          case KeyEvent(KeyCode.Left, _)  => onChange(math.max(0, clamped - 1))
          case KeyEvent(KeyCode.Right, _) => onChange(math.min(total - 1, clamped + 1))
        })
      )

/** A pressable button: Enter or Space triggers `action` while focused. */
final case class ButtonElement(
    label: String,
    action: () => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = ButtonElement
  override def debugName: String                                             = "button"
  override def accessibleName: String                                        = s"button $label"
  private[dsl] override def componentRole: Option[ComponentRole]             = Some(ButtonRole.Default)
  def widget: Widget                                                         = w.Button(label, focusStyled(props))
  override def pointerShape: Option[PointerShape]                            =
    props.pointerShape.orElse(Some(PointerShape.Pointer))
  private[dsl] def withProps(props: ElementProps): ButtonElement             = copy(props = props)
  private[dsl] override def claim: SizeClaim                                 = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler]     = Some(toggleOnActivate(action))
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] = Some(clickActivates(action))

/** A dialog that owns its keys: Left/Right (and Tab) move between the buttons, Space or Enter presses the selected one,
  * Esc cancels.
  *
  * [[Element.dialog]] draws the same picture and answers no keys at all — its own documentation calls it "a picture of
  * a dialog, not a controller". That left every application writing the same three things by hand for a "really quit?":
  * a selected-index signal, the Left/Right/Enter/Esc wiring, and the modal [[Screen]] to push it on. This node is the
  * controller half; [[Screen.confirm]] is the whole thing, selection state included.
  *
  * Selection is caller-owned, like every other control in this package: the node holds the index the view read and an
  * `onSelect` to carry a new one back. `onPress` is handed the index of the button that was pressed — button 0 is the
  * confirming one by convention, because that is the order the labels are given in.
  */
final case class ConfirmDialogElement(
    title: String,
    message: String,
    buttons: Seq[String],
    selected: Int,
    onSelect: Int => Unit,
    onPress: Int => Unit,
    onCancel: () => Unit,
    props: ElementProps = ElementProps(focusable = true),
    bodyStyle: Style = Style.Default,
) extends Element:
  type Self = ConfirmDialogElement
  override def debugName: String                                 = "confirmDialog"
  private[dsl] override def componentRole: Option[ComponentRole] = Some(DialogRole)

  /** The body in `bodyStyle` (the theme's `primary`, from the factory) with the theme's `"dialog"` component over it
    * and the node's own style over both; the selected button in `"dialog.selected"` or, when the theme has none, the
    * picker cursor cue.
    */
  private def dialogWidget: w.Dialog =
    val body = dialogBodyStyle(props, bodyStyle)
    w.Dialog(title, Text.raw(message), buttons, selected, body, dialogSelectedStyle(props, cursorCue(props)))

  def widget: Widget                                      = dialogWidget
  private[dsl] override def paintedRect(area: Rect): Rect = dialogWidget.boxIn(area)

  private[dsl] def withProps(props: ElementProps): ConfirmDialogElement = copy(props = props)

  /** Esc and Tab first, then Space/Enter to press, then Left/Right to move.
    *
    * The order is the layering rule the rest of this file follows: this node's own keys, then the shared vocabulary it
    * falls through to. Tab is bound here rather than left to the app's focus traversal because a modal dialog is
    * normally the only focusable on screen, where Tab would otherwise do nothing at all.
    */
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    val clamped = if buttons.isEmpty then 0 else inRange(selected, buttons.size)
    val base    = keys {
      case KeyEvent(KeyCode.Escape, _)                                                        => onCancel()
      case KeyEvent(KeyCode.Tab, mods) if buttons.nonEmpty && mods.hasAny(KeyModifiers.Shift) =>
        onSelect(previousIndex(clamped))
      case KeyEvent(KeyCode.Tab, _) if buttons.nonEmpty                                       =>
        onSelect(nextIndex(clamped))
    }
    val handler =
      if buttons.isEmpty then base
      else
        base
          .orElse(toggleOnActivate(() => onPress(clamped)))
          .orElse(stepsWrapping(buttons.size, clamped, onSelect))
    Some(handler)

  /** Only a press on a painted button activates it. Borders, messages and the surrounding page are not buttons. */
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some { (event, area) =>
      if event.kind != MouseEventKind.Down || event.button != MouseButton.Left then false
      else
        dialogWidget.buttonAt(event.position, area).exists { index =>
          onSelect(index)
          onPress(index)
          true
        }
    }

  private def nextIndex(clamped: Int): Int = (clamped + 1) % buttons.size

  /** The button before `clamped`, wrapping from the first to the last — where Shift+Tab goes. */
  private def previousIndex(clamped: Int): Int = (clamped - 1 + buttons.size) % buttons.size

/** The picture [[Element.dialog]] draws: a centered box with a title, a message and a row of buttons, `selected`
  * highlighted. No keys and no callbacks — see [[ConfirmDialogElement]] for the controller.
  *
  * Styled through the theme's `"dialog"` component role ([[DialogRole]]): its `base` is layered over `bodyStyle` (the
  * theme's `primary`, from the factory) and the node's own style over both; the selected button takes
  * `"dialog.selected"`, or `selectedStyle` (the theme's `focus`) when the theme has no such component. Built on the
  * render thread like every node; the value is immutable.
  */
final case class DialogElement(
    title: String,
    message: String,
    buttons: Seq[String],
    selected: Int,
    bodyStyle: Style,
    selectedStyle: Style,
    props: ElementProps = ElementProps(),
) extends Element:
  type Self = DialogElement
  override def debugName: String                                 = "dialog"
  private[dsl] override def componentRole: Option[ComponentRole] = Some(DialogRole)

  private def dialogWidget: w.Dialog =
    w.Dialog(
      title,
      Text.raw(message),
      buttons,
      selected,
      dialogBodyStyle(props, bodyStyle),
      dialogSelectedStyle(props, selectedStyle),
    )

  def widget: Widget                                      = dialogWidget
  private[dsl] override def paintedRect(area: Rect): Rect = dialogWidget.boxIn(area)

  private[dsl] def withProps(props: ElementProps): DialogElement = copy(props = props)

/** An interactive month grid over a caller-owned [[io.worxbend.tui.widgets.DatePickerState w.DatePickerState]]. While
  * focused, Left/Right move the cursor a day and Up/Down a week — across month and year ends, so the grid follows —
  * PageUp/PageDown move it a month, `t` jumps to today, and Enter or Space chooses the cursor's date and hands it to
  * `onSelect`; a click on a day chooses that day. The cursor wears the focus style; the chosen date, once the cursor
  * leaves it, is underlined. Days outside the state's `min`/`max` are dimmed, and neither the keys nor a click can
  * reach them.
  */
final case class DatePickerElement(
    state: w.DatePickerState,
    onSelect: java.time.LocalDate => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = DatePickerElement

  /** The caller-owned state this node paints, watched for writes made between frames. */
  override private[dsl] def watchedStates: Seq[Versioned]            = Seq(state)
  override def debugName: String                                     = "datePicker"
  override def accessibleName: String                                =
    state.selected match
      case Some(chosen) => s"date picker $chosen"
      case None         => s"date picker ${state.cursor}, none selected"
  def widget: Widget                                                 =
    val picker = w.DatePicker(w.CalendarOptions(style = props.style, highlightStyle = cursorCue(props)))
    (area, buffer) => picker.render(area, buffer, state)
  private[dsl] def withProps(props: ElementProps): DatePickerElement = copy(props = props)
  private[dsl] override def claim: SizeClaim                         = SizeClaim.box(DatePickerWidth, DatePickerHeight)
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    Some(
      unmodified(keys {
        case KeyEvent(KeyCode.Left, _)      => state.moveDays(-1)
        case KeyEvent(KeyCode.Right, _)     => state.moveDays(1)
        case KeyEvent(KeyCode.Up, _)        => state.moveDays(-DaysPerWeek)
        case KeyEvent(KeyCode.Down, _)      => state.moveDays(DaysPerWeek)
        case KeyEvent(KeyCode.PageUp, _)    => state.moveMonths(-1)
        case KeyEvent(KeyCode.PageDown, _)  => state.moveMonths(1)
        case KeyEvent(KeyCode.Char('t'), _) => state.goToToday()
      }).orElse(keys {
        case event @ KeyEvent(KeyCode.Enter | KeyCode.Char(' '), _) if isPlainTyping(event) =>
          state.select()
          onSelect(state.cursor)
      })
    )

  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some { (event, area) =>
      val hit = w.DatePicker().dateAt(area, event.position.x, event.position.y, state)
      (event.kind, hit) match
        case (MouseEventKind.Down, Some(date)) if event.button == MouseButton.Left =>
          state.cursor = date
          state.select()
          onSelect(date)
          true
        case _                                                                     => false
    }

  /** The grid a [[io.worxbend.tui.widgets.Calendar Calendar]] draws with both headers: seven two-column days with
    * one-column gaps, and a title row, a weekday row and up to six weeks.
    */
  private val DatePickerWidth  = 20
  private val DatePickerHeight = 8
  private val DaysPerWeek      = 7

/** A one-row `hh:mm:ss` field over a caller-owned [[io.worxbend.tui.widgets.TimePickerState w.TimePickerState]]. While
  * focused, Left/Right move between the hour, minute and second fields and Up/Down step the time by the focused field's
  * unit, wrapping past midnight — one minute up from `23:59` is `00:00`. Digits type into the focused field: two make
  * its value (clamped to the field's maximum) and move focus on, so `0930` sets `09:30`. The focused field wears the
  * focus style.
  */
final case class TimePickerElement(
    state: w.TimePickerState,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = TimePickerElement

  /** The caller-owned state this node paints, watched for writes made between frames. */
  override private[dsl] def watchedStates: Seq[Versioned]                = Seq(state)
  override def debugName: String                                         = "timePicker"
  override def accessibleName: String                                    =
    val h                   = state.time.getHour
    val m                   = state.time.getMinute
    val s                   = state.time.getSecond
    def pad(n: Int): String = if n < 10 then s"0$n" else n.toString
    val formatted           = if state.withSeconds then s"${pad(h)}:${pad(m)}:${pad(s)}" else s"${pad(h)}:${pad(m)}"
    val field               = state.field match
      case w.TimeField.Hour   => "hour"
      case w.TimeField.Minute => "minute"
      case w.TimeField.Second => "second"
    s"time picker $formatted, $field"
  private def picker: w.TimePicker                                       = w.TimePicker(props.style, cursorCue(props))
  def widget: Widget                                                     =
    val current = picker
    (area, buffer) => current.render(area, buffer, state)
  private[dsl] def withProps(props: ElementProps): TimePickerElement     = copy(props = props)
  private[dsl] override def claim: SizeClaim                             = SizeClaim.box(picker.widthFor(state), 1)
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    Some(
      unmodified(keys {
        case KeyEvent(KeyCode.Left, _)                                        => state.previousField()
        case KeyEvent(KeyCode.Right, _)                                       => state.nextField()
        case KeyEvent(KeyCode.Up, _)                                          => state.increment()
        case KeyEvent(KeyCode.Down, _)                                        => state.decrement()
        case KeyEvent(KeyCode.Char(digit), _) if digit >= '0' && digit <= '9' => state.typeDigit(digit - '0')
      })
    )

/** A two-thumb range slider over a caller-owned [[io.worxbend.tui.widgets.RangeSliderState w.RangeSliderState]]. While
  * focused, Left/Right move the thumb that has the keyboard by `state.range.step` and Home/End send it to its limit; a
  * thumb stops at the other one (and at the state's minimum gap), so the two never cross. Tab hands the keyboard from
  * the lower thumb to the upper one and Shift+Tab back; from the upper thumb Tab is left unconsumed, so focus moves on
  * to the next control as usual and a user is never trapped inside the slider. A press or drag on the track moves
  * whichever thumb is nearer. `onChange` hears the pair after every move.
  */
final case class RangeSliderElement(
    state: w.RangeSliderState,
    onChange: (Int, Int) => Unit,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = RangeSliderElement

  /** The caller-owned state this node paints, watched for writes made between frames. */
  override private[dsl] def watchedStates: Seq[Versioned]                = Seq(state)
  override def debugName: String                                         = "rangeSlider"
  override def accessibleName: String                                    =
    val thumb = state.thumb match
      case w.RangeThumb.Low  => "low thumb"
      case w.RangeThumb.High => "high thumb"
    s"range slider ${state.low} to ${state.high}, $thumb"
  def widget: Widget                                                     =
    val slider = w.RangeSlider(props.style, props.style.bold, props.style.bold, focusStyled(props).bold)
    (area, buffer) => slider.render(area, buffer, state)
  private[dsl] def withProps(props: ElementProps): RangeSliderElement    = copy(props = props)
  private[dsl] override def claim: SizeClaim                             = SizeClaim.OneRow
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    Some(thumbHandoff.orElse(unmodified(thumbMoves)))

  /** Tab and Shift+Tab pass the keyboard between the thumbs, and decline at the ends so focus traversal moves on. */
  private def thumbHandoff: BuiltinKeyHandler = event =>
    event.code match
      case KeyCode.Tab if event.modifiers.hasAny(KeyModifiers.Shift) => state.focusPrevious()
      case KeyCode.Tab                                               => state.focusNext()
      case _                                                         => false

  private def thumbMoves: BuiltinKeyHandler                                  = keys {
    case KeyEvent(KeyCode.Left, _)  => val _ = changed(state.step(-1))
    case KeyEvent(KeyCode.Right, _) => val _ = changed(state.step(1))
    case KeyEvent(KeyCode.Home, _)  => val _ = changed(state.toMin())
    case KeyEvent(KeyCode.End, _)   => val _ = changed(state.toMax())
  }
  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some { (event, area) =>
      event.kind match
        case MouseEventKind.Down | MouseEventKind.Drag
            if event.button == MouseButton.Left && area.width > ChromeWidth =>
          val value = state.range.valueAt(event.position.x.toLong - area.x.toLong - 1, area.width - ChromeWidth)
          if event.kind == MouseEventKind.Down then
            val nearerHigh = math.abs(value.toLong - state.high) < math.abs(value.toLong - state.low)
            if nearerHigh then state.focusNext() else state.focusPrevious()
          changed(state.moveTo(value.toLong))
        case _ => false
    }

  private def changed(move: => Unit): Boolean =
    move
    onChange(state.low, state.high)
    true

  /** Columns the end caps and one thumb take off the draggable track. */
  private val ChromeWidth = 3

/** A 256-colour palette grid over a caller-owned [[io.worxbend.tui.widgets.ColorPickerState w.ColorPickerState]]. While
  * focused, the arrows move the cursor swatch and Enter or Space chooses it, recording it in `state.chosen` and handing
  * the `Color.Indexed` to `onSelect`. A click on a swatch moves the cursor there and chooses it. Claims the 36×17 box
  * the grid and its caption measure.
  *
  * In [[io.worxbend.tui.widgets.ColorPickerMode.Rgb ColorPickerMode.Rgb]] the R/G/B fields beside the grid take part
  * too: Tab moves the keyboard from the grid through red, green and blue and Shift+Tab back — from the blue field Tab
  * (and from the grid Shift+Tab) is left unconsumed, so focus moves on and nobody is trapped. On a field, digits type,
  * Backspace deletes, Up/Down step the value, and Enter chooses the fields' `Color.Rgb` — only while all three are in
  * `0..255`. A click on a swatch chooses its RGB value; a click on a field gives it the keyboard.
  */
final case class ColorPickerElement(
    state: w.ColorPickerState,
    onSelect: Color => Unit,
    mode: w.ColorPickerMode = w.ColorPickerMode.Palette,
    props: ElementProps = ElementProps(focusable = true),
) extends Element:
  type Self = ColorPickerElement

  /** The caller-owned state this node paints, watched for writes made between frames. */
  override private[dsl] def watchedStates: Seq[Versioned]                = Seq(state)
  override def debugName: String                                         = "colorPicker"
  override def accessibleName: String                                    =
    val chosen = state.chosen match
      case Some(Color.Rgb(r, g, b)) => s"rgb($r, $g, $b)"
      case Some(Color.Indexed(i))   => s"index $i"
      case Some(other)              => other.toString.toLowerCase(java.util.Locale.ROOT)
      case None                     => s"index ${state.index}"
    mode match
      case w.ColorPickerMode.Palette => s"color picker, $chosen"
      case w.ColorPickerMode.Rgb     =>
        state.field match
          case w.ColorPickerField.Grid             => s"color picker, $chosen, rgb mode"
          case w.ColorPickerField.Channel(channel) =>
            s"color picker, $chosen, ${channel.toString.toLowerCase(java.util.Locale.ROOT)}"
  private def picker: w.ColorPicker                                      =
    val cue = cursorCue(props)
    w.ColorPicker(mode = mode, style = props.style, markerStyle = Style.Default.bold.patch(cue), highlightStyle = cue)
  def widget: Widget                                                     =
    val current = picker
    (area, buffer) => current.render(area, buffer, state)
  private[dsl] def withProps(props: ElementProps): ColorPickerElement    = copy(props = props)
  private[dsl] override def claim: SizeClaim                             =
    (picker.widthAt(0), picker.heightAt(0)) match
      case (Some(width), Some(height)) => SizeClaim.box(width, height)
      case _                           => SizeClaim.Fill
  private[dsl] override def builtinKeyHandler: Option[BuiltinKeyHandler] =
    Some { event =>
      val shifted = event.modifiers.hasAny(KeyModifiers.Shift)
      (mode, state.field, event.code) match
        case (w.ColorPickerMode.Rgb, _, KeyCode.Tab) if shifted => state.focusPreviousField()
        case (w.ColorPickerMode.Rgb, _, KeyCode.Tab)            => state.focusNextField()
        case (_, w.ColorPickerField.Grid, code)                 => event.modifiers.isEmpty && gridKey(code)
        case (_, w.ColorPickerField.Channel(_), code)           => event.modifiers.isEmpty && fieldKey(code)
    }

  private def gridKey(code: KeyCode): Boolean = code match
    case KeyCode.Left                      => consumed(state.moveLeft())
    case KeyCode.Right                     => consumed(state.moveRight())
    case KeyCode.Up                        => consumed(state.moveUp())
    case KeyCode.Down                      => consumed(state.moveDown())
    case KeyCode.Enter | KeyCode.Char(' ') =>
      mode match
        case w.ColorPickerMode.Palette => consumed(onSelect(state.choose()))
        case w.ColorPickerMode.Rgb     => consumed(chooseRgb())
    case _                                 => false

  private def fieldKey(code: KeyCode): Boolean = code match
    case KeyCode.Char(digit) if digit >= '0' && digit <= '9' => consumed(state.typeDigit(digit - '0'))
    case KeyCode.Backspace                                   => consumed(state.deleteDigit())
    case KeyCode.Up                                          => consumed(state.stepChannel(1))
    case KeyCode.Down                                        => consumed(state.stepChannel(-1))
    case KeyCode.Enter                                       => consumed(chooseRgb())
    case _                                                   => false

  private def chooseRgb(): Unit = state.chooseRgb().foreach(onSelect)

  private def consumed(action: => Unit): Boolean =
    action
    true

  private[dsl] override def builtinMouseHandler: Option[BuiltinMouseHandler] =
    Some { (event, area) =>
      val row    = event.position.y - area.y
      val column = (event.position.x - area.x) / 2
      val hit    = w.ColorPicker.Grid.lift(row).flatMap(_.lift(column)).filter(_ => event.position.x >= area.x)
      (event.kind, hit, picker.channelAt(area, event.position.x, event.position.y)) match
        case (MouseEventKind.Down, Some(index), _) if event.button == MouseButton.Left      =>
          state.moveTo(index)
          mode match
            case w.ColorPickerMode.Palette => onSelect(state.choose())
            case w.ColorPickerMode.Rgb     => chooseRgb()
          true
        case (MouseEventKind.Down, None, Some(channel)) if event.button == MouseButton.Left =>
          state.focusField(w.ColorPickerField.Channel(channel))
          true
        case _                                                                              => false
    }
