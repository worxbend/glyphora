package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Position, Rect}
import io.worxbend.tui.widgets as w

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

/** Input a node must leave alone so it keeps bubbling: a right or middle press (to a `contextMenu`, say) and an
  * Alt/Ctrl-modified navigation key (to spatial navigation's Alt+arrow, or an app binding). Each test hands the event
  * straight to the node's built-in handler and asserts it is declined and changed nothing.
  */
final class SecondaryInputSpec extends AnyFunSuite:

  private given Theme = Theme.Dark

  private val area: Rect = Rect(0, 0, 20, 10)

  private def press(x: Int, y: Int, button: MouseButton): MouseEvent =
    MouseEvent(Position(x, y), MouseEventKind.Down, KeyModifiers.None, button)

  private def declinesMouse(element: Element, event: MouseEvent): Boolean =
    element.builtinMouseHandler.exists(handle => !handle(event, area))

  private def declinesKey(element: Element, event: KeyEvent): Boolean =
    element.builtinKeyHandler.exists(handle => !handle(event))

  private def declinesCaptureKey(element: Element, event: KeyEvent): Boolean =
    element.captureKeyHandler.exists(handle => !handle(event))

  test("a right press on a closed dropdown leaves it closed and unconsumed"):
    val state = w.DropdownState()
    assert(declinesMouse(DropdownElement(Seq("a", "b"), 0, state, _ => ()), press(1, 0, MouseButton.Right)))
    assert(!state.open)

  test("a right press on an open dropdown's option commits nothing"):
    val state  = w.DropdownState()
    state.openAt(0)
    val chosen = mutable.ListBuffer.empty[Int]
    val popup  = DropdownPopupElement(w.Dropdown(Seq("a", "b", "c"), 0), Seq("a", "b", "c"), state, chosen += _)
    assert(declinesMouse(popup, press(1, 2, MouseButton.Right)))
    assert(chosen.isEmpty)
    assert(state.open)

  test("a right press on a colorPicker swatch neither moves nor chooses"):
    val state  = w.ColorPickerState()
    val chosen = mutable.ListBuffer.empty[Color]
    assert(declinesMouse(ColorPickerElement(state, chosen += _), press(2, 1, MouseButton.Right)))
    assert(chosen.isEmpty)
    assert(state.index == 0)

  test("a right press on an inspect row neither selects nor folds it"):
    val state = w.InspectState()
    assert(declinesMouse(inspect(List(1, 2, 3), state), press(0, 0, MouseButton.Right)))
    assert(state.selected.isEmpty)

  test("a right press on a lazyList row leaves the selection alone"):
    val state = w.LazyListState()
    assert(declinesMouse(lazyList(5, 1, state)(_ => text("row")), press(0, 1, MouseButton.Middle)))
    assert(state.selected.isEmpty)

  test("Alt+Down on a radioGroup is unconsumed and selects nothing"):
    val chosen = mutable.ListBuffer.empty[Int]
    assert(declinesKey(RadioGroupElement(Seq("a", "b", "c"), 0, chosen += _), Key.Down.alt))
    assert(chosen.isEmpty)

  test("Ctrl+Right on a slider or paginator is unconsumed"):
    val changes = mutable.ListBuffer.empty[Int]
    assert(declinesKey(SliderElement(50, changes += _), Key.Right.ctrl))
    assert(declinesKey(PaginatorElement(0, 3, changes += _), Key.Right.ctrl))
    assert(changes.isEmpty)

  test("Alt+arrows on a datePicker or timePicker leave the value alone"):
    val date = w.DatePickerState(java.time.LocalDate.of(2026, 1, 15))
    val time = w.TimePickerState(java.time.LocalTime.of(9, 30))
    assert(declinesKey(DatePickerElement(date, _ => ()), Key.Down.alt))
    assert(declinesKey(TimePickerElement(time), Key.Up.alt))
    assert(date.cursor == java.time.LocalDate.of(2026, 1, 15))
    assert(time.time == java.time.LocalTime.of(9, 30))

  test("Alt+Down on an open dropdown leaves the highlight where it was"):
    val state = w.DropdownState()
    state.openAt(0)
    assert(declinesKey(DropdownElement(Seq("a", "b"), 0, state, _ => ()), Key.Down.alt))
    assert(state.highlighted.contains(0))

  test("Alt+Down or Ctrl+Enter on a closed dropdown leaves it closed and unconsumed"):
    val state = w.DropdownState()
    val node  = DropdownElement(Seq("a", "b"), 0, state, _ => ())
    assert(declinesKey(node, Key.Down.alt))
    assert(declinesKey(node, Key.Enter.ctrl))
    assert(!state.open)

  test("Ctrl+Enter on an open dropdown commits nothing and leaves it open"):
    val state  = w.DropdownState()
    state.openAt(1)
    val chosen = mutable.ListBuffer.empty[Int]
    assert(declinesKey(DropdownElement(Seq("a", "b"), 0, state, chosen += _), Key.Enter.ctrl))
    assert(chosen.isEmpty)
    assert(state.open)

  test("Alt+Left or Ctrl+End on a rangeSlider leaves both thumbs where they were"):
    val state   = w.RangeSliderState(w.SliderRange.Percent, 40, 60)
    val changes = mutable.ListBuffer.empty[(Int, Int)]
    val node    = RangeSliderElement(state, (low, high) => changes += ((low, high)))
    assert(declinesKey(node, Key.Left.alt))
    assert(declinesKey(node, Key.End.ctrl))
    assert(changes.isEmpty)
    assert((state.low, state.high) == (40, 60))

  test("Alt+Right or Ctrl+Enter on a colorPicker grid neither moves nor chooses"):
    val state  = w.ColorPickerState()
    val chosen = mutable.ListBuffer.empty[Color]
    val node   = ColorPickerElement(state, chosen += _)
    assert(declinesKey(node, Key.Right.alt))
    assert(declinesKey(node, Key.Enter.ctrl))
    assert(chosen.isEmpty)
    assert(state.index == 0)

  test("Ctrl+End on a scrolled-back logConsole is unconsumed and leaves it detached"):
    val state = LogConsoleState()
    state.scrollUp(3)
    assert(declinesKey(logConsole(io.worxbend.tui.runtime.LogRing(10), state), Key.End.ctrl))
    assert(!state.following)

  test("Alt+n on a diffView is unconsumed and moves to no hunk"):
    val patch = Patch.parse("--- a/x\n+++ b/x\n@@ -1 +1 @@\n-a\n+b\n").toOption.get
    val state = DiffViewState()
    assert(declinesKey(diffView(patch, state), Key.char('n').alt))
    assert(declinesKey(diffView(patch, state), Key.char(']').ctrl))
    assert(state.currentHunk.isEmpty)

  test("Alt+Down on a hexViewer, inspect, lazyList or treeTable is unconsumed"):
    val hex   = w.HexViewerState()
    val tree  = w.TreeState()
    val table = w.TreeTable[Seq[Int]](Seq(w.TreeNode("a", Seq(w.TreeNode("b")))), Seq("name"), _ => Seq("x"), Seq())
    assert(declinesKey(hexViewer(IndexedSeq.fill(64)(0.toByte), hex), Key.Down.alt))
    assert(declinesKey(inspect(List(1, 2, 3), w.InspectState()), Key.Down.alt))
    assert(declinesKey(lazyList(5, 1, w.LazyListState())(_ => text("row")), Key.End.alt))
    assert(declinesKey(treeTable(table, tree), Key.Right.alt))
    assert(hex.selected.isEmpty)

  test("Ctrl+Enter on a tree or treeTable is unconsumed and toggles nothing"):
    val nodes = Seq(w.TreeNode("a", Seq(w.TreeNode("b"))))
    val tree  = w.TreeState()
    tree.selectNext(nodes)
    val rows  = w.TreeState()
    rows.selectNext(nodes)
    val table = w.TreeTable[Seq[Int]](nodes, Seq("name"), _ => Seq("x"), Seq())
    assert(declinesKey(TreeElement(nodes, tree), Key.Enter.ctrl))
    assert(declinesKey(treeTable(table, rows), Key.Enter.alt))
    assert(tree.expanded.isEmpty)
    assert(rows.expanded.isEmpty)

  test("Ctrl+Enter or Ctrl+Space on a menu fires no item"):
    val chosen = mutable.ListBuffer.empty[Int]
    val node   = MenuElement(Seq(MenuEntry.Item("Open")), w.MenuState(Some(0)), chosen += _)
    assert(declinesKey(node, Key.Enter.ctrl))
    assert(declinesKey(node, Key.char(' ').ctrl))
    assert(chosen.isEmpty)

  test("Ctrl+Space on a selectionList toggles no row"):
    val toggled = mutable.ListBuffer.empty[Int]
    val state   = w.ListState(Some(0))
    assert(declinesKey(SelectionListElement(Seq("a", "b"), Set.empty, toggled += _, state), Key.char(' ').ctrl))
    assert(toggled.isEmpty)

  test("Alt+Enter on a directoryTree is unconsumed"):
    val state = w.DirectoryTreeState(java.nio.file.Path.of("/nonexistent-glyphora-root"))
    assert(declinesKey(DirectoryTreeElement(state), Key.Enter.alt))

  test("Ctrl+Enter or Ctrl+Space on a datePicker commits no date"):
    val date   = w.DatePickerState(java.time.LocalDate.of(2026, 1, 15))
    val chosen = mutable.ListBuffer.empty[java.time.LocalDate]
    val node   = DatePickerElement(date, chosen += _)
    assert(declinesKey(node, Key.Enter.ctrl))
    assert(declinesKey(node, Key.char(' ').ctrl))
    assert(chosen.isEmpty)

  test("Ctrl+Enter on an inspect root folds nothing"):
    val value = List.fill(20)("a value long enough that the list cannot be drawn inline")
    val state = w.InspectState()
    assert(inspect(value, state).builtinKeyHandler.exists(_(Key.Home)))
    val root  = state.selected
    assert(declinesKey(inspect(value, state), Key.Enter.ctrl))
    assert(root.exists(path => !state.isCollapsed(path)))
    assert(!declinesKey(inspect(value, state), Key.Enter), "a plain Enter still folds the root")

  test("Alt/Ctrl navigation and erase chords on single-line text fields bubble unconsumed"):
    val inputState = w.TextInputState("ab")
    inputState.moveLeft()
    val inputNode  = InputElement(inputState)
    assert(declinesKey(inputNode, Key.Left.alt))
    assert(declinesKey(inputNode, Key.Right.alt))
    assert(declinesKey(inputNode, Key.Home.alt))
    assert(declinesKey(inputNode, Key.End.alt))
    assert(declinesKey(inputNode, KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
    assert((inputState.value, inputState.cursor) == ("ab", 1))

    val searchState = w.SearchState()
    searchState.input.insert("ab")
    assert(declinesKey(SearchBarElement(searchState), Key.Left.alt))
    assert(declinesKey(SearchBarElement(searchState), KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
    assert((searchState.input.value, searchState.input.cursor) == ("ab", 2))

    val autoState = AutocompleteState()
    autoState.input.insert("ab")
    assert(declinesKey(AutocompleteElement(autoState, Seq("abc")), Key.Left.alt))
    assert(declinesKey(AutocompleteElement(autoState, Seq("abc")), KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
    assert((autoState.input.value, autoState.input.cursor) == ("ab", 2))

    val numberState = w.TextInputState("12")
    numberState.moveLeft()
    assert(declinesKey(NumberInputElement(numberState), Key.Left.alt))
    assert(declinesKey(NumberInputElement(numberState), KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
    assert((numberState.value, numberState.cursor) == ("12", 1))

    val tagState = w.TagInputState()
    tagState.input.insert("ab")
    assert(declinesKey(TagInputElement(tagState, _ => ()), Key.Left.alt))
    assert(declinesKey(TagInputElement(tagState, _ => ()), KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
    assert((tagState.input.value, tagState.input.cursor) == ("ab", 2))

  test("Alt/Ctrl navigation and editing chords on textArea bubble unconsumed in both editable and read-only modes"):
    for editable <- Seq(true, false) do
      val state = w.TextAreaState("line1\nline2")
      state.moveDown()
      val node  = TextAreaElement(state, editable = editable)
      val pos   = state.cursor
      assert(declinesKey(node, Key.Left.alt))
      assert(declinesKey(node, Key.Right.alt))
      assert(declinesKey(node, Key.Up.alt))
      assert(declinesKey(node, Key.Down.alt))
      assert(declinesKey(node, Key.Home.alt))
      assert(declinesKey(node, Key.End.alt))
      assert(declinesKey(node, Key.Enter.alt))
      assert(declinesKey(node, Key.Enter.ctrl))
      assert(declinesKey(node, KeyEvent(KeyCode.Delete, KeyModifiers.Ctrl)))
      assert(state.value == "line1\nline2")
      assert(state.cursor == pos)

  test("Ctrl+Enter, Ctrl+Space, and Alt+arrows on an open menuBar return false without mutating state or selecting"):
    val menus  = Seq(
      w.MenuBarMenu("File", Seq(MenuEntry.Item("New"), MenuEntry.Item("Open"))),
      w.MenuBarMenu("Edit", Seq(MenuEntry.Item("Undo"), MenuEntry.Item("Redo"))),
    )
    val state  = w.MenuBarState()
    state.openMenu(0)
    state.menu.selected = Some(0)
    val chosen = mutable.ListBuffer.empty[(Int, Int)]
    val node   = MenuBarElement(menus, state, (menu, item) => chosen += ((menu, item)))
    val ver    = state.version
    assert(declinesCaptureKey(node, Key.Enter.ctrl))
    assert(declinesCaptureKey(node, Key.char(' ').ctrl))
    assert(declinesCaptureKey(node, Key.Down.alt))
    assert(declinesCaptureKey(node, Key.Up.alt))
    assert(declinesCaptureKey(node, Key.Left.alt))
    assert(declinesCaptureKey(node, Key.Right.alt))
    assert(chosen.isEmpty)
    assert(state.open.contains(0))
    assert(state.menu.selected.contains(0))
    assert(state.version == ver)

  test(
    "Ctrl+Enter, Ctrl+Space, and Alt+arrows on an open contextMenu return false without mutating state or selecting"
  ):
    val items  = Seq(MenuEntry.Item("Copy"), MenuEntry.Item("Paste"))
    val state  = w.ContextMenuState()
    state.openAt(Position(1, 1))
    state.menu.selected = Some(0)
    val chosen = mutable.ListBuffer.empty[Int]
    val node   = ContextMenuElement(text("anchor"), items, state, chosen += _)
    val ver    = state.version
    assert(declinesCaptureKey(node, Key.Enter.ctrl))
    assert(declinesCaptureKey(node, Key.char(' ').ctrl))
    assert(declinesCaptureKey(node, Key.Down.alt))
    assert(declinesCaptureKey(node, Key.Up.alt))
    assert(declinesCaptureKey(node, Key.Left.alt))
    assert(chosen.isEmpty)
    assert(state.isOpen)
    assert(state.menu.selected.contains(0))
    assert(state.version == ver)
