package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Constraint, Line, Modifiers, Size, Span, Style, Text}
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.time.{LocalDate, LocalTime}

/** Verifies rich, secret-safe [[Element.accessibleName]] announcements exposed through `TuiApp.accessibleLabel` /
  * `ElementHost.accessibleLabel`.
  */
final class AccessibleNamesSpec extends AnyFunSuite with PilotFixture:

  private val SecretToken = "s3cr3t-P@ssw0rd!"

  private def runApp(view0: View, size: Size = Size(60, 24)): (TuiApp, Pilot) =
    val backend = HeadlessBackend(size)
    val app     = new TuiApp:
      def view(using ReactiveScope, Theme): Element = view0
    val pilot   = startPilot(backend)(app.runWith(backend)).waitForIdle()
    (app, pilot)

  private def stop(pilot: Pilot): Unit =
    pilot.interrupt()
    val _ = pilot.awaitTermination()

  private def labelOf(app: TuiApp, pilot: Pilot, key: String): Option[String] =
    pilot.readOnRenderThread(app.accessibleLabel(key))

  test("text entry controls announce roles, values, and counts without leaking masked or hidden secrets"):
    val plain      = TextInputState("Alice")
    val emptyPl    = TextInputState("")
    val emptyBare  = TextInputState("")
    val masked     = TextInputState(SecretToken)
    val maskedEm   = TextInputState("")
    val hiddenIn   = TextInputState(SecretToken)
    val number     = TextInputState("42")
    val numberEm   = TextInputState("")
    val numberHid  = TextInputState("9876")
    val template   = TextInputState("")
    val templateV  = TextInputState("12/28/2026")
    val templateH  = TextInputState("123-45-6789")
    val area       = TextAreaState("hi\nbye")
    val areaRO     = TextAreaState("one")
    val areaHidden = TextAreaState(s"$SecretToken\nsecond-secret-line")
    val autoEmpty  = AutocompleteState()
    val autoMatch  = AutocompleteState()
    autoMatch.input.insert("sc")
    val autoNone   = AutocompleteState()
    autoNone.input.insert("zzz")
    val autoHidden = AutocompleteState()
    autoHidden.input.insert(SecretToken)
    val tagsEmpty  = TagInputState()
    val tagsTwo    = TagInputState(Seq("scala", "tui"))
    val tagsHidden = TagInputState(Seq(SecretToken))

    val (app, pilot) = runApp(
      column(
        input(plain, "Name").key("plain"),
        input(emptyPl, "Email").key("empty-pl"),
        input(emptyBare).key("empty-bare"),
        input(masked, "Password").masked().key("masked"),
        input(maskedEm, "Token").masked("*").key("masked-empty"),
        input(hiddenIn, "Secret").hidden.key("hidden-in"),
        numberInput(number).key("num"),
        numberInput(numberEm).key("num-empty"),
        numberInput(numberHid).hidden.key("num-hidden"),
        templateInput(template, "##/##/####").key("tpl-empty"),
        templateInput(templateV, "##/##/####").key("tpl-val"),
        templateInput(templateH, "###-##-####").style(Style.Default.withModifiers(Modifiers.Hidden)).key("tpl-hidden"),
        textArea(area).key("area"),
        textArea(areaRO).readOnly.key("area-ro"),
        textArea(areaHidden).hidden.key("area-hidden"),
        textArea(areaHidden).readOnly.hidden.key("area-hidden-ro"),
        autocomplete(Seq("scala", "sbt", "rust"), autoEmpty).key("auto-empty"),
        autocomplete(Seq("scala", "script", "rust"), autoMatch).key("auto-match"),
        autocomplete(Seq("scala"), autoNone).key("auto-none"),
        autocomplete(Seq("scala"), autoHidden).hidden.key("auto-hidden"),
        tagInput(tagsEmpty, placeholder = "Labels").key("tags-empty"),
        tagInput(tagsTwo).key("tags-two"),
        tagInput(tagsHidden).hidden.key("tags-hidden"),
      )
    )

    assert(labelOf(app, pilot, "plain") == Some("text input Alice, focused"))
    assert(labelOf(app, pilot, "empty-pl") == Some("text input Email, empty"))
    assert(labelOf(app, pilot, "empty-bare") == Some("text input, empty"))

    val maskedLabel = labelOf(app, pilot, "masked").get
    assert(maskedLabel == "password input Password", maskedLabel)
    assert(!maskedLabel.contains(SecretToken))
    assert(!maskedLabel.contains(SecretToken.length.toString))

    assert(labelOf(app, pilot, "masked-empty") == Some("password input Token, empty"))

    val hiddenLabel = labelOf(app, pilot, "hidden-in").get
    assert(hiddenLabel == "password input Secret", hiddenLabel)
    assert(!hiddenLabel.contains(SecretToken))
    assert(!hiddenLabel.contains(SecretToken.length.toString))

    assert(labelOf(app, pilot, "num") == Some("number input 42"))
    assert(labelOf(app, pilot, "num-empty") == Some("number input, empty"))
    assert(labelOf(app, pilot, "num-hidden") == Some("number input, hidden"))

    assert(labelOf(app, pilot, "tpl-empty") == Some("template input ##/##/####, empty"))
    assert(labelOf(app, pilot, "tpl-val") == Some("template input 12/28/2026"))
    val tplHidden = labelOf(app, pilot, "tpl-hidden").get
    assert(tplHidden == "template input, hidden", tplHidden)
    assert(!tplHidden.contains("123-45-6789"))

    assert(labelOf(app, pilot, "area") == Some("text area, 2 lines, 6 chars"))
    assert(labelOf(app, pilot, "area-ro") == Some("text area, 1 line, 3 chars, read-only"))
    val areaHiddenLabel = labelOf(app, pilot, "area-hidden").get
    assert(areaHiddenLabel == "text area, hidden", areaHiddenLabel)
    assert(!areaHiddenLabel.contains(SecretToken))
    assert(!areaHiddenLabel.contains("2 lines"))
    assert(labelOf(app, pilot, "area-hidden-ro") == Some("text area, hidden, read-only"))

    assert(labelOf(app, pilot, "auto-empty") == Some("autocomplete, empty"))
    assert(labelOf(app, pilot, "auto-match") == Some("autocomplete sc, 2 suggestions"))
    assert(labelOf(app, pilot, "auto-none") == Some("autocomplete zzz, no suggestions"))
    val autoHiddenLabel = labelOf(app, pilot, "auto-hidden").get
    assert(autoHiddenLabel == "autocomplete, hidden", autoHiddenLabel)
    assert(!autoHiddenLabel.contains(SecretToken))

    assert(labelOf(app, pilot, "tags-empty") == Some("tag input Labels, 0 tags"))
    assert(labelOf(app, pilot, "tags-two") == Some("tag input, 2 tags"))
    val tagsHiddenLabel = labelOf(app, pilot, "tags-hidden").get
    assert(tagsHiddenLabel == "tag input, hidden", tagsHiddenLabel)
    assert(!tagsHiddenLabel.contains(SecretToken))

    stop(pilot)

  test("choice and picker controls announce current value, state, and range"):
    val selIdx       = Signal(1)
    val dropIdx      = Signal(0)
    val dropOpen     = DropdownState()
    dropOpen.openAt(0)
    val dropClosed   = DropdownState()
    val radioIdx     = Signal(2)
    val sliderVal    = Signal(35)
    val rangeState   = RangeSliderState(SliderRange.of(0, 100, 5), 20, 80)
    val dateUnpicked = DatePickerState(LocalDate.of(2026, 12, 28))
    val datePicked   = DatePickerState(LocalDate.of(2026, 12, 28))
    datePicked.select()
    val timeSec      = TimePickerState(LocalTime.of(9, 5, 7), withSeconds = true)
    val timeNoSec    = TimePickerState(LocalTime.of(14, 30), withSeconds = false)
    timeNoSec.nextField()
    val colorPal     = ColorPickerState(42)
    val colorRgb     = ColorPickerState(0)
    colorRgb.chosen = Some(Color.Rgb(10, 20, 30))
    colorRgb.focusField(ColorPickerField.Channel(ColorChannel.Green))

    val (app, pilot) = runApp(
      column(
        select(Seq("Small", "Medium", "Large"), selIdx).key("select"),
        dropdown(Seq("Red", "Green", "Blue"), dropIdx, dropClosed).key("drop-closed"),
        dropdown(Seq("Red", "Green", "Blue"), dropIdx, dropOpen).key("drop-open"),
        radioGroup(Seq("Low", "Mid", "High"), radioIdx).key("radio"),
        slider(sliderVal, SliderRange.of(0, 100, 5)).key("slider").disabled(true),
        rangeSlider(rangeState).key("range"),
        datePicker(dateUnpicked).key("date-none"),
        datePicker(datePicked).key("date-picked"),
        timePicker(timeSec).key("time-sec"),
        timePicker(timeNoSec).key("time-no-sec"),
        colorPicker(colorPal).key("color-pal"),
        colorPicker(colorRgb, mode = ColorPickerMode.Rgb).key("color-rgb"),
      )
    )

    assert(labelOf(app, pilot, "select") == Some("select Medium, 2 of 3, focused"))
    assert(labelOf(app, pilot, "drop-closed") == Some("dropdown Red, 1 of 3, collapsed"))
    assert(labelOf(app, pilot, "drop-open") == Some("dropdown Red, 1 of 3, expanded"))
    assert(labelOf(app, pilot, "radio") == Some("radio group High, 3 of 3"))
    assert(labelOf(app, pilot, "slider") == Some("slider 35, 0 to 100, disabled"))
    assert(labelOf(app, pilot, "range") == Some("range slider 20 to 80, low thumb"))
    assert(labelOf(app, pilot, "date-none") == Some("date picker 2026-12-28, none selected"))
    assert(labelOf(app, pilot, "date-picked") == Some("date picker 2026-12-28"))
    assert(labelOf(app, pilot, "time-sec") == Some("time picker 09:05:07, hour"))
    assert(labelOf(app, pilot, "time-no-sec") == Some("time picker 14:30, minute"))
    assert(labelOf(app, pilot, "color-pal") == Some("color picker, index 42"))
    assert(labelOf(app, pilot, "color-rgb") == Some("color picker, rgb(10, 20, 30), green"))

    stop(pilot)

  test("collection, navigation, chrome, and terminal controls announce role and summary without buffer secrets"):
    val listState = ListState()
    listState.selected = Some(1)
    val lineItems = Seq(
      Line.raw("plain"),
      Line(Seq(Span.raw("user "), Span(SecretToken, Style.Default.hidden))),
      Text(Seq(Line.raw("first"), Line.raw("second"))),
    )
    val listEmpty = ListState()
    val multiSel  = Signal(Set(0, 2))
    val multiSt   = ListState()
    multiSt.selected = Some(2)
    val table     = DataTable.fromStrings(
      Seq("Name", "Role"),
      Seq(Seq("Alice", "Admin"), Seq("Bob", "Viewer")),
      Seq(Constraint.Length(10), Constraint.Length(10)),
    )
    val tblState  = DataTableState()
    tblState.selected = Some(0)
    val treeNodes = Seq(
      TreeNode("src", Seq(TreeNode("Main.scala"), TreeNode("App.scala"))),
      TreeNode("README.md"),
    )
    val treeState = TreeState()
    treeState.expanded += Seq(0)
    treeState.selected = Some(Seq(0, 1))
    val tabIdx    = Signal(1)
    val collOpen  = Signal(true)
    val collShut  = Signal(false)
    val accOpen   = AccordionState(Some(0))
    val accShut   = AccordionState(None)
    val termPlain = TerminalViewState(TerminalEmulator(40, 10))
    termPlain.emulator.feed(s"API_KEY=$SecretToken\r\n")
    val termTitle = TerminalViewState(TerminalEmulator(40, 10))
    termTitle.emulator.feed(s"\u001b]0;build shell\u0007secret=$SecretToken\r\n")

    val (app, pilot) = runApp(
      column(
        list(lineItems, listState).key("list"),
        list(Seq.empty[String], listEmpty).key("list-empty"),
        selectionList(Seq("A", "B", "C"), multiSel, multiSt).key("multi"),
        dataTable(table, tblState).key("table"),
        tree(treeNodes, treeState).key("tree"),
        tree(treeNodes, treeState).hidden.key("tree-hidden"),
        tabs(Seq("One", "Two"), selected = 1).key("tabs"),
        tabbedContent("One" -> text("1"), "Two" -> text("2"))(tabIdx).key("tabbed"),
        collapsible("Details", collOpen)(text("body")).key("coll-open"),
        collapsible("Notes", collShut)(text("body")).key("coll-shut"),
        accordion(accOpen)(AccordionSection("General", text("a")), AccordionSection("Keys", text("b"))).key("acc-open"),
        accordion(accShut)(AccordionSection("General", text("a")), AccordionSection("Keys", text("b"))).key("acc-shut"),
        terminalView(termPlain).key("term-plain"),
        terminalView(termTitle).key("term-title"),
      ),
      Size(60, 40),
    )

    val listLabel       = labelOf(app, pilot, "list").get
    assert(listLabel == "list user, 2 of 3, focused", listLabel)
    assert(!listLabel.contains(SecretToken))
    assert(labelOf(app, pilot, "list-empty") == Some("list, empty"))
    assert(labelOf(app, pilot, "multi") == Some("selection list C, checked, 3 of 3, 2 selected"))
    assert(labelOf(app, pilot, "table") == Some("data table, 2 rows, 2 columns, row 1 selected"))
    assert(labelOf(app, pilot, "tree") == Some("tree App.scala, 4 rows"))
    val treeHiddenLabel = labelOf(app, pilot, "tree-hidden").get
    assert(treeHiddenLabel == "tree, hidden", treeHiddenLabel)
    assert(!treeHiddenLabel.contains("App.scala"))
    assert(labelOf(app, pilot, "tabs") == Some("tabs Two, 2 of 2"))
    assert(labelOf(app, pilot, "tabbed") == Some("tabs Two, 2 of 2"))
    assert(labelOf(app, pilot, "coll-open") == Some("collapsible Details, expanded"))
    assert(labelOf(app, pilot, "coll-shut") == Some("collapsible Notes, collapsed"))
    assert(labelOf(app, pilot, "acc-open") == Some("accordion General, expanded"))
    assert(labelOf(app, pilot, "acc-shut") == Some("accordion, 2 sections, collapsed"))

    val plainTerm  = labelOf(app, pilot, "term-plain").get
    assert(plainTerm == "terminal", plainTerm)
    assert(!plainTerm.contains(SecretToken))
    val titledTerm = labelOf(app, pilot, "term-title").get
    assert(titledTerm == "terminal build shell", titledTerm)
    assert(!titledTerm.contains(SecretToken))

    stop(pilot)
