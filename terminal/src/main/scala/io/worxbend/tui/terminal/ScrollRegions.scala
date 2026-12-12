package io.worxbend.tui.terminal

import io.worxbend.tui.core.Size

import org.jline.terminal.Terminal

/** Hardware scroll regions for [[JLine3Backend]]: confining scrolling to a band of rows (DECSTBM), scrolling the band,
  * and releasing the region again.
  *
  * The release is not deferred to teardown: a region left set makes every later scroll — this app's, and the user's
  * shell after it exits — refuse to touch the rest of the screen.
  *
  * The diff baseline is shifted to match, so the next frame writes only the rows the scroll newly exposed. That shift
  * is the entire saving. Without it the following frame would find every row of the band changed and repaint the lot,
  * which is the work a scroll exists to avoid.
  *
  * Render thread only: the baseline shift touches the render-thread-private [[FrameBaseline]]. `emit` is the backend's
  * monitored, flushing write, injected the way [[TitleStack]] receives it, so the sequence goes out under the
  * `screenOwnership` monitor like every other write and this class owns no writer of its own.
  */
private[terminal] final class ScrollRegions(
    emit: String => Unit,
    terminal: Terminal,
    baseline: FrameBaseline,
):

  /** Confines scrolling to `region`, scrolls it by `lines` in `direction`, and releases the region again.
    *
    * A region reaching past the bottom of the terminal is refused rather than clamped: clamping would scroll a band the
    * caller did not name, and the wrong rows moving is far harder to notice than a rejected call. `lines <= 0` is a
    * successful no-op, so a caller computing a delta needs no guard.
    *
    * `beforeScroll` runs only once the scroll is certain to be attempted — never for a no-op or a refused region — so
    * work that exists only to survive the move (taking kitty pictures down) is not done for a scroll that never
    * happens. Its failure aborts the scroll.
    */
  def scroll(
      region: RowRange,
      lines: Int,
      direction: ScrollDirection,
      beforeScroll: () => Either[BackendError, Unit],
  ): Either[BackendError, Unit] =
    if lines <= 0 then Right(())
    else
      for
        terminalSize <- Backend.attempt(Backend.sizeOf(terminal))
        _            <- ScrollRegions.fits(region, terminalSize)
        _            <- beforeScroll()
        _            <- Backend.attempt(emitScroll(region, lines, direction))
      yield ()

  private def emitScroll(region: RowRange, lines: Int, direction: ScrollDirection): Unit =
    emit(
      AnsiSequences.setScrollRegion(region.top, region.bottom) +
        ScrollDirection.sequence(direction, lines) +
        AnsiSequences.ResetScrollRegion
    )
    baseline.shift(region, lines, direction)

private[terminal] object ScrollRegions:

  /** Refuses a region that reaches past the bottom of a terminal of `terminalSize`.
    *
    * One owner for the check and its wording, shared with [[HeadlessBackend]], so a headless test is refused exactly
    * where a real terminal would be and reaches the same repaint fallback.
    */
  def fits(region: RowRange, terminalSize: Size): Either[BackendError, Unit] =
    if region.height < 2 then
      Left(BackendError.UnsupportedTerminal(s"row range $region needs at least 2 rows for a terminal scroll region"))
    else if region.bottom >= terminalSize.height then
      Left(BackendError.UnsupportedTerminal(s"row range $region does not fit a terminal of $terminalSize"))
    else Right(())
