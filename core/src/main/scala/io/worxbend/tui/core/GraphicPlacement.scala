package io.worxbend.tui.core

/** One picture a frame asks an out-of-band painter to draw: `image`, scaled into the box of cells `area`.
  *
  * Recorded by [[Buffer.placeGraphic]], which also reserves the box with [[DiffDirective.Skip]]. A terminal backend
  * that speaks an image protocol reads [[Buffer.graphics]] after the frame is composed and draws each placement through
  * its own escape sequence; one that does not ignores them and gives the cells back, so whatever the widget drew there
  * as a fallback is flushed as ordinary text.
  *
  * The placement remembers the cells that were under it when it was made. A popup, a toast or a menu drawn later in the
  * same frame writes over those cells, and [[Buffer.covers]] notices: a picture an image protocol paints sits *above*
  * the text grid, so the only way to show the popup is to take the picture down while it is covered and put it back
  * once the cells match again.
  *
  * A placement a blit cut — a picture straddling the edge of a scroll view's window — keeps the visible part of its box
  * and says which part in [[crop]]; [[sourcePixels]] is the matching rectangle of the picture, so a backend draws
  * exactly that slice into `area` instead of squeezing the whole picture into it.
  *
  * [[payload]] is the picture already encoded for one image protocol, when whoever placed it encoded it ahead of the
  * frame (the DSL's `pixelImage` does, off the render thread); a backend with no payload for its protocol encodes the
  * picture itself.
  *
  * Equality is the picture, the box and the crop — what decides whether the terminal already shows it — and ignores the
  * remembered cells and the payload. Immutable; owned by the buffer that recorded it.
  */
final class GraphicPlacement private[core] (
    val area: Rect,
    val image: RgbaImage,
    private[core] val underneath: IArray[Cell],
    val crop: Option[GraphicCrop] = None,
    val payload: Option[GraphicPayload] = None,
):

  /** The same picture with its box moved by `(dx, dy)`, as a blit moves the cells under it. */
  private[core] def moved(dx: Int, dy: Int): GraphicPlacement =
    GraphicPlacement(area.offset(dx, dy), image, underneath, crop, payload)

  /** The part of this placement inside `window` (in this placement's own coordinates), as a crop of the whole box. */
  private[core] def croppedTo(window: Rect): GraphicPlacement =
    val visible = area.intersection(window)
    val whole   = crop.getOrElse(GraphicCrop(area.width, area.height, 0, 0))
    val cells   = IArray.tabulate(visible.area) { index =>
      val x = visible.x + index % visible.width - area.x
      val y = visible.y + index / visible.width - area.y
      underneath(y * area.width + x)
    }
    val next    = whole.copy(column = whole.column + visible.x - area.x, row = whole.row + visible.y - area.y)
    GraphicPlacement(visible, image, cells, Some(next), payload)

  /** The rectangle of [[image]], in pixels, that this placement shows: the whole picture, or for a cropped placement
    * the slice under the visible cells — each cell of the whole box standing for an equal share of the pixels.
    */
  def sourcePixels: Rect =
    crop match
      case None        => Rect(0, 0, image.width, image.height)
      case Some(whole) =>
        if whole.columns <= 0 || whole.rows <= 0 then Rect(0, 0, image.width, image.height)
        else
          val imgW   = image.width.toLong
          val imgH   = image.height.toLong
          val cols   = whole.columns.toLong
          val rows   = whole.rows.toLong
          val left   = math.max(0L, math.min(imgW - 1L, whole.column.toLong * imgW / cols)).toInt
          val top    = math.max(0L, math.min(imgH - 1L, whole.row.toLong * imgH / rows)).toInt
          val right  =
            math.max(left.toLong + 1L, math.min(imgW, (whole.column.toLong + area.width.toLong) * imgW / cols)).toInt
          val bottom =
            math.max(top.toLong + 1L, math.min(imgH, (whole.row.toLong + area.height.toLong) * imgH / rows)).toInt
          Rect(left, top, math.max(1, right - left), math.max(1, bottom - top))

  override def equals(other: Any): Boolean = other match
    case that: GraphicPlacement => area == that.area && image == that.image && crop == that.crop
    case _                      => false

  override def hashCode: Int = (area.hashCode * 31 + image.hashCode) * 31 + crop.hashCode

  override def toString: String = s"GraphicPlacement($area, $image${crop.fold("")(c => s", $c")})"

/** Which part of a picture's box a cropped [[GraphicPlacement]] shows: the box was `columns` x `rows` cells, and the
  * placement shows its own area's worth of them starting at cell (`column`, `row`) of that box.
  */
final case class GraphicCrop(columns: Int, rows: Int, column: Int, row: Int)

/** A picture already encoded for one terminal image protocol: `protocol` names it (`"kitty"`, `"iterm2"`, `"sixel"` —
  * the terminal module's `ImageProtocol.tag`) and `data` is the payload that protocol sends (base64 for kitty/iTerm2,
  * the DCS body without introducer/terminator for sixel). Built off the render thread by whoever placed the picture, so
  * the frame that draws it does no encoding of its own.
  */
final case class GraphicPayload(protocol: String, data: String):
  if protocol == "sixel" then
    GraphicPayload.validateSixelBody(data) match
      case Left(reason) => throw new IllegalArgumentException(reason)
      case Right(())    => ()
  else
    require(
      GraphicPayload.isBase64(data),
      "GraphicPayload.data must contain only base64 characters ([A-Za-z0-9+/=])",
    )

  override def toString: String = s"GraphicPayload($protocol, ${data.length} chars)"

object GraphicPayload:

  /** Maximum Sixel raster width or height in pixels. */
  private[tui] val MaxSixelDimension: Int = 4096

  /** Maximum total Sixel raster pixels (`width * height`, e.g. 2048 × 2048 or 4096 × 1024). */
  private[tui] val MaxSixelPixels: Long = 4L * 1024L * 1024L

  /** Maximum ASCII byte/char length for an encoded Sixel body. */
  private[tui] val MaxSixelBytes: Int = 4 * 1024 * 1024

  /** Maximum Sixel palette register index (`0..255`). */
  private[tui] val MaxSixelPaletteIndex: Int = 255

  /** Maximum number of 6-row Sixel bands matching [[MaxSixelDimension]]. */
  private[tui] val MaxSixelBands: Int = (MaxSixelDimension + 5) / 6

  /** Maximum carriage-return (`$`) passes per 6-row Sixel band (`0..255` palette registers = 256 passes). */
  private[tui] val MaxPassesPerBand: Int = MaxSixelPaletteIndex + 1

  /** Maximum `maxColSeen * bands` product matching [[MaxSixelPixels]] with 6-row band rounding, so no-raster and
    * width-only-raster bodies cannot exceed the pixel budget.
    */
  private[tui] val MaxSixelColumnBands: Long =
    (MaxSixelPixels + 5L * MaxSixelDimension.toLong) / 6L

  /** Maximum total expanded column writes across an entire Sixel body, derived from [[MaxSixelColumnBands]] and
    * [[MaxPassesPerBand]] so every valid bounded encoding fits while `!4096~$` floods fail fast.
    */
  private[tui] val MaxSixelExpandedColumns: Long =
    MaxSixelColumnBands * MaxPassesPerBand.toLong

  private val MaxRasterAspectParam: Int = 1000
  private val MaxRgbParam: Int          = 100
  private val MaxHlsHueParam: Int       = 360

  /** Whether `text` consists strictly of ASCII base64 alphabet characters (`A-Z`, `a-z`, `0-9`, `+`, `/`, `=`).
    * Rejecting control characters, whitespace, and escape terminators (`BEL`, `ESC`, `ST`) stops a pre-encoded graphic
    * payload from breaking out of kitty APC or iTerm2 OSC 1337 framing.
    */
  private[tui] def isBase64(text: String): Boolean =
    var index = 0
    var valid = true
    while valid && index < text.length do
      val c = text.charAt(index)
      valid = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
        c == '+' || c == '/' || c == '='
      index += 1
    valid

  /** Whether `text` consists strictly of safe ASCII Sixel body characters (digits, `;`, `"`, `#`, `!`, `$`, `-`, and
    * sixel data characters `?`..`~`). Rejecting `ESC`, `BEL`, `NUL`, and all other C0/C1 controls stops a pre-encoded
    * Sixel payload from breaking out of DCS `ESC P ... q ... ESC \` framing.
    */
  private[tui] def isSixelBody(text: String): Boolean =
    var index = 0
    var valid = true
    while valid && index < text.length do
      val c = text.charAt(index)
      valid = (c >= '?' && c <= '~') || (c >= '0' && c <= '9') ||
        c == ';' || c == '"' || c == '#' || c == '!' || c == '$' || c == '-'
      index += 1
    valid

  /** Validates a Sixel body against the safe character alphabet as well as bounded length, at most one raster directive
    * with well-formed dimensions (`1..MaxSixelDimension`, total pixels `<= MaxSixelPixels`), well-formed palette
    * definitions (`0..255`), RLE repeat counts (`1..maxWidth`), per-band `$` passes (`<= MaxPassesPerBand`), canvas
    * column-bands (`maxColSeen * bands <= MaxSixelColumnBands`), total expanded column writes (`<=
    * MaxSixelExpandedColumns`), band width (`<= declaredWidth` or `MaxSixelDimension`), and band count (`<=
    * (declaredHeight + 5) / 6`, `<= ((MaxSixelPixels / declaredWidth) + 5) / 6` for width-only rasters, or
    * `MaxSixelBands`).
    */
  private[tui] def validateSixelBody(text: String): Either[String, Unit] =
    val len = text.length
    if len > MaxSixelBytes then Left(s"Sixel payload length $len exceeds maximum $MaxSixelBytes bytes")
    else
      var i            = 0
      var col          = 0
      var maxColSeen   = 0
      var bands        = 1
      var passesInBand = 1
      var expandedCols = 0L
      var seenRaster   = false
      var maxWidth     = MaxSixelDimension
      var maxBands     = MaxSixelBands
      var err          = Option.empty[String]

      while i < len && err.isEmpty do
        val c = text.charAt(i)
        if c == '"' then
          if seenRaster then err = Some("Sixel body must contain at most one raster directive")
          else
            seenRaster = true
            i += 1
            var paramIdx = 0
            var width    = 0
            var height   = 0
            var more     = true
            while more && err.isEmpty do
              val start = i
              var acc   = 0L
              var over  = false
              while i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9' do
                if !over then
                  acc = acc * 10L + (text.charAt(i) - '0')
                  if acc > MaxSixelDimension.toLong then over = true
                i += 1
              if i == start then err = Some("Sixel raster directive has empty or truncated parameter")
              else if paramIdx == 0 && (over || acc > MaxRasterAspectParam.toLong) then
                err = Some("Sixel raster aspect parameter out of range")
              else if paramIdx == 1 && (over || acc > MaxRasterAspectParam.toLong) then
                err = Some("Sixel raster background parameter out of range")
              else if paramIdx == 2 then
                if over || acc < 1L || acc > MaxSixelDimension.toLong then
                  err = Some(s"Sixel raster width out of range (must be 1..$MaxSixelDimension)")
                else width = acc.toInt
              else if paramIdx == 3 then
                if over || acc < 1L || acc > MaxSixelDimension.toLong then
                  err = Some(s"Sixel raster height out of range (must be 1..$MaxSixelDimension)")
                else height = acc.toInt
              if err.isEmpty && width > 0 && height > 0 && width.toLong * height.toLong > MaxSixelPixels then
                err = Some(s"Sixel raster area ${width}x$height exceeds maximum $MaxSixelPixels pixels")
              if err.isEmpty && i < len && text.charAt(i) == ';' then
                i += 1
                paramIdx += 1
                if paramIdx >= 4 then err = Some("Sixel raster directive has too many parameters")
              else more = false
            if err.isEmpty && paramIdx < 1 then
              err = Some("Sixel raster directive must have at least 2 parameters (Pan;Pad)")
            else if err.isEmpty then
              if width > 0 then
                maxWidth = width
                if maxColSeen > maxWidth then
                  err = Some(s"Sixel band width exceeds declared raster width $maxWidth columns")
                else if height == 0 then
                  maxBands = math.min(maxBands, ((MaxSixelPixels / width.toLong) + 5L) / 6L).toInt
              if err.isEmpty && height > 0 then maxBands = (height + 5) / 6
              if err.isEmpty && bands > maxBands then
                val limitLabel =
                  if height > 0 then s"declared raster height limit of $maxBands bands"
                  else s"maximum $maxBands bands for declared raster width $maxWidth"
                err = Some(s"Sixel band count exceeds $limitLabel")
        else if c == '#' then
          i += 1
          val start = i
          var acc   = 0L
          var over  = false
          while i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9' do
            if !over then
              acc = acc * 10L + (text.charAt(i) - '0')
              if acc > MaxSixelPaletteIndex.toLong then over = true
            i += 1
          if i == start || over || acc > MaxSixelPaletteIndex.toLong then
            err = Some(s"Sixel palette register index out of range (must be 0..$MaxSixelPaletteIndex)")
          else
            var paramCount = 0
            var colorSpace = 0
            while err.isEmpty && i < len && text.charAt(i) == ';' do
              i += 1
              paramCount += 1
              if paramCount > 4 then err = Some("Sixel palette definition has too many parameters")
              else
                val pStart = i
                var pAcc   = 0L
                var pOver  = false
                while i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9' do
                  if !pOver then
                    pAcc = pAcc * 10L + (text.charAt(i) - '0')
                    if pAcc > MaxHlsHueParam.toLong then pOver = true
                  i += 1
                if i == pStart then err = Some("Sixel palette definition has empty or truncated parameter")
                else if paramCount == 1 then
                  if pOver || (pAcc != 1L && pAcc != 2L) then
                    err = Some("Sixel palette color space must be 1 (HLS) or 2 (RGB)")
                  else colorSpace = pAcc.toInt
                else
                  val maxChannel = if colorSpace == 1 && paramCount == 2 then MaxHlsHueParam else MaxRgbParam
                  if pOver || pAcc > maxChannel.toLong then
                    err = Some(s"Sixel palette definition parameter out of range (must be 0..$maxChannel)")
            if err.isEmpty && paramCount != 0 && paramCount != 4 then
              err = Some("Sixel palette definition must have 4 parameters (colorSpace;c1;c2;c3)")
        else if c == '!' then
          i += 1
          val start = i
          var acc   = 0L
          var over  = false
          while i < len && text.charAt(i) >= '0' && text.charAt(i) <= '9' do
            if !over then
              acc = acc * 10L + (text.charAt(i) - '0')
              if acc > maxWidth.toLong then over = true
            i += 1
          if i == start || over || acc < 1L || acc > maxWidth.toLong then
            err = Some(s"Sixel RLE repeat count out of range (must be 1..$maxWidth)")
          else if i >= len || text.charAt(i) < '?' || text.charAt(i) > '~' then
            err = Some("Sixel RLE repeat count must be followed by a sixel data character (?..~)")
          else
            col += acc.toInt
            if col > maxColSeen then maxColSeen = col
            expandedCols += acc
            i += 1
            if col > maxWidth then err = Some(s"Sixel band width exceeds maximum $maxWidth columns")
            else if maxColSeen.toLong * bands.toLong > MaxSixelColumnBands then
              err = Some(s"Sixel canvas area exceeds maximum $MaxSixelColumnBands column-bands")
            else if expandedCols > MaxSixelExpandedColumns then
              err = Some(s"Sixel expanded column count exceeds maximum $MaxSixelExpandedColumns")
        else if c == '$' then
          col = 0
          passesInBand += 1
          i += 1
          if passesInBand > MaxPassesPerBand then
            err = Some(s"Sixel band carriage-return passes exceed maximum $MaxPassesPerBand")
        else if c == '-' then
          col = 0
          passesInBand = 1
          bands += 1
          i += 1
          if bands > maxBands then err = Some(s"Sixel band count exceeds maximum $maxBands bands")
          else if maxColSeen.toLong * bands.toLong > MaxSixelColumnBands then
            err = Some(s"Sixel canvas area exceeds maximum $MaxSixelColumnBands column-bands")
        else if c >= '?' && c <= '~' then
          col += 1
          if col > maxColSeen then maxColSeen = col
          expandedCols += 1L
          i += 1
          if col > maxWidth then err = Some(s"Sixel band width exceeds maximum $maxWidth columns")
          else if maxColSeen.toLong * bands.toLong > MaxSixelColumnBands then
            err = Some(s"Sixel canvas area exceeds maximum $MaxSixelColumnBands column-bands")
          else if expandedCols > MaxSixelExpandedColumns then
            err = Some(s"Sixel expanded column count exceeds maximum $MaxSixelExpandedColumns")
        else err = Some("GraphicPayload.data for sixel must contain only valid Sixel protocol tokens (no controls)")

      err.toLeft(())
