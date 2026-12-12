package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, Style, Widget}

import scala.concurrent.duration.FiniteDuration

/** How a [[SpinnerGrid]] offsets each slot's animation from its neighbours'.
  *
  * The offset is what turns a block of identical spinners into one moving thing, so this is the grid's whole character.
  * The sign rule is uniform: a slot's offset is `-distance * framesPerCell`, so the feature travels *away* from
  * distance zero, and a negative `framesPerCell` reverses it.
  */
enum GridPhase:

  /** Every slot in lockstep — a synchronised pulse. No motion to track across the block, which makes this the quietest
    * member of the family and the one to reach for under a reduced-motion preference.
    */
  case Uniform

  /** Offset by Manhattan distance from the top-left slot, so the wave runs diagonally out of that corner. At a one-slot
    * height or width it degenerates cleanly into a row or a column wave.
    */
  case Diagonal(framesPerCell: Int = 1)

  /** Offset by Chebyshev distance from the centre slot, so the animation ripples outward in square rings. Reads as
    * "radiating" rather than "travelling", which suits a square block where a diagonal reads as a slant.
    */
  case Radial(framesPerCell: Int = 1)

  /** How many frames slot `(col, row)` runs behind slot zero, reduced modulo `modulus` without 32-bit overflow. */
  private[widgets] def offsetModAt(col: Int, row: Int, columns: Int, rows: Int, modulus: Int): Int =
    this match
      case Uniform                 => 0
      case Diagonal(framesPerCell) =>
        val dist = col.toLong + row.toLong
        val f    = math.floorMod(framesPerCell.toLong, modulus.toLong)
        math.floorMod(-(dist % modulus) * f, modulus.toLong).toInt
      case Radial(framesPerCell)   =>
        val centreCol = (columns - 1) / 2
        val centreRow = (rows - 1) / 2
        val dist      = math.max(math.abs(col.toLong - centreCol), math.abs(row.toLong - centreRow))
        val f         = math.floorMod(framesPerCell.toLong, modulus.toLong)
        math.floorMod(-(dist % modulus) * f, modulus.toLong).toInt

  /** How many frames slot `(col, row)` runs behind slot zero. */
  private[widgets] def offsetAt(col: Int, row: Int, columns: Int, rows: Int): Int =
    this match
      case Uniform                 => 0
      case Diagonal(framesPerCell) => -(col + row) * framesPerCell
      case Radial(framesPerCell)   =>
        val centreCol = (columns - 1) / 2
        val centreRow = (rows - 1) / 2
        -math.max(math.abs(col - centreCol), math.abs(row - centreRow)) * framesPerCell

/** A block of slots all running the same [[SpinnerPreset]], each offset in time from its neighbours, so the block reads
  * as one animation rather than as many.
  *
  * It consumes the preset catalogue rather than extending it, and that is the point of it existing: a preset is a
  * function of time alone and can never carry a *spatial* offset, while every preset already in the catalogue —
  * braille, block, emoji, and the ASCII ones — becomes an area-filling animation the moment it is put here.
  * `SpinnerPreset.Line` is this family's ASCII floor.
  *
  * This is also the one place in the animated family where per-slot colour is free: every slot holds exactly one frame,
  * so `ramp` shades the block by phase without any of the one-style-per-cell compromise [[OrbitSpinner]] has to make.
  *
  * A slot is `preset.width` columns wide, so a two-column emoji preset gives half as many slots across rather than
  * overwriting its neighbour. An area narrower than one slot draws nothing rather than a clipped half-glyph.
  */
final case class SpinnerGrid(
    elapsed: FiniteDuration,
    preset: SpinnerPreset = SpinnerPreset.DotsRing,
    phase: GridPhase = GridPhase.Diagonal(),
    style: Style = Style.Default,
    ramp: Option[ColorRamp] = None,
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    if !area.isEmpty && !buffer.area.isEmpty then
      val slotWidth = math.max(1, preset.width)
      val columns   = area.width / slotWidth
      if columns > 0 then
        val areaLeft  = area.x.toLong
        val areaTop   = area.y.toLong
        val bufLeft   = buffer.area.x.toLong
        val bufRight  = bufLeft + buffer.area.width.toLong
        val bufTop    = buffer.area.y.toLong
        val bufBottom = bufTop + buffer.area.height.toLong
        val firstRow  = math.min(area.height.toLong, math.max(0L, bufTop - areaTop)).toInt
        val endRow    = math.max(0L, math.min(area.height.toLong, bufBottom - areaTop)).toInt
        val firstCol  =
          if bufLeft <= areaLeft then 0
          else math.min(columns.toLong, (bufLeft - areaLeft) / slotWidth).toInt
        val endCol    =
          if bufRight <= areaLeft then 0
          else math.min(columns.toLong, (bufRight - areaLeft - 1L) / slotWidth + 1L).toInt

        if firstRow < endRow && firstCol < endCol then
          val frames    = preset.frames.size
          val baseIndex = preset.frameIndexAt(elapsed)
          var row       = firstRow
          while row < endRow do
            val y   = (areaTop + row).toInt
            var col = firstCol
            while col < endCol do
              val offsetMod  = phase.offsetModAt(col, row, columns, area.height, frames)
              val frameIndex = math.floorMod(baseIndex + offsetMod, frames)
              val glyph      = preset.padded(frameIndex)
              val shade      = ramp.map: chosen =>
                val position = if frames <= 1 then 0.0 else frameIndex.toDouble / (frames - 1)
                style.withFg(chosen.at(position))
              val slotXLong  = areaLeft + col.toLong * slotWidth
              if slotXLong <= Int.MaxValue then
                val slotRight = math.min(Int.MaxValue.toLong, math.min(bufRight, slotXLong + slotWidth)).toInt
                RowCursor(buffer, y, slotXLong.toInt, slotRight).write(glyph, shade.getOrElse(style))
              col += 1
            row += 1
