package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size

/** A coarse width band for a terminal, the vocabulary [[Element.responsive]] and [[TuiApp.breakpoint]] branch on.
  *
  * Bands are width-only and cumulative: `Medium` means "at least 80 columns", not "exactly 80 to 119". Height is left
  * out deliberately — a `Size => Element` builder still sees both axes, and short-but-wide terminals want a different
  * decision than narrow ones, so folding both into one band would hide the distinction rather than name it.
  *
  * The thresholds are the ones terminals actually cluster around: 80 columns is the historical default, 120 the common
  * width of a maximized modern window, and anything under 60 is a split pane or a phone-sized SSH session.
  */
enum Breakpoint:
  /** Under 60 columns — a split pane or a phone. Expect to drop everything but one column of content. */
  case XSmall

  /** 60 to 79 columns — a narrow window. Sidebars usually have to go. */
  case Small

  /** 80 to 119 columns — the classic terminal. */
  case Medium

  /** 120 columns or wider — a maximized window; room for a sidebar, a detail pane, and charts. */
  case Large

  /** Whether this band is `other` or wider — `if breakpoint.atLeast(Breakpoint.Medium) then …`. */
  def atLeast(other: Breakpoint): Boolean = ordinal >= other.ordinal

  /** Whether this band is narrower than `other`. */
  def isBelow(other: Breakpoint): Boolean = ordinal < other.ordinal

object Breakpoint:

  /** The band `size` falls in, by width alone. */
  def of(size: Size): Breakpoint = ofWidth(size.width)

  def ofWidth(width: Int): Breakpoint =
    if width < 60 then Breakpoint.XSmall
    else if width < 80 then Breakpoint.Small
    else if width < 120 then Breakpoint.Medium
    else Breakpoint.Large
