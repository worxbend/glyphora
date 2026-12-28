package io.worxbend.tui.dsl

import io.worxbend.tui.runtime.{ReactiveScope, RenderThread, Signal}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

/** Completion handle handed to a [[Modal]]'s view so it can finish with a typed value or cancel itself.
  *
  * Both methods are render-thread-only (matching [[ScreenStack]]'s `Signal`), idempotent, and safe to call more than
  * once: only the first settlement ([[resolve]], [[cancel]], or dismissal via `Escape`, `ClickOutside`, or `onLeave`)
  * pops the modal and delivers a result to `pushModal`'s callback.
  */
final class ModalOutcome[-A] private[dsl] (
    private val onResolve: A => Unit,
    private val onCancel: () => Unit,
):

  /** Finishes this modal with `value`, pops it from the stack, and invokes `onResult(Some(value))`. Render-thread-only.
    */
  def resolve(value: A): Unit = onResolve(value)

  /** Cancels this modal, pops it from the stack, and invokes `onResult(None)`. Render-thread-only. */
  def cancel(): Unit = onCancel()

/** A typed modal [[Screen]] description that completes with an `Option[A]` when pushed through `TuiApp.pushModal` or
  * `AppServices.pushModal`.
  *
  * Unlike a plain `Screen` where the caller must wire `Signal`s, `popScreen()`, and dismissal callbacks separately, a
  * `Modal[A]` guarantees that `onResult` fires **at most once**:
  *
  *   - calling `outcome.resolve(value)` pops this modal and calls `onResult(Some(value))`;
  *   - calling `outcome.cancel()` pops this modal and calls `onResult(None)`;
  *   - dismissing via [[Dismissal.Escape]], [[Dismissal.ClickOutside]], `popScreen()`, `resetScreens()`, or teardown
  *     (`onLeave`) calls `onResult(None)` if it was not already settled.
  *
  * A single `Modal[A]` value may be pushed multiple times; each push gets its own completion guard, screen stack entry,
  * and (for [[Modal.confirm]]) fresh selection state.
  */
final class Modal[+A] private (
    private val makeScreen: (ModalOutcome[A], () => Unit) => Screen,
    val dismissal: Dismissal,
    val label: Option[String],
    val bindings: KeyBindings,
):

  /** Transforms the resolved value of this modal with `f`, leaving cancellation and dismissal unchanged. */
  def map[B](f: A => B): Modal[B] =
    new Modal[B](
      (outcome, onDismiss) =>
        makeScreen(
          ModalOutcome(value => outcome.resolve(f(value)), () => outcome.cancel()),
          onDismiss,
        ),
      dismissal,
      label,
      bindings,
    )

  /** Binds this modal to a single push on `stack`, ensuring `onResult` fires at most once. */
  private[dsl] def bind[B >: A](stack: ScreenStack, onResult: Option[B] => Unit): ModalBinding =
    val settled = AtomicBoolean(false)
    val entryId = AtomicLong(-1L)

    def finish(result: Option[B]): Unit =
      RenderThread.checkRenderThread()
      if settled.compareAndSet(false, true) then
        val id = entryId.get()
        try if id >= 0L then stack.removeEntry(id)
        finally onResult(result)

    val onDismiss: () => Unit = () =>
      val id = entryId.get()
      if id >= 0L then stack.removeEntry(id)
      if settled.compareAndSet(false, true) then onResult(None)

    val outcome = ModalOutcome[B](value => finish(Some(value)), () => finish(None))
    val screen  = makeScreen(outcome, onDismiss)
    ModalBinding(screen, onDismiss, entryId)

/** Per-push handle connecting a bound [[Modal]]'s `Screen` to its `ScreenStack` entry id before `onEnter` runs. */
private[dsl] final class ModalBinding(
    val screen: Screen,
    val onDiscard: () => Unit,
    private val entryId: AtomicLong,
):
  def bindId(id: Long): Unit = entryId.set(id)

object Modal:

  /** Builds a typed modal from a view function receiving a [[ModalOutcome]] handle.
    *
    * {{{
    * val pick = Modal[String](label = "Environment") { outcome =>
    *   panel("Pick environment")(
    *     button("Staging")(outcome.resolve("staging")),
    *     button("Production")(outcome.resolve("prod")),
    *     button("Cancel")(outcome.cancel()),
    *   )
    * }
    * }}}
    */
  def apply[A](
      dismissal: Dismissal = Dismissal.EscapeOrClickOutside,
      label: String = "",
      keys: KeyBindings = KeyBindings.empty,
      onEnter: () => Unit = () => (),
      onLeave: () => Unit = () => (),
  )(build: ModalOutcome[A] => View): Modal[A] =
    val screenLabel = Option(label).filter(_.nonEmpty)
    val closes      = dismissal
    val entering    = onEnter
    val leaving     = onLeave
    new Modal[A](
      (outcome, onDismiss) =>
        new Screen:
          def view(using scope: ReactiveScope, theme: Theme): Element = build(outcome)
          override def presentation: Presentation                     = Presentation.Modal
          override def dismissal: Dismissal                           = closes
          override def label: Option[String]                          = screenLabel
          override def bindings: KeyBindings                          = keys
          override def onEnter(): Unit                                = entering()
          override def onLeave(): Unit                                =
            try leaving()
            finally onDismiss()
      ,
      dismissal,
      screenLabel,
      keys,
    )

  /** A ready-made typed confirmation modal: confirming resolves `Some(true)`, pressing the cancel button resolves
    * `Some(false)`, and dismissing via `Esc`, clicking outside, or popping the screen resolves `None`.
    *
    * Each push allocates fresh selection state so the same modal value can be reused safely.
    */
  def confirm(
      title: String,
      message: String,
      confirmLabel: String = Messages.active.dialogOk,
      cancelLabel: String = Messages.active.dialogCancel,
      dismissal: Dismissal = Dismissal.EscapeOrClickOutside,
  ): Modal[Boolean] =
    val screenLabel = Option(title).filter(_.nonEmpty)
    val closes      = dismissal
    new Modal[Boolean](
      (outcome, onDismiss) =>
        new Screen:
          private val selected                                        = Signal(0)
          private val labels                                          = Seq(confirmLabel, cancelLabel)
          def view(using scope: ReactiveScope, theme: Theme): Element =
            Element.confirmDialog(title, message, labels, selected.get(using scope))(
              index => selected.set(index),
              index => outcome.resolve(index == 0),
              () => outcome.cancel(),
            )(using theme)
          override def presentation: Presentation                     = Presentation.Modal
          override def dismissal: Dismissal                           = closes
          override def label: Option[String]                          = screenLabel
          override def onLeave(): Unit                                = onDismiss()
      ,
      dismissal,
      screenLabel,
      KeyBindings.empty,
    )
