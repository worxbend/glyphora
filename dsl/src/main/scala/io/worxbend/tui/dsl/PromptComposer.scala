package io.worxbend.tui.dsl

import io.worxbend.tui.runtime.{Async, TaskScope}

import java.util.concurrent.RejectedExecutionException

/** Runtime adapter only. Every request gets a fresh owner scope; cancelling it closes that scope, so retained widget
  * state never reuses a scope from a retired runner. The widget owns draft/history/painting without a runtime edge.
  */
private[dsl] object PromptComposerAsync:
  def attach(state: PromptComposerState): Unit =
    state.scheduleCompletion = (next, deliver) =>
      Async.scopeIfRunning() match
        case None        => () => ()
        case Some(scope) =>
          refusedClosing(scope) {
            val _ = scope.after(state.debounce) {
              refusedClosing(scope) {
                val _ = scope.latest(state)(state.completions(next.trigger, next.query)) {
                  case Right(items) =>
                    try deliver(items)
                    finally scope.close()
                  case Left(_)      => scope.close()
                }
              }
            }
          }
          () => scope.close()

  /** Runs `submit`, closing `scope` when the owner refuses the submission (overloaded, or its scope retired): the popup
    * then shows no completions for this keystroke and the next one tries again, instead of the refusal ending the app
    * out of a key handler or a queued callback and leaving the fresh scope attached to its owner.
    */
  private def refusedClosing(scope: TaskScope)(submit: => Unit): Unit =
    try submit
    catch case _: RejectedExecutionException | _: IllegalStateException => scope.close()
