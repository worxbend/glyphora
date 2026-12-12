package io.worxbend.tui.core

/** A raster picture: `width` x `height` pixels, each four bytes — red, green, blue, alpha — in row-major order.
  *
  * The one pixel type every layer agrees on. The `PixelImage` widget samples it for its half-block fallback, a buffer
  * carries it in a [[GraphicPlacement]], and the terminal's kitty and iTerm2 encoders turn it into the escape sequence
  * that draws it. That is why it lives in `tui-core` and not beside the widget: the encoders sit in `tui-terminal`,
  * which cannot see `tui-widgets`.
  *
  * Immutable. The byte array is copied in by every constructor and never handed out mutable, so an image can be shared
  * across threads and frames freely — the terminal caches the encoded payload per image, keyed on this value's
  * structural equality.
  */
final class RgbaImage private (val width: Int, val height: Int, private val bytes: Array[Byte]):

  /** The raw `RGBA` bytes, `width * height * 4` of them, row-major. A read-only view; nothing is copied. */
  def rgbaBytes: IArray[Byte] = IArray.unsafeFromArray(bytes)

  /** A fresh, caller-owned copy of the RGBA bytes, for an encoder that needs a plain array. */
  def copyRgbaBytes: Array[Byte] = bytes.clone()

  /** The colour of pixel `(x, y)` without its alpha. Coordinates outside the image are clamped to its edge. */
  def color(x: Int, y: Int): Color.Rgb =
    val index = offset(x, y)
    Color.Rgb(bytes(index) & 0xff, bytes(index + 1) & 0xff, bytes(index + 2) & 0xff)

  /** The opacity of pixel `(x, y)`, `0` transparent to `255` opaque. Coordinates are clamped as in [[color]]. */
  def alpha(x: Int, y: Int): Int = bytes(offset(x, y) + 3) & 0xff

  private def offset(x: Int, y: Int): Int =
    val column = math.max(0, math.min(width - 1, x))
    val row    = math.max(0, math.min(height - 1, y))
    (row * width + column) * 4

  private lazy val contentHash: Int = java.util.Arrays.hashCode(bytes) * 31 + width

  /** Two images are equal when they have the same size and the same bytes. The hash is computed once and cached. */
  override def equals(other: Any): Boolean = other match
    case that: RgbaImage =>
      (this eq that) || (width == that.width && height == that.height && hashCode == that.hashCode &&
        java.util.Arrays.equals(bytes, that.bytes))
    case _               => false

  override def hashCode: Int = contentHash

  override def toString: String = s"RgbaImage(${width}x$height)"

object RgbaImage:

  /** The largest byte array a JVM reliably allocates: a few words under `Int.MaxValue` are reserved for its header. */
  private val MaxBytes: Long = Int.MaxValue - 8

  /** Pixel ceiling corresponding to [[MaxBytes]]. Checked before multiplying by 4 so `width.toLong * height * 4` never
    * overflows signed 64-bit `Long`.
    */
  private val MaxPixels: Long = MaxBytes / 4

  /** An image over `rgba`, which must hold exactly `width * height * 4` bytes; `Left` names what is wrong otherwise. */
  def fromRgba(width: Int, height: Int, rgba: IArray[Byte]): Either[String, RgbaImage] =
    if width <= 0 || height <= 0 then Left(s"an image needs a positive size, not ${width}x$height")
    else
      val pixels = width.toLong * height
      if pixels > MaxPixels then
        Left(s"a ${width}x$height RGBA image needs more than $MaxBytes bytes, not ${rgba.length}")
      else if pixels * 4 != rgba.length then
        Left(s"a ${width}x$height RGBA image needs ${pixels * 4} bytes, not ${rgba.length}")
      else Right(RgbaImage(width, height, IArray.genericWrapArray(rgba).toArray))

  /** An image whose pixel `(x, y)` is `pixel(x, y)` as a packed `0xAARRGGBB` integer — the layout of
    * `java.awt.image.BufferedImage.getRGB`, so a decoded picture converts without reshuffling bytes.
    *
    * @throws IllegalArgumentException
    *   if either dimension is not positive, or the image needs more bytes than one array can hold — a programmer error,
    *   not a condition to recover from.
    */
  def tabulate(width: Int, height: Int)(pixel: (Int, Int) => Int): RgbaImage =
    require(width > 0 && height > 0, s"an image needs a positive size, not ${width}x$height")
    val pixels = width.toLong * height
    require(
      pixels <= MaxPixels,
      s"an image of ${width}x$height is too large: more than $MaxBytes bytes",
    )
    val bytes  = new Array[Byte](width * height * 4)
    var y      = 0
    while y < height do
      var x = 0
      while x < width do
        val argb  = pixel(x, y)
        val index = (y * width + x) * 4
        bytes(index) = (argb >>> 16).toByte
        bytes(index + 1) = (argb >>> 8).toByte
        bytes(index + 2) = argb.toByte
        bytes(index + 3) = (argb >>> 24).toByte
        x += 1
      y += 1
    RgbaImage(width, height, bytes)

  /** An opaque image from rows of colours — the shape the half-block `Image` widget takes. Ragged rows are padded with
    * black; `Left` when there are no pixels at all, or when the image needs more bytes than one array can hold.
    * Channels outside `0..255` are clamped on the way in, the same way [[Color.approximateRgb]] reads an unchecked
    * [[Color.Rgb]], so the stored pixel matches every other reader.
    */
  def fromColors(rows: Seq[Seq[Color.Rgb]]): Either[String, RgbaImage] =
    var width  = 0
    var height = 0
    rows.foreach: row =>
      height += 1
      val size = row.size
      if size > width then width = size
    val pixels = width.toLong * height
    if height == 0 || width == 0 then Left("an image needs at least one pixel")
    else if pixels > MaxPixels then Left(s"an image of ${width}x$height is too large: more than $MaxBytes bytes")
    else
      val bytes    = new Array[Byte](width * height * 4)
      val rowBytes = width * 4
      var rowStart = 0
      rows.foreach: row =>
        var index  = rowStart
        val rowEnd = rowStart + rowBytes
        row.foreach: color =>
          val (r, g, b) = Color.approximateRgb(color)
          bytes(index) = r.toByte
          bytes(index + 1) = g.toByte
          bytes(index + 2) = b.toByte
          bytes(index + 3) = 0xff.toByte
          index += 4
        while index < rowEnd do
          bytes(index) = 0
          bytes(index + 1) = 0
          bytes(index + 2) = 0
          bytes(index + 3) = 0xff.toByte
          index += 4
        rowStart = rowEnd
      Right(RgbaImage(width, height, bytes))
