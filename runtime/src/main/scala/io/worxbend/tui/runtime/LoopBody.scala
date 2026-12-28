package io.worxbend.tui.runtime

import io.worxbend.tui.core.Event
import io.worxbend.tui.terminal.{Backend, BackendError}

import scala.concurrent.duration.DurationInt
import scala.util.control.NonFatal

/** The three callbacks an app hands to [[TerminalRunner.run]], carried together from `run` to the [[LoopBody]] that
  * invokes them on the render thread.
  */
private[runtime] final case class AppCallbacks(
    onStart: RunnerHandle => Unit,
    handleEvent: (Event, RunnerHandle) => EventOutcome,
    render: Frame => Unit,
)

/** The event loop of one [[TerminalRunner.run]]: the per-iteration phases (redraw, guarded callback, dispatch,
  * frame-owed check) and the loop itself, gathered into one class so each phase is one named method on the state it
  * closes over rather than one of four nested closures sharing locals.
  *
  * Everything here runs on the render thread, like the [[LoopState]] it owns.
  */
private[runtime] final class LoopBody(
    backend: Backend,
    config: RunnerConfig,
    nanoTime: () => Long,
    redrawRequested: () => Boolean,
    app: AppCallbacks,
    loop: RenderThread.RenderLoop,
    capture: Option[StdioCapture],
    beforeSuspend: () => Unit,
    devTools: Option[DevToolsSink] = None,
):

  private val state    = LoopState()
  private val ticks    = TickSchedule(config.tickRate, nanoTime)
  private val handle   = BackendHandle(backend, state, loop, capture, beforeSuspend)
  private val composer =
    FrameComposer(backend, app.render, config.onFrame, config.viewport, config.onFrameTiming, nanoTime)

  private def isLive: Boolean = state.isLive && !loop.stopRequested

  /** Composes and flushes one frame.
    *
    * The render function is the app's code too — in the DSL it is the user's `view` — so a throwable out of it is
    * caught here rather than being allowed to unwind past the terminal restore. `compose` returns
    * `Either[BackendError, Unit]`, which has no room for a handler failure, hence the guard at the call site: a backend
    * failure still arrives as a `Left` and is recorded unchanged.
    */
  private def redraw(): Unit =
    val _ = state.takeRedrawRequest()
    try state.record(composer.compose())
    catch case NonFatal(error) => state.failHandler(error)

  /** Runs `body` on the app's behalf, recording a throwable as the loop's failure instead of letting it unwind.
    *
    * Unwinding would leave `run`'s callers with the throwable and the user with a terminal still in raw mode on the
    * alternate screen: the restore lives further down this call stack, not above it.
    */
  private def guarded(body: => EventOutcome): EventOutcome =
    try body
    catch
      case NonFatal(error) =>
        state.failHandler(error)
        EventOutcome.Ignored

  /** Dispatches one event; answers whether the frame should be repainted afterward. */
  private def dispatch(event: Event): DispatchOutcome =
    devTools.foreach(_.emitEvent(event))
    JfrEvents.routed(event)(dispatchUnrecorded(event))(_ == DispatchOutcome.Repaint)

  private def dispatchUnrecorded(event: Event): DispatchOutcome =
    event match
      case Event.Interrupt  =>
        // an app that does not consume Ctrl+C quits cleanly, so teardown runs on the normal path
        if guarded(app.handleEvent(event, handle)) == EventOutcome.Redraw then DispatchOutcome.Repaint
        else
          handle.quit()
          DispatchOutcome.NoRepaint
      case Event.EndOfInput =>
        // Not a request the app may decline, unlike the interrupt above: the stream is gone, so there is nothing
        // left to read and a loop that kept polling it would spin at 100% CPU. The handler still runs, and runs
        // first, so an app can save its work; whatever it answers, the loop quits. No repaint either — the frame
        // that would be drawn is one nobody will look at, and drawing it only delays the terminal restore.
        val _ = guarded(app.handleEvent(event, handle))
        handle.quit()
        DispatchOutcome.NoRepaint
      case _: Event.Resize  =>
        // a resize always repaints, whatever the handler answers, because the composed frame no longer fits the
        // terminal. The handler still runs, and runs first, so an app that tracks its own dimensions sees the event.
        val _ = guarded(app.handleEvent(event, handle))
        DispatchOutcome.Repaint
      case _                =>
        if guarded(app.handleEvent(event, handle)) == EventOutcome.Redraw then DispatchOutcome.Repaint
        else DispatchOutcome.NoRepaint

  /** Whether a frame is owed for a reason no event asked for: caller-owned state mutated through
    * [[RunnerHandle.requestRedraw]], or whatever the host's own `redrawRequested` tracks (a DSL app's signals).
    *
    * Both are read every iteration — neither short-circuits the other — because the handle's request is consumed by
    * reading it and dropping it would owe a frame nobody ever pays.
    */
  private def frameOwed(): Boolean =
    val byHandle = state.takeRedrawRequest()
    val byHost   = redrawRequested()
    byHandle || byHost || backend.redrawOwed

  /** Runs the loop until the app quits or something fails; what to report, or `None` on a clean exit. */
  def run(): Option[LoopFailure] =
    // Before the first frame and after the terminal is dressed: the earliest point at which this is certainly the
    // render thread, so background work armed here captures this loop. A `quit()` from it exits without rendering.
    val _ = guarded { app.onStart(handle); EventOutcome.Ignored }
    if isLive then redraw()
    while isLive do
      RenderThread.drainPending(loop)
      // queued work (runLater/runOnRenderThread) may have invalidated state between events
      if frameOwed() && isLive then redraw()
      if isLive then
        // Backends require a positive timeout. Keep input polling fair without sleeping a full tick/default interval
        // while callbacks remain runnable; queued wake notifications may already have been consumed or coalesced.
        val timeout = if RenderThread.hasPending(loop) then 1.millis else ticks.pollTimeout
        backend.readEvent(timeout) match
          case Left(error)                  => state.fail(error)
          case Right(Some(event)) if isLive =>
            // deliberately one event per redraw: the element tree that routes focus and hit-testing is published *by*
            // rendering, so folding several key events into one frame would dispatch the later ones against a stale
            // tree — Tab would move focus and the next keystroke would still go to the previous element. Floods are
            // bounded anyway: a paste arrives as a single `Event.Paste`, and resizes coalesce inside the backend.
            if dispatch(event) == DispatchOutcome.Repaint && isLive then redraw()
          case Right(_)                     => ()
      // the loop may have stopped inside dispatch above — a quit(), the end of input, a failed backend call — and a
      // tick that falls due now is not owed to an app that has already exited: only a live loop delivers one
      if isLive then
        // when no tick is due the handler is not invoked at all
        val tickDue     = ticks.takeDue()
        val tickOutcome = if tickDue then guarded(app.handleEvent(Event.Tick, handle)) else EventOutcome.Ignored
        if tickDue && tickOutcome == EventOutcome.Redraw && isLive then redraw()
    state.outcome

/** What [[LoopBody.dispatch]] settled about the frame that follows the event it handled — named so the loop reads
  * "repaint" rather than `true`.
  */
private[runtime] enum DispatchOutcome:

  /** Draw a fresh frame: the handler asked for it, or the event (a resize) invalidated the current one. */
  case Repaint

  /** Keep the current frame: the handler ignored the event, or the loop is exiting and nobody will see another. */
  case NoRepaint

/** Why a [[TerminalRunner]] loop stopped early, when it did.
  *
  * Two failures end the loop and they are not the same kind of thing: the terminal broke, or the app did. Naming both
  * in one type is what lets [[LoopState]] answer "may I run another iteration?" once, rather than once per kind.
  */
private[runtime] enum LoopFailure:
  /** A call into the [[io.worxbend.tui.terminal.Backend Backend]] failed — reading input, drawing, an out-of-band
    * terminal operation.
    */
  case Backend(error: BackendError)

  /** One of the callbacks the app supplied threw: the event handler, `onStart`, or the render function. */
  case Handler(error: Throwable)

/** The reasons a [[TerminalRunner]] loop stops and the frames it still owes, held in one place so every site asks the
  * same question.
  *
  * The loop asks "should I keep going?" at four points and can be stopped from five more, so both questions get one
  * name each — [[isLive]] and [[record]] — instead of being spelled out at each site. A third reason to stop is then a
  * change to [[isLive]] alone; spelled out, one missed site would draw an extra frame after the failure.
  *
  * Confined to the render thread: the loop, the [[BackendHandle]] it hands to event handlers, and the redraw/dispatch
  * helpers all run there, so no field here needs to be volatile.
  */
private[runtime] final class LoopState:

  private var running                      = true
  private var failure: Option[LoopFailure] = None
  private var redrawPending                = false

  /** Whether the loop should run another iteration: nobody has asked to quit and nothing has failed. */
  def isLive: Boolean = running && failure.isEmpty

  /** Asks for a clean exit once the current iteration finishes — what [[RunnerHandle.quit]] does. */
  def stop(): Unit = running = false

  /** Records the backend failure that ends the loop. The most recent one is what gets reported. */
  def fail(error: BackendError): Unit = failure = Some(LoopFailure.Backend(error))

  /** Records the throwable an event handler let escape, which also ends the loop. */
  def failHandler(error: Throwable): Unit = failure = Some(LoopFailure.Handler(error))

  /** Records `result`'s failure if it has one; a successful value is deliberately discarded. */
  def record[A](result: Either[BackendError, A]): Unit = result.left.foreach(fail)

  /** Notes that a frame is owed — what [[RunnerHandle.requestRedraw]] does. Idempotent: two requests before the next
    * iteration are one frame, because a frame is a snapshot of current state and not a queue of edits.
    */
  def requestRedraw(): Unit = redrawPending = true

  /** Answers whether a frame was requested and clears the request, so the next iteration does not draw it twice. */
  def takeRedrawRequest(): Boolean =
    val pending = redrawPending
    redrawPending = false
    pending

  /** What the loop returns to `run`: the recorded failure, or `None` when it exited cleanly. */
  def outcome: Option[LoopFailure] = failure
