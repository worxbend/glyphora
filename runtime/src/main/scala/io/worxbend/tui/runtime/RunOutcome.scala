package io.worxbend.tui.runtime

import io.worxbend.tui.terminal.BackendError

import scala.util.control.NonFatal

/** Failure bookkeeping for one registered run, confined to its owner thread. Resource acquisition, release order and
  * the final queued-work drain remain with the runner; this state only records their outcomes.
  */
private[runtime] final class RunOutcome:
  private var result: Either[RunnerError, Unit] = Right(())
  private var thrown: Option[Throwable]         = None

  def recordResult(value: Either[RunnerError, Unit]): Unit = result = value

  /** A non-fatal reporter failure attaches to an earlier result or escapes a clean run. A fatal execution/final-drain
    * failure always escapes, retaining the earlier primary throwable when one exists.
    */
  def recordEscaping(error: Throwable): Unit =
    if NonFatal(error) then
      result match
        case Left(primary) => primary.addCleanupFailure(error)
        case Right(())     => thrown = Some(error)
    else
      result.left.foreach(primary => primary.primaryThrowable.foreach(Cleanup.suppress(error, _)))
      thrown = Some(error)

  /** Unlike a fatal execution/final-drain failure, a fatal cleanup failure attaches to an earlier Left. Only a clean
    * run promotes it to an escaping throwable. Preserve flattened cleanup secondaries only for a returned error.
    */
  def recordCleanup(error: Throwable): Unit =
    thrown match
      case Some(primary) => Cleanup.suppress(primary, error)
      case None          =>
        result match
          case Left(primary) =>
            primary.addCleanupFailure(error)
            error.getSuppressed.foreach(primary.addCleanupFailure)
          case Right(())     =>
            if NonFatal(error) then
              val primary = RunnerError.Handler(error)
              error.getSuppressed.foreach(primary.addCleanupFailure)
              result = Left(primary)
            else thrown = Some(error)

  def recordBackendClose(closed: Either[BackendError, Unit]): Unit =
    closed match
      case Left(error) =>
        if result.isRight && thrown.isEmpty then
          val primary = RunnerError.Backend(error)
          error match
            case BackendError.Io(cause) => cause.getSuppressed.foreach(primary.addCleanupFailure)
            case _                      => ()
          result = Left(primary)
        else
          val cause = error match
            case BackendError.Io(primary) => primary
            case _                        => IllegalStateException(error.message)
          recordCleanup(cause)
      case Right(())   => ()

  def finalResult: Either[RunnerError, Unit] =
    thrown.foreach(error => throw error)
    result
