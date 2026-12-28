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
  val MaxDimension: Int = GraphicPayload.MaxSixelDimension

  /** Maximum total pixel count (`width * height`) accepted by the encoder. */
  val MaxPixels: Long = GraphicPayload.MaxSixelPixels

  /** Maximum ASCII byte/char length allowed for an encoded Sixel body. */
  val MaxOutputBytes: Int = GraphicPayload.MaxSixelBytes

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
    * non-positive, exceed [[MaxDimension]] or [[MaxPixels]], the backing byte array does not match
    * `width * height * 4`, or the encoded output exceeds [[MaxOutputBytes]].
    */
  def encode(image: RgbaImage): Either[String, String] =
    encodeBody(image).map(body => Introducer + body + Terminator)

  /** Validates a pre-encoded Sixel body against the safe character alphabet and protocol bounds. */
  private[terminal] def validateBody(body: String): Either[String, Unit] =
    GraphicPayload.validateSixelBody(body)

  /** Wraps a validated Sixel body (as produced by [[encodeBody]]) in [[Introducer]] and [[Terminator]].
    *
    * @throws IllegalArgumentException
    *   if `body` fails Sixel alphabet, length, raster dimension, palette index, or RLE repeat bounds validation.
    */
  def wrap(body: String): String =
    validateBody(body) match
      case Left(reason) => throw new IllegalArgumentException(reason)
      case Right(())    => Introducer + body + Terminator

  /** Whether `image` fits within [[MaxDimension]] on both axes, [[MaxPixels]] overall, and has positive dimensions. */
  private[terminal] def withinBounds(image: RgbaImage): Boolean =
    image.width > 0 && image.height > 0 &&
      image.width <= MaxDimension && image.height <= MaxDimension &&
      image.width.toLong * image.height.toLong <= MaxPixels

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
    else if w.toLong * h.toLong > MaxPixels then
      Left(s"Sixel image pixel count ${w.toLong * h.toLong} exceeds maximum $MaxPixels")
    else
      val expectedBytes = w.toLong * h.toLong * 4L
      if pixels.length.toLong != expectedBytes then
        Left(s"Sixel image buffer length ${pixels.length} does not match expected $expectedBytes bytes for ${w}x$h")
      else encodeValidated(w, h, pixels)

  private def encodeValidated(width: Int, height: Int, pixels: IArray[Byte]): Either[String, String] =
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

    val out = StringBuilder(math.min(1 << 20, math.max(64, (totalPixels / 4L).toInt)))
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

    var overflow = out.length > MaxOutputBytes

    if usedCount > 0 && !overflow then
      // Pass 2: single-pass 6-row band encoding emitting runs directly per active color without rescanning pixels.
      val colorBufs     = Array.tabulate(usedCount)(_ => StringBuilder(16))
      val colorNextX    = new Array[Int](usedCount)
      val colorRunChar  = new Array[Char](usedCount)
      val colorRunCount = new Array[Int](usedCount)
      val bandStamp     = new Array[Int](usedCount)
      val activeList    = new Array[Int](usedCount)
      val colColors     = new Array[Int](BandRows)
      val colBits       = new Array[Int](BandRows)

      var stamp = 0
      var bandY = 0
      while bandY < height && !overflow do
        stamp += 1
        val rowsInBand  = math.min(BandRows, height - bandY)
        var activeCount = 0
        var bandBytes   = 0L
        var x           = 0
        while x < width && !overflow do
          var colCount = 0
          var dy       = 0
          while dy < rowsInBand do
            val idx = (((bandY + dy).toLong * width.toLong + x.toLong) * 4L).toInt
            val a   = pixels(idx + 3) & 0xff
            if a >= AlphaThreshold then
              val r         = pixels(idx) & 0xff
              val g         = pixels(idx + 1) & 0xff
              val b         = pixels(idx + 2) & 0xff
              val paletteId = bucketToPalette(cubeIndex(r, g, b))
              var k         = 0
              while k < colCount && colColors(k) != paletteId do k += 1
              if k < colCount then colBits(k) |= (1 << dy)
              else
                colColors(colCount) = paletteId
                colBits(colCount) = 1 << dy
                colCount += 1
            dy += 1

          var ci = 0
          while ci < colCount do
            val colorId = colColors(ci)
            val bits    = colBits(ci)
            val buf     = colorBufs(colorId)
            if bandStamp(colorId) != stamp then
              bandStamp(colorId) = stamp
              buf.clear()
              colorNextX(colorId) = 0
              colorRunCount(colorId) = 0
              activeList(activeCount) = colorId
              activeCount += 1
            val gap     = x - colorNextX(colorId)
            if gap > 0 then bandBytes += appendColorRun(buf, colorRunChar, colorRunCount, colorId, '?', gap).toLong
            bandBytes += appendColorRun(buf, colorRunChar, colorRunCount, colorId, ('?' + bits).toChar, 1).toLong
            colorNextX(colorId) = x + 1
            ci += 1

          if out.length.toLong + bandBytes > MaxOutputBytes.toLong then overflow = true
          x += 1

        if activeCount > 0 && !overflow then
          // Sort active color ids ascending for deterministic output regardless of pixel scan order.
          java.util.Arrays.sort(activeList, 0, activeCount)
          var ai = 0
          while ai < activeCount && !overflow do
            val colorId   = activeList(ai)
            val buf       = colorBufs(colorId)
            if colorRunCount(colorId) > 0 then
              bandBytes += emitRun(buf, colorRunChar(colorId), colorRunCount(colorId)).toLong
              colorRunCount(colorId) = 0
            val headerLen = (if ai > 0 then 1 else 0) + 1 + digitCount(colorId)
            if out.length.toLong + headerLen.toLong + buf.length.toLong > MaxOutputBytes.toLong then overflow = true
            else
              if ai > 0 then out.append('$')
              out.append('#').append(colorId).append(buf)
            ai += 1

        if !overflow && bandY + BandRows < height then
          if out.length.toLong + 1L > MaxOutputBytes.toLong then overflow = true
          else out.append('-')
        bandY += BandRows

    if overflow then Left(s"Sixel output exceeds maximum $MaxOutputBytes bytes")
    else Right(out.result())

  private def appendColorRun(
      buf: StringBuilder,
      runChars: Array[Char],
      runCounts: Array[Int],
      colorId: Int,
      ch: Char,
      count: Int,
  ): Int =
    val existing = runCounts(colorId)
    if existing == 0 then
      runChars(colorId) = ch
      runCounts(colorId) = count
      0
    else if runChars(colorId) == ch then
      runCounts(colorId) = existing + count
      0
    else
      val written = emitRun(buf, runChars(colorId), existing)
      runChars(colorId) = ch
      runCounts(colorId) = count
      written

  private def emitRun(out: StringBuilder, ch: Char, count: Int): Int =
    if count >= RleMinRun then
      val before = out.length
      out.append('!').append(count).append(ch)
      out.length - before
    else
      var i = 0
      while i < count do
        out.append(ch)
        i += 1
      count

  private def digitCount(n: Int): Int =
    if n < 10 then 1 else if n < 100 then 2 else 3

  private def cubeIndex(r: Int, g: Int, b: Int): Int =
    val ri = (r * (RedLevels - 1) + 127) / 255
    val gi = (g * (GreenLevels - 1) + 127) / 255
    val bi = (b * (BlueLevels - 1) + 127) / 255
    (ri * GreenLevels + gi) * BlueLevels + bi

  private def toPercent(channel: Int): Int =
    (channel * 100 + 127) / 255
