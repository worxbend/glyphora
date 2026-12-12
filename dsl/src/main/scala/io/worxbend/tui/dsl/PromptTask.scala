package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Span, Style}
import io.worxbend.tui.runtime.{
  CaptureStdio,
  LogLevel,
  LogRing,
  ReactiveScope,
  RenderThread,
  RunnerConfig,
  RunnerError,
  Signal,
}
import io.worxbend.tui.runtime.Viewport
import io.worxbend.tui.terminal.Backend

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}

/** Where the work under [[Prompt.task]] reports what it is doing: one call, one line in the scrolling log under the
  * spinner. Safe to call from any thread — the work runs on a thread of its own, and so may anything it starts.
  */
trait TaskLog:
  def apply(line: String): Unit

/** The background-work prompts — [[Prompt.task]] and [[Prompt.loader]] — in all three session shapes. */
private[dsl] object PromptTask:

  /** How many log lines the terminal shape keeps under the spinner. */
  val LogRows: Int = 5

  /** How long a cancelled [[Prompt.task]] waits for its interrupted work to finish before it answers `None`.
    *
    * Cancelling interrupts the worker and then joins it, so work that honours the interrupt — a blocking read, a
    * `sleep`, a `Future` it awaits — has wound down (closed its files, removed its temp directory) by the time the
    * caller sees `None`. Work that ignores the interrupt is waited for this long and no longer: it keeps running on its
    * daemon thread, and the process exiting ends it.
    */
  val CancelJoinBound: FiniteDuration = 2.seconds

  def successText(label: String, detail: String): String =
    val done = Messages.active.taskSucceeded
    if detail.isEmpty then s"$done $label" else s"$done $label $detail"

  def failureText(label: String, detail: String): String = s"${Messages.active.taskFailed} $label $detail"

  /** Runs `work` and answers its result, or `None` when the user cancelled; a failure of `work` is rethrown once the
    * prompt has left its summary line.
    *
    * @param body
    *   what the terminal shape shows under the spinner line while the work runs — the log, or a progress row
    * @param work
    *   the work, handed the log, render-thread dispatch (immediate in the line shapes), and a thread-safe cancellation
    *   predicate that remains true even when the work consumes its interrupt
    * @param detail
    *   the summary line's text after the label, from the result
    */
  def run[A](
      session: PromptSession,
      label: String,
      rows: Int,
      body: LogRing => (ReactiveScope, Theme) ?=> Element,
      work: (TaskLog, (() => Unit) => Unit, () => Boolean) => A,
      detail: A => String,
  ): Option[A] =
    session.resolve() match
      case PromptSession.Shape.Scripted(_)                          => inLine(session, label, work, detail, None)
      case PromptSession.Shape.Plain(plain)                         => inLine(session, label, work, detail, Some(plain))
      case PromptSession.Shape.Terminal(backend, theme, plain, ran) =>
        val app = TaskApp(backend, theme, label, rows, body, work, detail)
        app.runWith(backend) match
          case Left(RunnerError.Backend(_, _)) if app.isCancelled =>
            // the terminal went away after the user cancelled: the answer is still the cancel, not the interrupt
            // the work died of, and the interrupted worker is waited for no longer than a cancel ever is
            app.awaitCancelled(CancelJoinBound)
            val line = failureText(label, PromptStep.Cancelled)
            session.record(line)
            writeLine(Some(plain()), line)
            None
          case Left(RunnerError.Backend(_, _))                    =>
            // the terminal went away under the prompt: finish in the plain shape, running the work only if the run
            // never started it — work already under way is waited for, never started a second time
            app.abandon() match
              case None         => inLine(session, label, work, detail, Some(plain()))
              case Some(result) => report(session, label, detail, result, Some(plain()))
          case Left(RunnerError.Handler(error))                   =>
            app.stopWork()
            throw error
          case Left(RunnerError.QueuedTask(failures))             =>
            app.stopWork()
            throw failures.first
          case Right(())                                          =>
            ran()
            // read once: stopping the work below can still change what its thread leaves behind
            val settled = app.settled
            session.record(app.summaryOf(settled))
            if settled.isEmpty then
              // the run ended without the work's answer (Ctrl-C, or the end of input): stop it before waiting on it
              app.stopWork()
              app.awaitCancelled(CancelJoinBound)
            settled match
              case Some(Success(value)) => Some(value)
              case Some(Failure(error)) => throw error
              case None                 => None

  /** The line shapes: the work runs on the calling thread and each log line is written as it comes — to `plain`, or to
    * the console in the scripted shape, whose session echoes the summary line itself.
    */
  private def inLine[A](
      session: PromptSession,
      label: String,
      work: (TaskLog, (() => Unit) => Unit, () => Boolean) => A,
      detail: A => String,
      plain: Option[PromptSession.Mode.Plain],
  ): Option[A] =
    val log: TaskLog = line => writeLine(plain, "  " + line)
    report(session, label, detail, Try(work(log, body => body(), () => false)), plain)

  private def writeLine(plain: Option[PromptSession.Mode.Plain], line: String): Unit =
    plain.fold(Console.write(line + "\n"))(_.write(line + "\n"))

  /** Records the summary line of `result` (writing it to `plain` when there is one) and answers the value, or rethrows
    * the failure once its summary is down.
    */
  private def report[A](
      session: PromptSession,
      label: String,
      detail: A => String,
      result: Try[A],
      plain: Option[PromptSession.Mode.Plain],
  ): Option[A] =
    val summary = result match
      case Success(value) => successText(label, detail(value))
      case Failure(error) => failureText(label, Option(error.getMessage).getOrElse(error.getClass.getSimpleName))
    session.record(summary)
    plain.foreach(_ => writeLine(plain, summary))
    result match
      case Success(value) => Some(value)
      case Failure(error) => throw error

/** The inline app behind a terminal [[Prompt.task]]: a spinner line over `body`, the work on a thread of its own, and a
  * last frame of one summary line. Ctrl-C cancels: the worker is interrupted, the run ends on its summary frame, and
  * the calling thread then joins the worker for at most [[PromptTask.CancelJoinBound]] before answering `None`.
  */
private final class TaskApp[A](
    backend: Backend,
    appTheme: Theme,
    label: String,
    rows: Int,
    body: LogRing => (ReactiveScope, Theme) ?=> Element,
    work: (TaskLog, (() => Unit) => Unit, () => Boolean) => A,
    detail: A => String,
) extends TuiApp:

  private val ring                               = LogRing(256)
  private val finished                           = Signal(Option.empty[Option[Try[A]]])
  // An item may consume its interrupt. Framework-owned loops must still stop at their next item boundary.
  private val cancelled                          = new java.util.concurrent.atomic.AtomicBoolean(false)
  @volatile private var worker: Option[Thread]   = None
  // the worker's result as it left the work, for a run that ended before the render thread could hear it
  @volatile private var produced: Option[Try[A]] = None

  override def config: RunnerConfig =
    // a `println` from the work lands in the log rather than over the strip
    // and the run ends after the first frame drawn once the work is over, which is the summary: quitting from the
    // completion itself could stop the loop before that frame, since queued work drains in batches
    RunnerConfig(
      viewport = Viewport.Inline(1 + rows),
      onFrame = Some(_ => if finished.peek.isDefined then quit()),
    ).withCaptureStdio(CaptureStdio.Console(ring))

  override def theme: Theme                 = appTheme
  override def whichKey: Boolean            = false
  override def inspector: Boolean           = false
  override val messages: Messages           = Messages.active
  override def frameworkKeys: FrameworkKeys = FrameworkKeys.default.unbind(FrameworkKeys.CommandPalette)
  override def bindings: KeyBindings        = KeyBindings(binding("ctrl+c", "cancel")(cancel()))

  /** For a run the backend ended early: `None` when the work never started, otherwise its result once it finishes —
    * waited for on the calling thread. Read after the run.
    */
  def abandon(): Option[Try[A]] =
    worker.map { thread =>
      thread.join()
      produced.getOrElse(Failure(IllegalStateException(s"the task '$label' ended without a result")))
    }

  /** Joins a cancelled run's interrupted worker for at most `bound`, on the calling thread — never the render thread,
    * which has already drawn the summary frame and stopped. Read after the run.
    */
  def awaitCancelled(bound: FiniteDuration): Unit = worker.foreach(_.join(math.max(1L, bound.toMillis)))

  /** The work's result, `None` when cancelled. Read after the run. */
  def outcome: Option[Try[A]] = finished.peek.flatten

  /** Whether the user cancelled the run. Safe from any thread. */
  def isCancelled: Boolean = cancelled.get()

  /** The work's result as the caller should hear it: [[outcome]], or — for a run that ended (the end of input) before
    * the render thread heard a result the worker had already left — that result. `None` when cancelled or when the work
    * is still running. Read after the run.
    */
  def settled: Option[Try[A]] = outcome.orElse(if finished.peek.isEmpty then produced else None)

  /** Marks the run cancelled and interrupts the worker, so framework-owned loops stop at their next item boundary.
    * Called on the calling thread once the run has ended without the work's answer.
    */
  def stopWork(): Unit =
    cancelled.set(true)
    worker.foreach(_.interrupt())

  def summary: String = summaryOf(outcome)

  /** The summary line for `result`, `None` reading as cancelled. */
  def summaryOf(result: Option[Try[A]]): String =
    result match
      case Some(Success(value)) => PromptTask.successText(label, detail(value))
      case Some(Failure(error)) =>
        PromptTask.failureText(label, Option(error.getMessage).getOrElse(error.getClass.getSimpleName))
      case None                 => PromptTask.failureText(label, PromptStep.Cancelled)

  override def onStart(): Unit =
    val loop         = RenderThread.capture()
    val log: TaskLog = line => ring.log(LogLevel.Info, label, line)
    val post         = (body: () => Unit) =>
      if !cancelled.get() then
        val _ = loop.execute(if !cancelled.get() && finished.peek.isEmpty then body())
    val thread       = Thread
      .ofPlatform()
      .daemon()
      .name(s"glyphora-task-$label")
      .unstarted { () =>
        Messages.scoped(messages) {
          var result: Try[A] = Failure(IllegalStateException(s"the task '$label' ended without a result"))
          try result = attempt(work(log, post, () => cancelled.get()))
          catch
            // a fatal error still ends the run as this task's failure, then reaches the uncaught handler as well
            case fatal: Throwable =>
              result = Failure(fatal)
              throw fatal
          finally
            produced = Some(result)
            if !cancelled.get() then
              val _ = loop.execute(complete(Some(result)))
        }
      }
    worker = Some(thread)
    thread.start()

  /** `body`'s value or non-fatal failure. Try treats InterruptedException as fatal and rethrows it: work that does not
    * catch the cancel's interrupt itself would die with a trace on stderr instead of winding down.
    */
  private def attempt(body: => A): Try[A] =
    try Try(body)
    catch case interrupted: InterruptedException => Failure(interrupted)

  def view(using ReactiveScope, Theme): Element =
    val theme = summon[Theme]
    finished.get match
      case Some(Some(Success(_))) => line(summary, theme.success)
      case Some(_)                => line(summary, theme.error)
      case None                   => Element.column(Element.spinner(label).length(1), body(ring).length(rows))

  private def line(text: String, style: Style): Element =
    Element.column(Element.line(Span(text, style)).length(1), Element.spacer.fill)

  override def onInterrupt(): Boolean =
    cancel()
    true

  override def onStop(): Unit =
    if finished.peek.contains(None) then worker.foreach(_.interrupt())
    val _ = backend.keepInlineRows(1)

  private def cancel(): Unit =
    if finished.peek.isEmpty then
      cancelled.set(true)
      worker.foreach(_.interrupt())
      complete(None)

  private def complete(result: Option[Try[A]]): Unit =
    if finished.peek.isEmpty then finished.set(Some(result))
