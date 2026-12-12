package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Color, Rect, Style, Widget}

/** A raster image rendered with half-block cells: every terminal cell shows two vertical pixels (`▀` with the upper
  * pixel as foreground and the lower as background), the universally supported protocol from the reference ecosystems.
  * For a picture the terminal draws in real pixels where it can (kitty graphics, iTerm2), use [[PixelImage]].
  *
  * `pixels` is row-major RGB; the image is scaled to the render area by nearest-neighbor sampling, preserving nothing
  * but coverage — pre-scale for quality.
  */
final case class Image(pixels: Vector[Vector[Color.Rgb]]) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    val sourceHeight = pixels.size
    val sourceWidth  = pixels.headOption.map(_.size).getOrElse(0)
    if !area.isEmpty && sourceHeight > 0 && sourceWidth > 0 then
      val targetRows = area.height.toLong * 2L // two pixels per cell vertically
      val startX     = math.max(area.x.toLong, buffer.area.x.toLong)
      val endX       = math.min(
        math.min(area.x.toLong + area.width, buffer.area.x.toLong + buffer.area.width),
        Int.MaxValue.toLong + 1L,
      )
      val startY     = math.max(area.y.toLong, buffer.area.y.toLong)
      val endY       = math.min(
        math.min(area.y.toLong + area.height, buffer.area.y.toLong + buffer.area.height),
        Int.MaxValue.toLong + 1L,
      )
      var y          = startY
      while y < endY do
        val row = y - area.y.toLong
        var x   = startX
        while x < endX do
          val col   = x - area.x.toLong
          val upper = sample(col, row * 2L, area.width, targetRows, sourceWidth, sourceHeight)
          val lower = sample(col, row * 2L + 1L, area.width, targetRows, sourceWidth, sourceHeight)
          buffer.set(x.toInt, y.toInt, Cell("▀", Style(fg = Some(upper), bg = Some(lower))))
          x += 1L
        y += 1L

  private def sample(
      column: Long,
      row: Long,
      targetWidth: Int,
      targetHeight: Long,
      sourceWidth: Int,
      sourceHeight: Int,
  ): Color.Rgb =
    // the products run in Long: a source a few million pixels long times a few hundred cells is past Int.MaxValue
    val sourceY   = math.min(sourceHeight - 1L, row * sourceHeight / targetHeight).toInt
    val sourceRow = pixels(sourceY)
    // `sourceWidth` comes from the first row only, so a ragged `pixels` would index past a shorter row
    if sourceRow.isEmpty then Color.Rgb(0, 0, 0)
    else sourceRow(math.min(sourceRow.size - 1L, column * sourceWidth / targetWidth).toInt)

object Image:

  /** Builds a half-block RGB image from decoded pixels, dropping alpha as the original file loader did. Use
    * `ImageLoader.readPng(path).map(Image.fromRgba)` for native-safe PNG loading, or explicitly import
    * `ImageIoLoader.imageFromFile(path)` for the JVM-only formats formerly loaded by `Image.fromFile`.
    */
  def fromRgba(image: io.worxbend.tui.core.RgbaImage): Image =
    Image(Vector.tabulate(image.height)(y => Vector.tabulate(image.width)(x => image.color(x, y))))
