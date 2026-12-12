package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect}

/** What the terminal is believed to be showing: the frame [[JLine3Backend.draw]] last flushed, kept so the next frame
  * can be sent as a diff against it.
  *
  * One buffer, recycled in place rather than a fresh `snapshot` per frame. Copying into it costs two array copies and
  * no allocation; snapshotting allocated a `Buffer` plus a cell array plus a flag array — 10 000 entries each on a
  * 200x50 screen — on every frame, at the tick rate, all of it immediately garbage.
  *
  * Not thread-safe, and not meant to be: the owning backend keeps it render-thread-private and a thread that disturbs
  * the screen raises a redraw request instead of reaching in here.
  */
private[terminal] final class FrameBaseline:

  private var buffer: Buffer  = Buffer(Rect(0, 0, 0, 0))
  // lazily grown on the first hardware scroll so callers that never scroll pay nothing, and swapped in place with
  // `buffer` on each scroll so repeated scrolls allocate no fresh `Buffer`
  private var scratch: Buffer = Buffer(Rect(0, 0, 0, 0))

  // whether `buffer` describes what is on screen. False before the first frame, and again whenever a frame was
  // composed but could not be written: a baseline that describes a frame the terminal never received would make the
  // next diff skip exactly the cells that are wrong.
  private var valid: Boolean = false

  /** The area of the last flushed frame, or `None` when nothing has been flushed. */
  def area: Option[Rect] = Option.when(valid)(buffer.area)

  /** Whether drawing `next` narrows the last flushed frame, without boxing [[area]] on every frame. */
  def clearsOnShrink(next: Rect): Boolean =
    valid && ScreenReset.clearsOnShrink(buffer.area, next)

  /** How the frame about to be drawn for `next` has to be written: as a diff, or as a full repaint.
    *
    * A resize gives the grid a new shape, and there is nothing to recycle then; otherwise the same grid is reused for
    * the lifetime of the size, and `blank = true` empties it in place — `reset()` produces exactly the all-empty grid a
    * freshly allocated buffer would, without allocating one.
    *
    * Either of those leaves a grid that does *not* describe what the terminal is showing, and that is why the answer is
    * a [[FrameSource]] rather than a buffer. Diffing the new frame against an empty grid emits only its non-blank
    * cells, so a cell that is blank in the new frame is never written and whatever the previous frame left in that
    * column stays on screen. [[FrameSource.RepaintAll]] is the instruction not to make that mistake.
    */
  def prepareFor(next: Rect, blank: Boolean): FrameSource =
    if buffer.area != next then
      buffer = Buffer(next)
      if !scratch.area.isEmpty then scratch = Buffer(Rect(0, 0, 0, 0))
      valid = false
    else if blank then
      buffer.reset()
      valid = false
    if valid then FrameSource.DiffAgainst(buffer) else FrameSource.RepaintAll

  /** Records `frame` as what the terminal is now showing. Call only after the write succeeded.
    *
    * A private copy, so later writes into the caller's buffer cannot corrupt the next diff — the same guarantee
    * `snapshot` gave, without the per-frame allocation.
    */
  def commit(frame: Buffer): Unit =
    buffer.copyFrom(frame)
    valid = true

  /** Shifts the baseline exactly as the terminal just shifted the screen.
    *
    * Otherwise every row of the band reads as changed and the next frame repaints them all, which is the work a scroll
    * exists to avoid. A no-op while the baseline is invalid: before the first frame it describes nothing.
    */
  def shift(region: RowRange, lines: Int, direction: ScrollDirection): Unit =
    if valid && lines > 0 then
      if scratch.area != buffer.area then scratch = Buffer(buffer.area)
      ScrollDirection.shiftInto(scratch, buffer, region, lines, direction)
      val previous = buffer
      buffer = scratch
      scratch = previous

/** What the next frame may be written as, answered by [[FrameBaseline.prepareFor]].
  *
  * A sealed pair rather than a buffer plus a "is this buffer trustworthy" flag, so a caller cannot diff against a grid
  * that no longer describes the screen: the only way to reach a grid at all is through [[DiffAgainst]], which is handed
  * out only while the baseline is known good.
  */
private[terminal] enum FrameSource:

  /** The terminal is showing `previous`, so only the cells that differ from it need writing. */
  case DiffAgainst(previous: Buffer)

  /** Nothing is known about what the terminal is showing — the first frame, a resize, a screen that something else
    * owned in between — so every cell of the new frame is written, blanks included.
    */
  case RepaintAll
