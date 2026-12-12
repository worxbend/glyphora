package io.worxbend.tui.runtime

import io.worxbend.tui.core.Widget
import io.worxbend.tui.terminal.{MouseCaptureMode, PointerShape, TaskbarState}

/** Handed to `onStart` and to event handlers: request loop exit, ask for a frame, marshal work onto the render thread,
  * or reach the backend for out-of-band terminal operations like clipboard access.
  *
  * [[runOnRenderThread]] may be called from any thread to marshal work onto this runner's render loop, becoming a no-op
  * once that loop is retired. Every other operation on this handle is render-thread-only. Core operations are abstract:
  * a handle that silently did nothing for [[suspend]] or [[printAbove]] would hide a missing implementation behind an
  * editor that never opens.
  *
  * Adding an **abstract** method is source-breaking for hosts and test doubles implementing this trait.
  * [[insertBefore]] was added on those terms in 0.13.0, and [[setPointerShape]], [[notifyDesktop]] and
  * [[setTaskbarProgress]] in 0.20.0. Two optional 0.20.0 additions deliberately preserve source compatibility:
  * [[setTaskbarState]] degrades to fractional progress, and [[setMouseCaptureMode]] is a no-op for handles without
  * dynamic mouse-mode support. Custom handles must override the latter to support hover/all-motion tracking; the
  * production terminal handle implements both fully.
  */
trait RunnerHandle:
  /** Requests a clean exit once the current loop iteration finishes.
    *
    * Calling this from `onStart` exits before the first frame is composed. Render-thread-only.
    */
  def quit(): Unit

  /** Marshals `body` onto this runner's render thread: runs inline when called on that thread as the active loop, or
    * queues it onto this runner's loop otherwise.
    *
    * Safe to call from any thread. Becomes a no-op once the owning runner is retired; throws
    * `java.util.concurrent.RejectedExecutionException` if an off-thread caller exhausts the loop's callback capacity.
    */
  def runOnRenderThread(body: => Unit): Unit

  /** Schedules one frame.
    *
    * The escape hatch for state the reactive layer cannot see. A `Signal` write already schedules its own redraw, but
    * caller-owned widget state — a `ListState`, a `TextInputState`, the rows of a `DataTableState` — is a plain mutable
    * object, so mutating it from outside the event path (an [[Async]] continuation, a timer body) changes what the next
    * frame would draw without anything noticing that a next frame is owed. Call this after such a mutation.
    *
    * Redundant from inside an event handler, which answers [[EventOutcome.Redraw]] instead. Callable only from the
    * render thread, like all handle operations other than [[runOnRenderThread]].
    */
  def requestRedraw(): Unit

  /** Copies `text` to the system clipboard (OSC 52). Best-effort; unsupported terminals ignore it. */
  def copyToClipboard(text: String): Unit

  /** Hands the terminal to `body` (leaving the app's screen) and restores afterward — e.g. launch `$EDITOR`. Call it
    * from an event handler (already on the render thread).
    */
  def suspend(body: => Unit): Unit

  /** Prints `lines` into the terminal scrollback above the live UI (durable log output). */
  def printAbove(lines: Seq[String]): Unit

  /** [[printAbove]] with styling: renders `widget` into a block `height` rows tall and inserts *that* into the
    * scrollback above the live UI, so an inserted line can carry colour, bold and hyperlinks.
    *
    * `printAbove` takes text, and the backend strips control sequences out of it before it reaches the terminal, so
    * plain text is all it can ever emit. Here the caller draws: the widget is handed a buffer as wide as the terminal
    * and `height` rows tall, and whatever it paints becomes durable output. A `height` of zero or less inserts nothing.
    */
  def insertBefore(height: Int, widget: Widget): Unit

  /** Asks the terminal to draw the mouse pointer as `shape` (OSC 22) — see
    * [[io.worxbend.tui.terminal.Backend.setPointerShape]]. Best-effort: a terminal without the protocol, or one the
    * backend knows will swallow it, changes nothing. Terminal state, so call it when what is under the pointer changes,
    * not on every frame.
    */
  def setPointerShape(shape: PointerShape): Unit

  /** Raises a desktop notification (OSC 9, 777 or 99, whichever the terminal speaks) — see
    * [[io.worxbend.tui.terminal.Backend.notifyDesktop]]. Best-effort; for telling a user who has looked away.
    */
  def notifyDesktop(title: String, body: String): Unit

  /** Shows `progress` on the terminal's tab or the taskbar (OSC 9;4), or clears it with `None` — see
    * [[io.worxbend.tui.terminal.Backend.setTaskbarProgress]]. Best-effort, and terminal state: emit it when the
    * fraction changes.
    */
  def setTaskbarProgress(progress: Option[Double]): Unit

  /** [[setTaskbarProgress]] with the protocol's error, indeterminate and paused states — see
    * [[io.worxbend.tui.terminal.Backend.setTaskbarState]]. The default shows the state by its fraction, so a handle
    * written before the method existed keeps compiling.
    */
  def setTaskbarState(state: TaskbarState): Unit = setTaskbarProgress(state.progress)

  /** Switches how much mouse traffic the terminal sends, mid-run — `MouseCaptureMode.AllMotion` for hover. Only
    * meaningful while mouse capture is on; the DSL calls it the first time a frame asks for a hover cue. The default
    * does nothing, so a handle written before the method existed keeps compiling.
    */
  def setMouseCaptureMode(mode: MouseCaptureMode): Unit =
    val _ = mode
