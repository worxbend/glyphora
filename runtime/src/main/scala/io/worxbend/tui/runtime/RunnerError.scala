package io.worxbend.tui.runtime

import io.worxbend.tui.terminal.BackendError

/** Every queued-body failure one run absorbed, collapsed into a single report.
  *
  * `first` is the throwable that started it and `count` how many failures there were in total; the later throwables are
  * attached to `first` as suppressed exceptions, up to a cap — so a continuation that fails on every tick for a week
  * neither reports as one incident nor accumulates a week of stack traces.
  */
final case class QueuedTaskFailures(first: Throwable, count: Int)

enum RunnerError:
  private var cleanupErrors: Vector[Throwable] = Vector.empty

  /** Secondary teardown failures, in release order. The error case and its primary failure are unchanged. Populated by
    * the owning runner before returning; read only after `run` finishes.
    *
    * Identity-bound: the record lives on the instance the runner returned, not in the case's value. Equality,
    * `hashCode`, `toString` and pattern matching see only the case's own fields, so two errors that differ only here
    * compare equal, and a value rebuilt from an extracted payload — `RunnerError.Backend(error, tasks)` — starts with
    * none. The durable record is the suppressed chain on the primary throwable, where every failure is attached as
    * well; [[message]] reports how many there were.
    */
  def cleanupFailures: Vector[Throwable] = cleanupErrors

  /** The throwable behind this error, when its case carries one: the thing cleanup failures are suppressed onto. */
  private[runtime] def primaryThrowable: Option[Throwable] =
    this match
      case Handler(cause)                     => Some(cause)
      case QueuedTask(failures)               => Some(failures.first)
      case Backend(BackendError.Io(cause), _) => Some(cause)
      case _                                  => None

  private[tui] def addCleanupFailure(error: Throwable): Unit =
    val primary = primaryThrowable
    if !primary.exists(_ eq error) && !cleanupErrors.exists(_ eq error) then
      cleanupErrors = cleanupErrors :+ error
      primary.foreach(Cleanup.suppress(_, error))

  /** The backend failed, which ends the loop. `queuedTasks` carries whatever queued-body failures the loop had already
    * absorbed, so they are still reported when a terminal failure happens to follow them.
    */
  case Backend(error: BackendError, queuedTasks: Option[QueuedTaskFailures] = None)

  /** Bodies queued onto the render thread threw. The loop absorbed them and kept running; this reports them once the
    * app has exited. Install [[RunnerConfig.onTaskError]] to handle them as they happen instead.
    */
  case QueuedTask(failures: QueuedTaskFailures)

  /** A callback the app supplied threw, which ends the loop: the event handler, `onStart`, or the render function — in
    * the DSL, the user's `view`.
    *
    * Unlike a queued body, such a failure is not absorbed: these callbacks *are* the app, and an app that cannot
    * process an event or draw a frame has no defined next frame. What the loop does guarantee is that the throwable
    * comes back *here* rather than unwinding out of `run` — that path would skip the terminal restore and leave the
    * shell in raw mode on the alternate screen.
    */
  case Handler(error: Throwable)

  /** One human-readable line describing the failure, for an app that reports it to the user before exiting.
    *
    * The generated `toString` of an enum case is a constructor call — `Backend(Io(java.io.IOException: ...),None)` —
    * which is a fine debugging string and a poor thing to print at someone. This is the sentence to print instead;
    * [[RunnerError.Backend]] delegates to `BackendError.message` (documented on the concrete
    * [[https://worxbend.github.io/glyphora/api/terminal/io/worxbend/tui/terminal/BackendError$$Io.html#message-0 message]]
    * member) for its half. When teardown failed as well, the line ends with how many [[cleanupFailures]] there were —
    * ` (+2 cleanup failures)` — so the one line an app prints admits that `onStop` or the terminal restore went wrong
    * too, rather than leaving that to a field nobody reads.
    */
  def message: String =
    val primary = this match
      case Backend(error, queuedTasks) =>
        val tasks = queuedTasks.map(failures => s" (${describe(failures)} beforehand)").getOrElse("")
        s"${error.message}$tasks"
      case QueuedTask(failures)        => describe(failures)
      case Handler(error)              =>
        val detail = Option(error.getMessage).getOrElse(error.getClass.getName)
        s"an app callback threw on the render thread: $detail"
    val cleanup = cleanupErrors.size match
      case 0 => ""
      case 1 => " (+1 cleanup failure)"
      case n => s" (+$n cleanup failures)"
    s"$primary$cleanup"

  /** How many render-thread bodies failed and what the first one said. */
  private def describe(failures: QueuedTaskFailures): String =
    val detail = Option(failures.first.getMessage).getOrElse(failures.first.getClass.getName)
    val plural = if failures.count == 1 then "task" else "tasks"
    s"${failures.count} background $plural failed on the render thread; the first was: $detail"
