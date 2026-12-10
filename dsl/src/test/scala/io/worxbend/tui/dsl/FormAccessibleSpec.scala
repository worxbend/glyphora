package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.macros.deriveForm
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

/** A top-level case class so `deriveForm` can summon its `Mirror`. */
final case class Signup(username: String, subscribe: Boolean)

final class FormAccessibleSpec extends AnyFunSuite with PilotFixture:

  private def newState(): FormState[Signup] =
    val spec = deriveForm[Signup]
    FormState.of(spec, spec.field(_.username).validate(_.trim.nonEmpty, "required"))

  test("the accessible form announces each field's position and checkbox state as text"):
    val state   = newState()
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = Form.accessible(state)
    val pilot   = startPilot(backend) { app.runWith(backend) }.waitForIdle()
    assert(pilot.screenText.contains("Field 1 of 2: username"))
    assert(pilot.screenText.contains("Field 2 of 2: subscribe (unchecked)"))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("validation failures are announced with an Error prefix, not color alone"):
    val state   = newState()
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings(binding("ctrl+s", "submit")(state.submit()), binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = Form.accessible(state)
    val pilot   = startPilot(backend) { app.runWith(backend) }.waitForIdle()
    pilot.pressKey(KeyCode.Char('s'), KeyModifiers.Ctrl).waitForIdle()
    assert(pilot.screenText.contains("Error: required"))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("a disabled field is out of the tab order and announced as disabled; enabling it brings it back"):
    val state   = newState()
    state.disable("username")
    assert(state.isDisabled("username"))
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings(binding("ctrl+e", "enable")(state.enable("username")), binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = Form.accessible(state)
    val pilot   = startPilot(backend) { app.runWith(backend) }.waitForIdle()
    assert(pilot.screenText.contains("Field 1 of 2: username (disabled)"), pilot.screenText)
    pilot.press("tab", "x").waitForIdle()
    assert(state.bindings.collectFirst { case FieldBinding.TextLike(_, input, _) => input.value }.contains(""))
    pilot.press("ctrl+e").waitForIdle()
    assert(!pilot.screenText.contains("(disabled)"), pilot.screenText)
    pilot.press("x").waitForIdle() // unkeyed focus stays at index 0, which is the username field again
    assert(state.bindings.collectFirst { case FieldBinding.TextLike(_, input, _) => input.value }.contains("x"))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("Form(state) draws a disabled checkbox in the theme's disabled style, and its handlers do not run"):
    val state   = newState()
    state.disable("subscribe")
    val backend = HeadlessBackend(Size(40, 12))
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = Form(state)
    val pilot   = startPilot(backend) { app.runWith(backend) }.waitForIdle()
    assert(pilot.screenLines(1).contains("subscribe"), pilot.screenText)
    assert(pilot.cellAt(0, 1).style == app.theme.disabled, pilot.cellAt(0, 1))
    pilot.click(0, 1).waitForIdle()
    assert(state.bindings.collectFirst { case FieldBinding.BoolLike(_, value, _) => value.peek }.contains(false))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("setDisabled on a name no field has is ignored"):
    val state = newState()
    state.setDisabled("nope", true)
    assert(state.disabled.peek.isEmpty)
