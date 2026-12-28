package io.worxbend.tui.zio

/** Lifecycle state of a view-scoped `ZStream` subscription, preserving the most recent emitted value across transitions
  * so the UI can keep rendering stale data while running, after completion, or after failure.
  */
enum StreamStatus[+A]:
  case Idle
  case Running(latest: Option[A])
  case Failed(error: Throwable, latest: Option[A])
  case Completed(latest: Option[A])

  /** The most recent emitted element, if any has arrived. */
  def latestOption: Option[A] = this match
    case Idle              => None
    case Running(latest)   => latest
    case Failed(_, latest) => latest
    case Completed(latest) => latest

  /** `true` while the underlying stream fiber is actively running. */
  def isRunning: Boolean = this match
    case Running(_) => true
    case _          => false

  /** The terminal failure, if the stream failed with a single non-fatal typed failure. */
  def errorOption: Option[Throwable] = this match
    case Failed(error, _) => Some(error)
    case _                => None
