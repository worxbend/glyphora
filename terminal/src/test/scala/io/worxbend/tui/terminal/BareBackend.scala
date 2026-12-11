package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Event, Size}

import scala.concurrent.duration.Duration

/** A [[Backend]] that overrides only the trait's abstract members, so every defaulted one is the trait's own.
  *
  * Building one is the compile-time half of the trait's non-breaking promise: a backend written before an optional
  * operation existed still compiles, and if that operation ever became abstract this class stops compiling. `size`
  * answers `reportedSize`; every other abstract member succeeds and does nothing. Single-threaded test double.
  */
private[terminal] class BareBackend(reportedSize: Either[BackendError, Size] = Right(Size(10, 3))) extends Backend:
  def size: Either[BackendError, Size]                                  = reportedSize
  def draw(buffer: Buffer): Either[BackendError, Unit]                  =
    val _ = buffer
    Right(())
  def enableRawMode(): Either[BackendError, Unit]                       = Right(())
  def disableRawMode(): Either[BackendError, Unit]                      = Right(())
  def enterAlternateScreen(): Either[BackendError, Unit]                = Right(())
  def leaveAlternateScreen(): Either[BackendError, Unit]                = Right(())
  def enableMouseCapture(): Either[BackendError, Unit]                  = Right(())
  def disableMouseCapture(): Either[BackendError, Unit]                 = Right(())
  def hideCursor(): Either[BackendError, Unit]                          = Right(())
  def showCursor(): Either[BackendError, Unit]                          = Right(())
  def readEvent(timeout: Duration): Either[BackendError, Option[Event]] =
    val _ = timeout
    Right(None)
  def close(): Either[BackendError, Unit]                               = Right(())
