package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Buffer, Position, Rect}
import io.worxbend.tui.terminal.{Backend, BackendError}

/** Composes one frame into a [[Buffer]] and hands it to the backend to flush, for the lifetime of one
  * [[TerminalRunner]] loop.
  *
  * This exists to own the buffer-reuse policy in one place. The backend diffs each frame against the one it last
  * flushed, so nothing is gained by allocating a fresh buffer per frame — the previous one is cleared and reused for as
  * long as the terminal keeps the same size, and only a resize forces a new allocation.
  *
  * Confined to the render thread, which is where the loop calls it; the cached buffer needs no synchronisation.
  */
private[runtime] final class FrameComposer(
    backend: Backend,
    render: Frame => Unit,
    onFrame: Option[CompletedFrame => Unit],
    viewport: Viewport,
    onFrameTiming: Option[FrameTiming => Unit],
    nanoTime: () => Long,
):

  private var frameBuffer: Option[Buffer] = None
  private var composed: Long              = 0L

  /** Where the cursor was left after the previous frame; `None` means hidden, which is how `setup()` leaves it. */
  private var shownCursor: Option[Position] = None

  /** The last flushed frame, kept only while a recording has `FrameDrawn` enabled, for its dirty-cell count. */
  private var lastDrawn: Option[Buffer] = None

  /** Asks the backend for the current size, composes the frame into the (reused or freshly sized) buffer and flushes
    * it. A failure at either backend call is returned rather than thrown, for the loop to record.
    */
  def compose(): Either[BackendError, Unit] =
    val compositionStarted = stamp()
    val drawn              = FrameDrawnEvent()
    val recorded           = drawn.isEnabled
    if recorded then drawn.begin()
    backend.size.flatMap { size =>
      val area        = viewport.areaIn(size)
      val buffer      = bufferFor(area)
      val frame       = Frame(area, buffer, nextFrameNumber())
      render(frame)
      val drawStarted = stamp()
      backend.draw(buffer).flatMap { _ =>
        if recorded then recordDrawn(drawn, frame.count, buffer) else lastDrawn = None
        val observerStarted = stamp()
        val observerEnded   = observe(buffer, area, frame.count, observerStarted)
        placeCursor(frame.declaredCursor)
          .map(_ => reportTiming(frame.count, compositionStarted, drawStarted, observerStarted, observerEnded))
      }
    }

  /** The cached buffer, cleared, while the area is unchanged; a fresh one after a resize. */
  private def bufferFor(area: Rect): Buffer =
    val buffer = frameBuffer.filter(_.area == area).getOrElse(Buffer(area))
    buffer.reset()
    frameBuffer = Some(buffer)
    buffer

  /** Spends the next frame number, wrapping to 0 past `Long.MaxValue`.
    *
    * The number is spent before the flush: the first frame an app sees is 0, and a frame whose `draw` fails still used
    * its number. Rolling it back on a failed draw would hand two different frames the same number, which is worse for a
    * debug label than a gap in the sequence.
    */
  private def nextFrameNumber(): Long =
    val count = composed
    composed = if composed == Long.MaxValue then 0L else composed + 1L
    count

  /** Hands the flushed frame to the observer; answers the stamp taken after it, or `observerStarted` when none is set.
    *
    * Only a flushed frame is a completed one, so the observer runs after a successful draw and never before it.
    */
  private def observe(buffer: Buffer, area: Rect, count: Long, observerStarted: Long): Long =
    onFrame match
      case Some(observer) =>
        observer(CompletedFrame(buffer.snapshot, area, count))
        stamp()
      case None           => observerStarted

  private def reportTiming(
      count: Long,
      compositionStarted: Long,
      drawStarted: Long,
      observerStarted: Long,
      observerEnded: Long,
  ): Unit =
    onFrameTiming.foreach(observer =>
      observer(
        FrameTiming(
          count,
          drawStarted - compositionStarted,
          observerStarted - drawStarted,
          observerEnded - observerStarted,
        )
      )
    )

  private def recordDrawn(drawn: FrameDrawnEvent, count: Long, buffer: Buffer): Unit =
    drawn.end()
    drawn.frame = count
    drawn.dirtyCells = JfrEvents.dirtyCells(lastDrawn, buffer)
    drawn.commit()
    lastDrawn = Some(buffer.snapshot)

  /** No profiling clock reads on the default path; tick scheduling owns its separate reads. */
  private def stamp(): Long = if onFrameTiming.isDefined then nanoTime() else 0L

  /** Puts the physical cursor where the frame asked for it, or hides it when the frame asked for nothing.
    *
    * Runs after the flush, never before: the diff leaves the cursor wherever the last changed cell was, so placing it
    * first would place it and then move it away again. Position first and *then* show, so the cursor is never briefly
    * visible at its stale spot.
    *
    * Every draw may move the physical cursor, even when the declaration is unchanged. Restore its position after every
    * draw; deduplicate visibility separately so a steady caret is not repeatedly shown.
    */
  private def placeCursor(requested: Option[Position]): Either[BackendError, Unit] =
    val visibilityChanged = requested.isDefined != shownCursor.isDefined
    requested match
      case Some(position) =>
        backend.setCursorPosition(position).flatMap { _ =>
          val result = if visibilityChanged then backend.showCursor() else Right(())
          result.map { _ => shownCursor = requested }
        }
      case None           =>
        val result = if visibilityChanged then backend.hideCursor() else Right(())
        result.map { _ => shownCursor = None }
