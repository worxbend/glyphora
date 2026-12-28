package io.worxbend.tui.terminal

import io.worxbend.tui.core.{GraphicPayload, RgbaImage}

/** Pure-Scala, zero-AWT, zero-reflection Sixel encoder over [[io.worxbend.tui.core.RgbaImage]].
  *
  * Quantizes opaque pixels (`alpha >= AlphaThreshold`) deterministically into a uniform 6 × 7 × 6 RGB cube (252 colors,
  * well within Sixel's 256-register limit), averaging the exact RGB of pixels landing in each bucket so small or
  * solid-color images reproduce their colors faithfully. Only palette entries actually used in the image are emitted,
  * densely numbered from `0`.
  *
  * Output framing is `ESC P 0;1;0 q "1;1;W;H <palette> <6-row bands> ESC \`:
  *   - `P2=1` leaves unset sixel pixels transparent against the terminal background.
  *   - `"1;1;W;H` sets 1:1 pixel aspect ratio and raster dimensions.
  *   - Runs of 4 or more identical sixel bytes are RLE-compressed as `!count<char>`.
  *   - `$` returns to the left edge between colors within a 6-row band; `-` advances to the next band.
  *
  * Pure and thread-safe; nothing here writes to a terminal.
  */
object SixelEncoder:

  /** Maximum supported width or height in pixels. */
  val MaxDimension: Int = 4096

  /** Pixels with alpha strictly below this threshold are treated as transparent and skipped in sixel bands. */
  val AlphaThreshold: Int = 128

  /** DCS introducer: `P1=0` (default aspect overridden by raster attributes), `P2=1` (transparent bg), `P3=0`. */
  val Introducer: String = "\u001bP0;1;0q"

  /** 7-bit String Terminator (`ESC \`). */
  val Terminator: String = "\u001b\\"

  private val RedLevels   = 6
  private val GreenLevels = 7
  private val BlueLevels  = 6
  private val CubeSize    = RedLevels * GreenLevels * BlueLevels // 252 <= 256
  private val Transparent = -1
  private val RleMinRun   = 4
  private val BandRows    = 6

  /** Encodes `image` as a complete Sixel DCS sequence (`ESC P 0;1;0 q ... ESC \`), or `Left` when dimensions are
    * non-positive, exceed [[MaxDimension]], or the backing byte array does not match `width * height * 4`.
    */
  def encode(image: RgbaImage): Either[String, String] =
    encodeBody(image).map(body => Introducer + body + Terminator)

  /** Wraps a validated Sixel body (as produced by [[encodeBody]]) in [[Introducer]] and [[Terminator]].
    *
    * @throws IllegalArgumentException
    *   if `body` contains any control character or byte outside the safe Sixel protocol alphabet.
    */
  def wrap(body: String): String =
    require(
      GraphicPayload.isSixelBody(body),
      "Sixel payload must contain only Sixel protocol characters (no controls)",
    )
    Introducer + body + Terminator

  /** Whether `image` fits within [[MaxDimension]] on both axes and has positive dimensions. */
  private[terminal] def withinBounds(image: RgbaImage): Boolean =
    image.width > 0 && image.height > 0 && image.width <= MaxDimension && image.height <= MaxDimension

  /** Encodes `image` into the Sixel body string without [[Introducer]] or [[Terminator]], suitable for storing in
    * [[GraphicPayload]] with tag `"sixel"`.
    */
  def encodeBody(image: RgbaImage): Either[String, String] =
    val w      = image.width
    val h      = image.height
    val pixels = image.rgbaBytes
    if w <= 0 || h <= 0 then Left(s"Sixel image dimensions must be positive, got ${w}x$h")
    else if w > MaxDimension || h > MaxDimension then
      Left(s"Sixel image dimensions ${w}x$h exceed maximum ${MaxDimension}x$MaxDimension")
    else
      val expectedBytes = w.toLong * h.toLong * 4L
      if pixels.length.toLong != expectedBytes then
        Left(s"Sixel image buffer length ${pixels.length} does not match expected $expectedBytes bytes for ${w}x$h")
      else Right(encodeValidated(w, h, pixels))

  private def encodeValidated(width: Int, height: Int, pixels: IArray[Byte]): String =
    val sumR            = new Array[Long](CubeSize)
    val sumG            = new Array[Long](CubeSize)
    val sumB            = new Array[Long](CubeSize)
    val counts          = new Array[Long](CubeSize)
    val bucketToPalette = Array.fill(CubeSize)(Transparent)

    // Pass 1: accumulate color stats for opaque pixels only.
    val totalPixels = width.toLong * height.toLong
    var p           = 0L
    while p < totalPixels do
      val idx = (p * 4L).toInt
      val a   = pixels(idx + 3) & 0xff
      if a >= AlphaThreshold then
        val r      = pixels(idx) & 0xff
        val g      = pixels(idx + 1) & 0xff
        val b      = pixels(idx + 2) & 0xff
        val bucket = cubeIndex(r, g, b)
        sumR(bucket) += r.toLong
        sumG(bucket) += g.toLong
        sumB(bucket) += b.toLong
        counts(bucket) += 1L
      p += 1L

    val out = StringBuilder(math.min(1 << 20, math.max(64, width * height / 4)))
    out.append('"').append("1;1;").append(width).append(';').append(height)

    // Assign compact palette indices 0..usedCount-1 in deterministic bucket order and emit definitions.
    var usedCount = 0
    var bucket    = 0
    while bucket < CubeSize do
      val count = counts(bucket)
      if count > 0L then
        val paletteId = usedCount
        bucketToPalette(bucket) = paletteId
        val avgR      = ((sumR(bucket) + count / 2L) / count).toInt
        val avgG      = ((sumG(bucket) + count / 2L) / count).toInt
        val avgB      = ((sumB(bucket) + count / 2L) / count).toInt
        val rPct      = toPercent(avgR)
        val gPct      = toPercent(avgG)
        val bPct      = toPercent(avgB)
        out
          .append('#')
          .append(paletteId)
          .append(";2;")
          .append(rPct)
          .append(';')
          .append(gPct)
          .append(';')
          .append(bPct)
        usedCount += 1
      bucket += 1

    if usedCount > 0 then
      // Pass 2: encode 6-row sixel bands using a bounded 6 * width band cache (<= 24 KiB at MaxDimension).
      val bandPalette = new Array[Int](BandRows * width)
      val bandStamp   = new Array[Int](usedCount)
      val bandLastX   = new Array[Int](usedCount)
      val activeList  = new Array[Int](usedCount)

      var stamp = 0
      var bandY = 0
      while bandY < height do
        stamp += 1
        val rowsInBand  = math.min(BandRows, height - bandY)
        var activeCount = 0
        var dy          = 0
        while dy < rowsInBand do
          val srcRowOffset = (bandY + dy).toLong * width.toLong * 4L
          val dstRowOffset = dy * width
          var x            = 0
          while x < width do
            val src = (srcRowOffset + x.toLong * 4L).toInt
            val a   = pixels(src + 3) & 0xff
            if a < AlphaThreshold then bandPalette(dstRowOffset + x) = Transparent
            else
              val r         = pixels(src) & 0xff
              val g         = pixels(src + 1) & 0xff
              val b         = pixels(src + 2) & 0xff
              val paletteId = bucketToPalette(cubeIndex(r, g, b))
              bandPalette(dstRowOffset + x) = paletteId
              if bandStamp(paletteId) != stamp then
                bandStamp(paletteId) = stamp
                bandLastX(paletteId) = x
                activeList(activeCount) = paletteId
                activeCount += 1
              else if x > bandLastX(paletteId) then bandLastX(paletteId) = x
            x += 1
          dy += 1

        if activeCount > 0 then
          // Sort active color ids ascending for deterministic output regardless of pixel scan order.
          java.util.Arrays.sort(activeList, 0, activeCount)
          var ai = 0
          while ai < activeCount do
            if ai > 0 then out.append('$')
            val colorId = activeList(ai)
            out.append('#').append(colorId)
            val lastX   = bandLastX(colorId)
            encodeColorRow(out, bandPalette, width, rowsInBand, colorId, lastX)
            ai += 1

        if bandY + BandRows < height then out.append('-')
        bandY += BandRows

    out.result()

  private def encodeColorRow(
      out: StringBuilder,
      bandPalette: Array[Int],
      width: Int,
      rowsInBand: Int,
      colorId: Int,
      lastX: Int,
  ): Unit =
    var runChar  = 0.toChar
    var runCount = 0
    var x        = 0
    while x <= lastX do
      var bits = 0
      var dy   = 0
      while dy < rowsInBand do
        if bandPalette(dy * width + x) == colorId then bits |= (1 << dy)
        dy += 1
      val ch   = ('?' + bits).toChar
      if runCount == 0 then
        runChar = ch
        runCount = 1
      else if ch == runChar then runCount += 1
      else
        emitRun(out, runChar, runCount)
        runChar = ch
        runCount = 1
      x += 1
    if runCount > 0 then emitRun(out, runChar, runCount)

  private def emitRun(out: StringBuilder, ch: Char, count: Int): Unit =
    if count >= RleMinRun then out.append('!').append(count).append(ch)
    else
      var i = 0
      while i < count do
        out.append(ch)
        i += 1

  private def cubeIndex(r: Int, g: Int, b: Int): Int =
    val ri = (r * (RedLevels - 1) + 127) / 255
    val gi = (g * (GreenLevels - 1) + 127) / 255
    val bi = (b * (BlueLevels - 1) + 127) / 255
    (ri * GreenLevels + gi) * BlueLevels + bi

  private def toPercent(channel: Int): Int =
    (channel * 100 + 127) / 255
