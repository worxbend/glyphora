package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, GlyphSupport, GraphicPayload, Measured, Rect, RgbaImage, Widget}

/** How a [[PixelImage]] fits its picture into the area it is given. */
enum ImageFit:

  /** The largest box with the picture's own shape, centred in the area — nothing is distorted. */
  case Contain

  /** The whole area, whatever its shape — the picture is stretched to fill it. */
  case Stretch

/** The appearance knobs of a [[PixelImage]]. `PixelImageOptions()` is the widget its bare constructor draws.
  *
  * @param fit
  *   how the picture fits the area; see [[ImageFit]].
  * @param cellAspect
  *   how many times taller than wide one terminal cell is, used to keep the picture's shape under [[ImageFit.Contain]].
  *   Two is what nearly every monospace font gives; a widget cannot ask the terminal, because widgets never see one.
  * @param background
  *   the colour translucent pixels are blended over in the sub-cell fallback. A picture protocol blends over the real
  *   cells instead.
  * @param blitter
  *   the sub-cell glyph mode used for the non-graphics fallback; defaults to [[ImageBlitter.HalfBlock]] for universal
  *   block support.
  */
final case class PixelImageOptions(
    fit: ImageFit = ImageFit.Contain,
    cellAspect: Double = 2.0,
    background: Color.Rgb = Color.Rgb(0, 0, 0),
    blitter: ImageBlitter = ImageBlitter.HalfBlock,
)

/** A picture drawn by the terminal itself — the kitty graphics protocol, iTerm2 inline images, or DEC Sixel — with a
  * sub-cell block rendering in the cells for every terminal that supports none of them.
  *
  * Rendering does two things, in this order: it draws the fallback via [[SubCellBlitter]] (defaulting to half-blocks:
  * two pixels per cell, `▀` with the upper pixel as foreground and the lower as background, as the [[Image]] widget
  * does), then places the picture over those same cells with [[io.worxbend.tui.core.Buffer.placeGraphic]]. Which one
  * the user sees is the backend's decision, made from what the terminal answered at start-up: a terminal that draws
  * pictures gets the picture and the fallback cells are never flushed; any other terminal gets the fallback as ordinary
  * text. Something drawn over the picture later in the frame — a popup, a menu — takes the picture down until it goes
  * away again.
  *
  * The widget is backend-agnostic and immutable. `image` should be shared between frames rather than rebuilt: the
  * terminal caches each picture's encoding by value, and an unchanged picture in an unchanged box sends nothing.
  *
  * Measured under [[ImageFit.Contain]]: it knows how many rows a width needs to keep the picture's shape, and the
  * reverse. A stretched picture fits whatever it is given, so it cannot say.
  */
final case class PixelImage(image: RgbaImage, options: PixelImageOptions = PixelImageOptions())
    extends Widget
    with Measured:

  def render(area: Rect, buffer: Buffer): Unit = render(area, buffer, None)

  /** [[render]] with the picture already encoded for the terminal's image protocol, handed on to the backend with the
    * placement so the frame does no encoding — see [[io.worxbend.tui.core.GraphicPayload]].
    */
  def render(area: Rect, buffer: Buffer, payload: Option[GraphicPayload]): Unit =
    val box = boxIn(area)
    if !box.isEmpty then
      drawFallback(box, buffer)
      buffer.placeGraphic(box, image, payload)

  /** The sub-cell rendering alone, with no picture placed — what a caller shows while the picture is still being
    * encoded elsewhere.
    */
  def renderFallback(area: Rect, buffer: Buffer): Unit =
    val box = boxIn(area)
    if !box.isEmpty then drawFallback(box, buffer)

  override def heightAt(width: Int): Option[Int] =
    if options.fit == ImageFit.Stretch || width <= 0 then None
    else Some(SubCellBlitter.rowsFor(width, image.width, image.height, options.cellAspect))

  override def widthAt(height: Int): Option[Int] =
    if options.fit == ImageFit.Stretch || height <= 0 then None
    else Some(SubCellBlitter.columnsFor(height, image.width, image.height, options.cellAspect))

  private def boxIn(area: Rect): Rect =
    SubCellBlitter.boxIn(area, image.width, image.height, options.fit, options.cellAspect)

  private def drawFallback(box: Rect, buffer: Buffer): Unit =
    SubCellBlitter.renderBox(image, box, buffer, options.blitter, Some(options.background), GlyphSupport.Full)
