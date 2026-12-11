package io.worxbend.tui.runtime

/** Collects the failures of bodies queued onto the render thread during a single [[TerminalRunner.run]].
  *
  * Recording rather than rethrowing is the whole point: absorbing a throwing continuation keeps the loop running, and
  * the failures are reported once the app has exited rather than tearing it down mid-frame. Every failure is counted,
  * and every one up to [[MaxSuppressedTaskFailures]] keeps its own stack trace — a continuation that throws on every
  * tick must not report as a single incident, which is the silent-failure mode this default exists to avoid in the
  * first place.
  *
  * An instance is owned by the `run` that created it and is touched only from the render thread, so its state needs no
  * volatile and no lock.
  */
private[runtime] final class QueuedTaskFailureRecorder extends RenderTaskErrorHandler:

  /** How many queued-task throwables past the first keep their own stack trace on the reported failure. Bounded because
    * a long-lived app can fail on every tick; the reported count stays exact regardless.
    */
  private val MaxSuppressedTaskFailures: Int = 16

  private var firstFailure: Option[Throwable] = None
  private var failureCount                    = 0

  def handle(error: Throwable): Unit =
    failureCount += 1
    firstFailure match
      case None        => firstFailure = Some(error)
      case Some(first) =>
        // `addSuppressed(self)` throws, and a cached throwable rethrown every tick is exactly the shape that hits it
        if !(first eq error) && first.getSuppressed.length < MaxSuppressedTaskFailures then first.addSuppressed(error)

  /** What the run reports: the throwable that started it plus the exact total, or `None` when nothing failed. */
  def collected: Option[QueuedTaskFailures] = firstFailure.map(QueuedTaskFailures(_, failureCount))
