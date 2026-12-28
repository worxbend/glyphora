package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Cell, Color, GlyphSupport, Rect, RgbaImage, Style}

/** Sub-cell glyph mode for raster image rendering ([[Image]] and [[PixelImage]] fallback).
  *
  * Higher-resolution modes pack more sub-pixels into each terminal cell using the block tables already owned by
  * [[SubCell]], degrading automatically under [[GlyphSupport]].
  */
enum ImageBlitter:

  /** Picks the best blitter for the terminal's [[GlyphSupport]] rung: [[Sextant]] under
    * [[io.worxbend.tui.core.GlyphSupport.Full]], [[Quadrant]] under [[io.worxbend.tui.core.GlyphSupport.BoxDrawing]],
    * and an ASCII density ramp under [[io.worxbend.tui.core.GlyphSupport.Ascii]].
    */
  case Auto

  /** 1×2 sub-pixels per cell (`▀` with upper foreground and lower background). Universal block support. */
  case HalfBlock

  /** 2×2 sub-pixels per cell (Unicode block quadrants, `U+2596`–`U+259F`). */
  case Quadrant

  /** 2×3 sub-pixels per cell (Unicode 13 legacy-computing sextants, `U+1FB00`–`U+1FB3B`). */
  case Sextant

  /** 2×4 sub-pixels per cell (Unicode 16 legacy-computing octants, `U+1CD00`–`U+1CDE5`). */
  case Octant

  /** Resolves this blitter against `support`, returning `None` when only pure ASCII density glyphs are allowed. */
  private[widgets] def resolve(support: GlyphSupport): Option[CanvasResolution] =
    support match
      case GlyphSupport.Ascii      => None
      case GlyphSupport.BoxDrawing =>
        this match
          case ImageBlitter.HalfBlock => Some(CanvasResolution.HalfBlock)
          case _                      => Some(CanvasResolution.Quadrant)
      case GlyphSupport.Full       =>
        this match
          case ImageBlitter.Auto      => Some(CanvasResolution.Sextant)
          case ImageBlitter.HalfBlock => Some(CanvasResolution.HalfBlock)
          case ImageBlitter.Quadrant  => Some(CanvasResolution.Quadrant)
          case ImageBlitter.Sextant   => Some(CanvasResolution.Sextant)
          case ImageBlitter.Octant    => Some(CanvasResolution.Octant)

/** Renders raster pixels into terminal cells using two-color sub-cell block glyphs (`HalfBlock`, `Quadrant`, `Sextant`,
  * `Octant`), degrading automatically under [[GlyphSupport]].
  *
  * Reuses [[SubCell]]'s Unicode glyph tables and bit layouts directly so there is a single source of truth for block
  * code points. All coordinate scaling runs in `Long` (falling back to `BigInt` only when a clipped rect near
  * `Int.MaxValue` would overflow `Long`), and per-tile scratch arrays are allocated once per render call.
  */
object SubCellBlitter:

  /** Opacity cutoff (`alpha >= AlphaThreshold` is opaque; below it is transparent when no background is given). */
  val AlphaThreshold: Int = 128

  private val MaxTilePixels: Int = 8 // Octant is 2x4

  /** Pure ASCII density ramp (all code points in `0x20..0x7e`), ordered dark to bright. */
  private val AsciiRamp: Vector[String] = Vector(" ", ".", ":", "-", "=", "+", "*", "#", "%", "@")

  /** Unboxed per-pixel sampler returning packed `0xAARRGGBB`. */
  private trait PixelSampler:
    def sample(col: Long, row: Long, targetWidth: Long, targetHeight: Long): Int

  /** Draws `image` stretched across `area` of `buffer` using `blitter` and `glyphSupport`. Pixels with `alpha < 128`
    * are treated as transparent, leaving the underlying cell background intact.
    */
  def render(
      image: RgbaImage,
      area: Rect,
      buffer: Buffer,
      blitter: ImageBlitter = ImageBlitter.Auto,
      glyphSupport: GlyphSupport = GlyphSupport.Full,
  ): Unit =
    if !area.isEmpty && image.width > 0 && image.height > 0 then
      renderBox(image, area, buffer, blitter, background = None, glyphSupport = glyphSupport)

  /** Draws `image` fitted inside `area` of `buffer` according to `options` (`fit`, `cellAspect`, `background`,
    * `blitter`) and `glyphSupport`.
    */
  def renderFitted(
      image: RgbaImage,
      area: Rect,
      buffer: Buffer,
      options: PixelImageOptions,
      glyphSupport: GlyphSupport = GlyphSupport.Full,
  ): Unit =
    val box = boxIn(area, image.width, image.height, options.fit, options.cellAspect)
    if !box.isEmpty && image.width > 0 && image.height > 0 then
      renderBox(image, box, buffer, options.blitter, Some(options.background), glyphSupport)

  /** Draws `image` across an already-fitted `box` of `buffer`. */
  private[widgets] def renderBox(
      image: RgbaImage,
      box: Rect,
      buffer: Buffer,
      blitter: ImageBlitter,
      background: Option[Color.Rgb],
      glyphSupport: GlyphSupport,
  ): Unit =
    val visible = box.intersection(buffer.area)
    if !visible.isEmpty && image.width > 0 && image.height > 0 then
      val sampler = rgbaSampler(image, background)
      blitVisible(box, visible, buffer, sampler, blitter, glyphSupport)

  /** Draws row-major RGB pixels (for [[Image]]) into `area` of `buffer` without copying into an [[RgbaImage]]. */
  private[widgets] def renderRgbRows(
      pixels: Vector[Vector[Color.Rgb]],
      sourceWidth: Int,
      sourceHeight: Int,
      area: Rect,
      buffer: Buffer,
      blitter: ImageBlitter,
      glyphSupport: GlyphSupport = GlyphSupport.Full,
  ): Unit =
    val visible = area.intersection(buffer.area)
    if !visible.isEmpty && sourceWidth > 0 && sourceHeight > 0 then
      val sampler = rgbRowsSampler(pixels, sourceHeight)
      blitVisible(area, visible, buffer, sampler, blitter, glyphSupport)

  /** Where a picture of `(imageWidth, imageHeight)` sits inside `area` under `fit` and `cellAspect`. */
  private[widgets] def boxIn(
      area: Rect,
      imageWidth: Int,
      imageHeight: Int,
      fit: ImageFit,
      cellAspect: Double,
  ): Rect =
    if area.isEmpty || imageWidth <= 0 || imageHeight <= 0 then Rect(area.x, area.y, 0, 0)
    else
      fit match
        case ImageFit.Stretch => area
        case ImageFit.Contain =>
          val tall            = rowsFor(area.width, imageWidth, imageHeight, cellAspect)
          val (columns, rows) =
            if tall <= area.height then (area.width, tall)
            else (math.min(area.width, columnsFor(area.height, imageWidth, imageHeight, cellAspect)), area.height)
          Rect(area.x + (area.width - columns) / 2, area.y + (area.height - rows) / 2, columns, rows)

  /** The rows that keep a picture's shape at `columns` wide, saturated to `1..Int.MaxValue`. */
  private[widgets] def rowsFor(columns: Int, imageWidth: Int, imageHeight: Int, cellAspect: Double): Int =
    saturatedCells(columns.toDouble * imageHeight / imageWidth / safeAspect(cellAspect))

  /** The columns that keep a picture's shape at `rows` tall, saturated to `1..Int.MaxValue`. */
  private[widgets] def columnsFor(rows: Int, imageWidth: Int, imageHeight: Int, cellAspect: Double): Int =
    saturatedCells(rows.toDouble * safeAspect(cellAspect) * imageWidth / imageHeight)

  private def safeAspect(cellAspect: Double): Double =
    if cellAspect > 0 && !cellAspect.isInfinite then cellAspect else 2.0

  private def saturatedCells(cells: Double): Int =
    math.max(1L, math.min(Int.MaxValue.toLong, math.round(cells))).toInt

  private def blitVisible(
      box: Rect,
      visible: Rect,
      buffer: Buffer,
      sampler: PixelSampler,
      blitter: ImageBlitter,
      glyphSupport: GlyphSupport,
  ): Unit =
    val rs   = new Array[Int](MaxTilePixels)
    val gs   = new Array[Int](MaxTilePixels)
    val bs   = new Array[Int](MaxTilePixels)
    val as   = new Array[Int](MaxTilePixels)
    val bits = new Array[Int](MaxTilePixels)
    blitter.resolve(glyphSupport) match
      case None             => blitAscii(box, visible, buffer, sampler, rs, gs, bs, as)
      case Some(resolution) => blitBlock(box, visible, buffer, sampler, resolution, rs, gs, bs, as, bits)

  private def blitAscii(
      box: Rect,
      visible: Rect,
      buffer: Buffer,
      sampler: PixelSampler,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      as: Array[Int],
  ): Unit =
    val targetWidth  = box.width.toLong
    val targetHeight = box.height.toLong * 2L
    var y            = visible.y
    while y < visible.bottom do
      val baseRow = (y.toLong - box.y) * 2L
      var x       = visible.x
      while x < visible.right do
        val col         = x.toLong - box.x
        val opaqueCount = sampleTile(sampler, col, baseRow, targetWidth, targetHeight, 1, 2, rs, gs, bs, as)
        if opaqueCount > 0 then
          val avg  = averageOpaque(2, rs, gs, bs, as, opaqueCount)
          val luma = (2126 * avg.r + 7152 * avg.g + 722 * avg.b) / 10000
          val idx  = math.min(AsciiRamp.size - 1, luma * AsciiRamp.size / 256)
          buffer.set(x, y, Cell(AsciiRamp(idx), Style(fg = Some(avg))))
        x += 1
      y += 1

  private def blitBlock(
      box: Rect,
      visible: Rect,
      buffer: Buffer,
      sampler: PixelSampler,
      resolution: CanvasResolution,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      as: Array[Int],
      bits: Array[Int],
  ): Unit =
    val (tileWidth, tileHeight) = SubCell.dotsPerCell(resolution)
    val tileCount               = tileWidth * tileHeight
    val targetWidth             = box.width.toLong * tileWidth
    val targetHeight            = box.height.toLong * tileHeight
    var i                       = 0
    while i < tileCount do
      bits(i) = SubCell.bitFor(resolution, i % tileWidth, i / tileWidth)
      i += 1
    var y                       = visible.y
    while y < visible.bottom do
      val baseRow = (y.toLong - box.y) * tileHeight
      var x       = visible.x
      while x < visible.right do
        val baseCol     = (x.toLong - box.x) * tileWidth
        val opaqueCount = sampleTile(
          sampler,
          baseCol,
          baseRow,
          targetWidth,
          targetHeight,
          tileWidth,
          tileHeight,
          rs,
          gs,
          bs,
          as,
        )
        if opaqueCount > 0 then
          val cell =
            if resolution == CanvasResolution.HalfBlock then halfBlockCell(rs, gs, bs, as)
            else if opaqueCount < tileCount then
              partialTransparentCell(resolution, tileCount, rs, gs, bs, as, bits, opaqueCount)
            else partitionedCell(resolution, tileCount, rs, gs, bs, bits)
          buffer.set(x, y, cell)
        x += 1
      y += 1

  private def sampleTile(
      sampler: PixelSampler,
      baseCol: Long,
      baseRow: Long,
      targetWidth: Long,
      targetHeight: Long,
      tileWidth: Int,
      tileHeight: Int,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      as: Array[Int],
  ): Int =
    var opaqueCount = 0
    var idx         = 0
    var dy          = 0
    while dy < tileHeight do
      var dx = 0
      while dx < tileWidth do
        val argb = sampler.sample(baseCol + dx, baseRow + dy, targetWidth, targetHeight)
        val a    = (argb >>> 24) & 0xff
        rs(idx) = (argb >>> 16) & 0xff
        gs(idx) = (argb >>> 8) & 0xff
        bs(idx) = argb & 0xff
        as(idx) = a
        if a >= AlphaThreshold then opaqueCount += 1
        idx += 1
        dx += 1
      dy += 1
    opaqueCount

  private def halfBlockCell(rs: Array[Int], gs: Array[Int], bs: Array[Int], as: Array[Int]): Cell =
    val upperOpaque = as(0) >= AlphaThreshold
    val lowerOpaque = as(1) >= AlphaThreshold
    if upperOpaque && lowerOpaque then
      Cell("▀", Style(fg = Some(Color.Rgb(rs(0), gs(0), bs(0))), bg = Some(Color.Rgb(rs(1), gs(1), bs(1)))))
    else if upperOpaque then Cell("▀", Style(fg = Some(Color.Rgb(rs(0), gs(0), bs(0)))))
    else Cell("▄", Style(fg = Some(Color.Rgb(rs(1), gs(1), bs(1)))))

  private def partialTransparentCell(
      resolution: CanvasResolution,
      tileCount: Int,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      as: Array[Int],
      bits: Array[Int],
      opaqueCount: Int,
  ): Cell =
    var mask = 0
    var i    = 0
    while i < tileCount do
      if as(i) >= AlphaThreshold then mask |= bits(i)
      i += 1
    val fg   = averageOpaque(tileCount, rs, gs, bs, as, opaqueCount)
    Cell(SubCell.glyphFor(resolution, mask, " "), Style(fg = Some(fg)))

  private def partitionedCell(
      resolution: CanvasResolution,
      tileCount: Int,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      bits: Array[Int],
  ): Cell =
    var minR   = 255; var maxR = 0; var sumR = 0L
    var minG   = 255; var maxG = 0; var sumG = 0L
    var minB   = 255; var maxB = 0; var sumB = 0L
    var i      = 0
    while i < tileCount do
      val r = rs(i)
      val g = gs(i)
      val b = bs(i)
      if r < minR then minR = r
      if r > maxR then maxR = r
      sumR += r
      if g < minG then minG = g
      if g > maxG then maxG = g
      sumG += g
      if b < minB then minB = b
      if b > maxB then maxB = b
      sumB += b
      i += 1
    val rangeR = maxR - minR
    val rangeG = maxG - minG
    val rangeB = maxB - minB
    if rangeR == 0 && rangeG == 0 && rangeB == 0 then Cell(" ", Style(bg = Some(Color.Rgb(minR, minG, minB))))
    else
      val (splitValues, splitSum) =
        if rangeG >= rangeR && rangeG >= rangeB then (gs, sumG)
        else if rangeR >= rangeB then (rs, sumR)
        else (bs, sumB)
      var mask                    = 0
      var fgR                     = 0; var fgG = 0; var fgB = 0; var fgCount = 0
      var bgR                     = 0; var bgG = 0; var bgB = 0; var bgCount = 0
      var j                       = 0
      while j < tileCount do
        if splitValues(j).toLong * tileCount >= splitSum then
          mask |= bits(j)
          fgR += rs(j)
          fgG += gs(j)
          fgB += bs(j)
          fgCount += 1
        else
          bgR += rs(j)
          bgG += gs(j)
          bgB += bs(j)
          bgCount += 1
        j += 1
      val fg = Color.Rgb(roundedMean(fgR, fgCount), roundedMean(fgG, fgCount), roundedMean(fgB, fgCount))
      val bg = Color.Rgb(roundedMean(bgR, bgCount), roundedMean(bgG, bgCount), roundedMean(bgB, bgCount))
      if fg == bg then Cell(" ", Style(bg = Some(bg)))
      else Cell(SubCell.glyphFor(resolution, mask, " "), Style(fg = Some(fg), bg = Some(bg)))

  private def averageOpaque(
      tileCount: Int,
      rs: Array[Int],
      gs: Array[Int],
      bs: Array[Int],
      as: Array[Int],
      opaqueCount: Int,
  ): Color.Rgb =
    var sumR = 0
    var sumG = 0
    var sumB = 0
    var i    = 0
    while i < tileCount do
      if as(i) >= AlphaThreshold then
        sumR += rs(i)
        sumG += gs(i)
        sumB += bs(i)
      i += 1
    Color.Rgb(roundedMean(sumR, opaqueCount), roundedMean(sumG, opaqueCount), roundedMean(sumB, opaqueCount))

  private def roundedMean(sum: Int, count: Int): Int =
    (sum + count / 2) / count

  private def rgbaSampler(image: RgbaImage, background: Option[Color.Rgb]): PixelSampler =
    val sourceWidth  = image.width
    val sourceHeight = image.height
    val bytes        = image.rgbaBytes
    background match
      case None                        =>
        (col, row, targetWidth, targetHeight) =>
          val sx  = scaleIndex(col, sourceWidth, targetWidth)
          val sy  = scaleIndex(row, sourceHeight, targetHeight)
          val idx = (sy * sourceWidth + sx) * 4
          val r   = bytes(idx) & 0xff
          val g   = bytes(idx + 1) & 0xff
          val b   = bytes(idx + 2) & 0xff
          val a   = bytes(idx + 3) & 0xff
          (a << 24) | (r << 16) | (g << 8) | b
      case Some(Color.Rgb(br, bg, bb)) =>
        val cbr = clampChannel(br)
        val cbg = clampChannel(bg)
        val cbb = clampChannel(bb)
        (col, row, targetWidth, targetHeight) =>
          val sx  = scaleIndex(col, sourceWidth, targetWidth)
          val sy  = scaleIndex(row, sourceHeight, targetHeight)
          val idx = (sy * sourceWidth + sx) * 4
          val r   = bytes(idx) & 0xff
          val g   = bytes(idx + 1) & 0xff
          val b   = bytes(idx + 2) & 0xff
          val a   = bytes(idx + 3) & 0xff
          packArgb(255, blend(r, cbr, a), blend(g, cbg, a), blend(b, cbb, a))

  private def rgbRowsSampler(pixels: Vector[Vector[Color.Rgb]], sourceHeight: Int): PixelSampler =
    (col, row, targetWidth, targetHeight) =>
      val sy        = scaleIndex(row, sourceHeight, targetHeight)
      val sourceRow = pixels(sy)
      if sourceRow.isEmpty then 0xff000000
      else
        val sx                 = scaleIndex(col, sourceRow.size, targetWidth)
        val Color.Rgb(r, g, b) = sourceRow(sx)
        packArgb(255, r, g, b)

  private def blend(channel: Int, under: Int, alpha: Int): Int =
    (channel * alpha + under * (255 - alpha) + 127) / 255

  private def clampChannel(channel: Int): Int =
    math.max(0, math.min(255, channel))

  private def packArgb(a: Int, r: Int, g: Int, b: Int): Int =
    (clampChannel(a) << 24) | (clampChannel(r) << 16) | (clampChannel(g) << 8) | clampChannel(b)

  /** Computes `floor(index * sourceSize / targetSize)` clamped to `0 .. sourceSize - 1` without overflowing `Long`.
    * Falls back to `BigInt` only when a huge clipped rect causes `index * sourceSize` to exceed `Long.MaxValue`.
    */
  private def scaleIndex(index: Long, sourceSize: Int, targetSize: Long): Int =
    if sourceSize <= 1 || index <= 0L then 0
    else if index >= targetSize - 1L then sourceSize - 1
    else
      val s   = sourceSize.toLong
      val raw =
        if index <= Long.MaxValue / s then index * s / targetSize
        else (BigInt(index) * BigInt(s) / BigInt(targetSize)).toLong
      math.max(0L, math.min(s - 1L, raw)).toInt
