package io.worxbend.tui.runtime

/** An event handler's answer to one question: does this event change what is on screen?
  *
  * [[io.worxbend.tui.runtime.EventOutcome.Redraw Redraw]] asks the loop to compose and flush a frame once the handler
  * returns; [[io.worxbend.tui.runtime.EventOutcome.Ignored Ignored]] says the handler left the UI exactly as it was, so
  * the loop goes straight back to waiting for input. Answering [[io.worxbend.tui.runtime.EventOutcome.Ignored Ignored]]
  * after changing state the render function reads is what leaves a stale frame on screen; answering
  * [[io.worxbend.tui.runtime.EventOutcome.Redraw Redraw]] when nothing changed costs one composed frame that the
  * backend's diff then flushes as nothing.
  *
  * One event reads more into the answer than "repaint or not". [[io.worxbend.tui.core.Event.Interrupt Event.Interrupt]]
  * (Ctrl+C) is offered to the handler first, and a handler that answers
  * [[io.worxbend.tui.runtime.EventOutcome.Ignored Ignored]] is taken to have declined it: the loop then quits through
  * its normal teardown, which is what makes Ctrl+C work in an app that never wrote a handler for it. A handler that
  * wants to stay running through an interrupt — to ask "really quit?", say — answers
  * [[io.worxbend.tui.runtime.EventOutcome.Redraw Redraw]], which it was going to have to do anyway to put that question
  * on screen.
  */
enum EventOutcome:
  /** Compose and flush a frame before waiting for the next event. */
  case Redraw

  /** Nothing on screen changed. (On [[io.worxbend.tui.core.Event.Interrupt Event.Interrupt]] this also declines the
    * interrupt, and the loop quits.)
    */
  case Ignored
