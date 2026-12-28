package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Rect, Widget}

/** A raster image rendered with sub-cell block glyphs: defaults to half-block cells (`▀` with the upper pixel as
  * foreground and the lower as background), the universally supported protocol from the reference ecosystems. Pass a
  * finer [[ImageBlitter]] (`Quadrant`, `Sextant`, `Octant`, or `Auto`) for higher spatial resolution. For a picture the
  * terminal draws in real pixels where it can (kitty graphics, iTerm2, Sixel), use [[PixelImage]].
  *
  * `pixels` is row-major RGB; the image is scaled to the render area by nearest-neighbor sampling, preserving nothing
  * but coverage — pre-scale for quality.
  */
final case class Image(
    pixels: Vector[Vector[Color.Rgb]],
    blitter: ImageBlitter = ImageBlitter.HalfBlock,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    val sourceHeight = pixels.size
    val sourceWidth  = pixels.headOption.map(_.size).getOrElse(0)
    if !area.isEmpty && sourceHeight > 0 && sourceWidth > 0 then
      SubCellBlitter.renderRgbRows(pixels, sourceWidth, sourceHeight, area, buffer, blitter)

object Image:

  /** Builds a half-block RGB image from decoded pixels, dropping alpha as the original file loader did. Use
    * `ImageLoader.readPng(path).map(Image.fromRgba)` for native-safe PNG loading, or explicitly import
    * `ImageIoLoader.imageFromFile(path)` for the JVM-only formats formerly loaded by `Image.fromFile`.
    */
  def fromRgba(image: io.worxbend.tui.core.RgbaImage): Image =
    Image(Vector.tabulate(image.height)(y => Vector.tabulate(image.width)(x => image.color(x, y))))
