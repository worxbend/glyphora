package io.worxbend.tui.runtime

import io.worxbend.tui.core.Event

/** The mid-level API tier: owns the event/render loop over a `Backend`.
  *
  * `onStart` runs once, on the render thread, after the terminal has been prepared and before the first frame is
  * composed. It is the earliest moment at which the app is certainly on the render thread, which makes it the correct
  * place to start background work: [[Async]] captures its target loop from the calling thread, so a repeating task
  * armed from a constructor attaches to no loop at all. Calling [[RunnerHandle.quit]] from `onStart` exits without ever
  * rendering a frame. `onStart` has no default: an app that needs nothing there passes `_ => ()`, which costs one
  * lambda and keeps the hook visible at every call site.
  *
  * `handleEvent` answers, per event, whether the UI must be repainted — see [[EventOutcome]]. `render` fills the frame
  * on each redraw. `run` blocks until the app quits (via [[RunnerHandle.quit]]) or the backend fails, and always
  * restores the terminal on the way out — including when `handleEvent` throws, which ends the loop as
  * [[RunnerError.Handler]] rather than unwinding out of `run` past the terminal restore. The calling thread becomes the
  * render thread for the duration of `run`.
  */
trait Runner:
  def run(
      onStart: RunnerHandle => Unit,
      handleEvent: (Event, RunnerHandle) => EventOutcome,
      render: Frame => Unit,
  ): Either[RunnerError, Unit]
