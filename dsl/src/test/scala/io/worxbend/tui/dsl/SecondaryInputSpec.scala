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
