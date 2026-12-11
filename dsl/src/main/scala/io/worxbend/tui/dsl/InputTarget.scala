package io.worxbend.tui.dsl

import io.worxbend.tui.core.Rect

/** One input identity: focus indices and pointer ids may have the same number, but never identify the same node. */
private[dsl] enum InputTarget:
  case Focus(index: Int)
  case Pointer(id: Int)

  def focusIndex: Option[Int] = this match
    case Focus(index) => Some(index)
    case Pointer(_)   => None

/** The last-painted input target under the pointer. `layoutArea` is translated but not clipped: handlers need the
  * control's original origin and size. Eligibility was already checked against its clipped hit area.
  */
private[dsl] final case class MouseHit(target: InputTarget, layoutArea: Rect)

/** Where an input target rendered this frame, and *when* in the frame's paint order it rendered.
  *
  * `sequence` is a counter that [[NodeBounds.recordTarget]] bumps on every recorded area and
  * [[NodeBounds.clearTargets]] resets at the start of each frame. A container paints itself before its children and
  * paints its children in order, so a larger `sequence` means "painted later", and on a terminal — where every cell
  * holds exactly one character — painted later means painted *over*. That makes the greatest sequence covering a cell
  * the thing the user actually sees there, which is the rule [[FocusTracker.hitTest]] resolves a click by.
  */
private[dsl] final case class PaintedArea(
    layoutArea: Rect,
    hitArea: Rect,
    sequence: Int,
    passThrough: Boolean = false,
    key: Option[String] = None,
    wheelPassThrough: Boolean = false,
)
