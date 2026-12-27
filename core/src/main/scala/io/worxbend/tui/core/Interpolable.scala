package io.worxbend.tui.core

/** A type whose values can be linearly interpolated between `from` and `to` at fraction `t`.
  *
  * `t = 0.0` yields `from` and `t = 1.0` yields `to`. Easing curves such as `Easing.BackOut` or underdamped [[Spring]]
  * motions can supply `t` outside `0.0..1.0`: numeric and geometric instances extrapolate naturally (with saturating
  * integer rounding and non-negative rectangle extents), while [[Color]] clamps through [[Color.mix]] while preserving
  * exact endpoint values outside `0.0..1.0`.
  *
  * A `NaN` factor resolves to `0.0` (the `from` end) so a degenerate clock or easing sample cannot propagate `NaN`
  * through a view.
  */
trait Interpolable[A]:
  /** Value at interpolation factor `t` between `from` (`0.0`) and `to` (`1.0`). */
  def interpolate(from: A, to: A, t: Double): A

object Interpolable:

  /** Linearly interpolates `Double` values, allowing overshoot and guarding wide bounds against overflow. */
  given double: Interpolable[Double] with
    def interpolate(from: Double, to: Double, t: Double): Double =
      lerpDouble(from, to, t)

  /** Linearly interpolates `Int` values, rounding half up and saturating at `Int.MinValue` / `Int.MaxValue`. */
  given int: Interpolable[Int] with
    def interpolate(from: Int, to: Int, t: Double): Int =
      lerpInt(from, to, t)

  /** Linearly interpolates [[Color]] values in RGB space via [[Color.mix]], clamping `t` to `0.0..1.0` and preserving
    * exact `from` / `to` values (including named and indexed colors) at or beyond the endpoints.
    */
  given color: Interpolable[Color] with
    def interpolate(from: Color, to: Color, t: Double): Color =
      val factor = if t.isNaN then 0.0 else t
      if factor <= 0.0 then from
      else if factor >= 1.0 then to
      else Color.mix(from, to, factor)

  /** Linearly interpolates [[Position]] coordinates, rounding each axis half up and saturating on overflow. */
  given position: Interpolable[Position] with
    def interpolate(from: Position, to: Position, t: Double): Position =
      Position(lerpInt(from.x, to.x, t), lerpInt(from.y, to.y, t))

  /** Linearly interpolates [[Rect]] origin and extent, rounding each component half up, saturating on overflow, and
    * clamping `width` and `height` to be non-negative.
    */
  given rect: Interpolable[Rect] with
    def interpolate(from: Rect, to: Rect, t: Double): Rect =
      Rect(
        lerpInt(from.x, to.x, t),
        lerpInt(from.y, to.y, t),
        math.max(0, lerpInt(from.width, to.width, t)),
        math.max(0, lerpInt(from.height, to.height, t)),
      )

  private def lerpDouble(from: Double, to: Double, t: Double): Double =
    val factor = if t.isNaN then 0.0 else t
    if factor == 0.0 then from
    else if factor == 1.0 then to
    else if from == to then from
    else
      val span = to - from
      if span.isInfinite then from * (1.0 - factor) + to * factor
      else from + span * factor

  private def lerpInt(from: Int, to: Int, t: Double): Int =
    val factor = if t.isNaN then 0.0 else t
    if factor == 0.0 then from
    else if factor == 1.0 then to
    else if from == to then from
    else
      val sample = from.toDouble + (to.toDouble - from.toDouble) * factor
      math.max(Int.MinValue.toLong, math.min(Int.MaxValue.toLong, math.round(sample))).toInt
