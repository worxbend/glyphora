package io.worxbend.tui.runtime

import scala.concurrent.duration.FiniteDuration

/** What a run does when the process has no terminal to be interactive on.
  *
  * "No terminal" is decided by the host of the run — in the DSL, `TuiApp.printTarget`: standard output is not a TTY
  * (redirected into a file, piped into another program, an IDE's output panel), or the `CI` environment variable is
  * set. Every policy but [[io.worxbend.tui.runtime.NonInteractivePolicy.Fail Fail]] drives the app without a terminal:
  * `onStart` runs, the first frame is composed at the detected size (`COLUMNS`×`LINES`, else 80×24), and the run ends
  * the first time the loop would wait for input — no keystroke is ever going to arrive — so an app that only exits on
  * `q` still exits, and exits `0`. Background work and ticks are not waited for: the frame printed is the one the app
  * composes from its initial state and whatever `onStart` set synchronously.
  *
  *   - [[io.worxbend.tui.runtime.NonInteractivePolicy.Fail Fail]] — the behaviour every release before 0.20.0 had: the
  *     backend reports `terminal not supported` and the app exits non-zero. The default, because it is what a user who
  *     piped a full-screen app by mistake needs to see, and what the CI smoke test of every example asserts.
  *   - [[io.worxbend.tui.runtime.NonInteractivePolicy.PrintFinalFrame PrintFinalFrame]] — the last frame the run
  *     composed is written to standard output as styled text (colour per the detected depth, `NO_COLOR`/`FORCE_COLOR`
  *     honoured, no escape sequence at all when colour is off), one row per line.
  *   - [[io.worxbend.tui.runtime.NonInteractivePolicy.PrintEveryFrame PrintEveryFrame]] — every frame the run composed,
  *     in order, each in the same encoding.
  *   - [[io.worxbend.tui.runtime.NonInteractivePolicy.Plain Plain]] — the text rows of every frame with no styling
  *     whatsoever, consecutive identical frames written once: the form for a screen reader, a log file, or a `grep`.
  *   - [[io.worxbend.tui.runtime.NonInteractivePolicy.AwaitingIdle AwaitingIdle]] — any of the three above, made to
  *     wait for the app to settle: built with `PrintFinalFrame.awaitIdle(5.seconds)`. Instead of ending at the first
  *     wait for input, the run goes on — ticks fire, `Async` results land and repaint — until the loop is idle (no
  *     queued render-thread work, no outstanding `Async` work or timer, and no frame composed since it last waited) or
  *     `timeout` has passed since the run started, whichever comes first. An app with a repeating `Async.every` or an
  *     animation that repaints on every tick is never idle, so it prints the frame it had reached at the timeout.
  */
enum NonInteractivePolicy:
  case Fail, PrintFinalFrame, PrintEveryFrame, Plain

  /** `printing`'s output, once the run is idle or `timeout` has passed — see the enum's notes. */
  case AwaitingIdle(printing: NonInteractivePolicy, timeout: FiniteDuration)

  /** This policy, waiting for the app to settle (queued `Async` work, timers, ticks) for at most `timeout` before it
    * prints. `Fail` stays `Fail`; a policy already waiting takes the new timeout.
    */
  def awaitIdle(timeout: FiniteDuration): NonInteractivePolicy =
    this match
      case Fail                   => Fail
      case AwaitingIdle(inner, _) => AwaitingIdle(inner, timeout)
      case printing               => AwaitingIdle(printing, timeout)

  /** What is printed: this policy itself, or the one an
    * [[io.worxbend.tui.runtime.NonInteractivePolicy.AwaitingIdle AwaitingIdle]] wraps.
    */
  def output: NonInteractivePolicy =
    this match
      case AwaitingIdle(inner, _) => inner.output
      case other                  => other

  /** How long the run may wait for the app to settle, when it waits at all. */
  def idleTimeout: Option[FiniteDuration] =
    this match
      case AwaitingIdle(_, timeout) => Some(timeout)
      case _                        => None
