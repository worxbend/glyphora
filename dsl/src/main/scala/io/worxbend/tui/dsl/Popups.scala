package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Buffer, Rect}

/** Placement and floating for the popups the dsl nodes draw over the frame — dropdown lists, toolbar overflow, menus —
  * so a fix to where a popup goes is made once. Render-thread only, like the frame coordinates it reads.
  */
private[dsl] object Popups:

  /** Hands each scrim (with its screen rectangle) and then `popup` to the frame root, `popup` at `screenTarget` (screen
    * coordinates) — or, outside a frame, paints the popup in place. `area` is the local area of the node doing the
    * floating, whose screen placement gives the shift back to the local coordinates [[PortalQueue.offer]] expects.
    */
  def float(area: Rect, buffer: Buffer, screenTarget: Rect, scrims: Seq[(Element, Rect)], popup: Element): Unit =
    val screen = FrameCoordinates.translate(area)
    val shiftX = screen.x - area.x
    val shiftY = screen.y - area.y
    if PortalQueue.isCollecting then
      scrims.foreach((scrim, rect) =>
        if !rect.isEmpty then PortalQueue.offer(rect.offset(-shiftX, -shiftY), scrim, scrim.props.zIndex)
      )
      PortalQueue.offer(screenTarget.offset(-shiftX, -shiftY), popup, popup.props.zIndex)
    else popup.widget.render(screenTarget.offset(-shiftX, -shiftY), buffer)

  /** The frame a node floating a popup is drawn in: the host's boundary, or — outside a host — a generous stand-in. */
  def frame(area: Rect, fallbackHeight: Int): Rect =
    val screen = FrameCoordinates.translate(area)
    FrameCoordinates.frameBoundary.getOrElse(Rect(screen.x, screen.y, math.max(area.width, 80), fallbackHeight))

  /** A popup `rows` tall and `widthCols` wide at column `x`, under the one-row `screen` anchor — or above it when
    * `frame` has less room below than the popup needs and more above — clipped to the room on the chosen side. All
    * screen coordinates; the result is empty when the chosen side has no room.
    */
  def placeVertically(
      screen: Rect,
      frame: Rect,
      x: Int,
      widthCols: Int,
      rows: Int,
      placement: PopoverPlacement = PopoverPlacement.Auto,
  ): Rect =
    placeAround(screen.y, screen.y + 1, frame, x, widthCols, rows, placement)

  /** Same as [[placeVertically]] for an anchor that may span multiple rows (`screen.y` until `screen.bottom`). */
  def placeAroundAnchor(
      screen: Rect,
      frame: Rect,
      x: Int,
      widthCols: Int,
      rows: Int,
      placement: PopoverPlacement = PopoverPlacement.Auto,
  ): Rect =
    placeAround(screen.y, screen.bottom, frame, x, widthCols, rows, placement)

  private def placeAround(
      anchorTop: Int,
      anchorBottom: Int,
      frame: Rect,
      x: Int,
      widthCols: Int,
      rows: Int,
      placement: PopoverPlacement,
  ): Rect =
    val below      = math.max(0, frame.bottom - anchorBottom)
    val above      = math.max(0, anchorTop - frame.y)
    val opensBelow = placement match
      case PopoverPlacement.Below => true
      case PopoverPlacement.Above => false
      case PopoverPlacement.Auto  => below >= rows || below >= above
    val height     = math.min(rows, if opensBelow then below else above)
    Rect(x, if opensBelow then anchorBottom else anchorTop - height, widthCols, math.max(0, height))
