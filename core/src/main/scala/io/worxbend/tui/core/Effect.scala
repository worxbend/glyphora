package io.worxbend.tui.core

import java.lang.ref.SoftReference

import scala.concurrent.duration.{Duration, DurationInt, DurationLong, FiniteDuration}

/** A post-render frame transform (the tachyonfx model, original implementation): widgets render normally, then active
  * effects mutate the rendered cells based on elapsed time.
  *
  * An effect holds no clock of its own — it is a pure function of the `elapsed` it is handed, which is what keeps the
  * combinators ([[Effect.sequence]], [[Effect.repeat]], …) composable and replayable. The flip side is that **the
  * caller owns the clock**: whoever calls [[process]], directly or through `Frame.applyEffect` in `tui-runtime`, must
  * remember when this particular effect started and pass the time since then. `TuiApp.runEffect` in `tui-dsl` keeps
  * that timestamp per active effect, so a DSL app gets it for free; an app driving a bare `Runner` has to keep it
  * itself. Passing time since the frame, or since the application started, compiles and type-checks but leaves the
  * effect pinned at progress 1.0 or oscillating out of phase.
  */
trait Effect:

  /** Transforms the rendered frame in place. `elapsed` is measured from this effect's own start — see the class doc. */
  def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit

  /** Total running time; `Duration.Inf` for effects that never finish (pulse, marquee). */
  def duration: Duration

  /** Whether `elapsed` has reached the end of a finite run; always false for an endless (`Duration.Inf`) effect. */
  final def isDone(elapsed: FiniteDuration): Boolean =
    duration match
      case finite: FiniteDuration => elapsed >= finite
      case _                      => false

  /** This effect confined to the cells `filter` accepts — see [[Effect.filtered]]. */
  final def filtered(filter: CellFilter): Effect = Effect.filtered(filter)(this)

  /** Drops any per-thread evaluation caches held by this effect or its children once finished. */
  private[core] def releaseCache(): Unit = ()

object Effect:

  /** `effect` confined to the cells `filter` accepts: every cell the filter rejects is put back exactly as it was
    * rendered once `effect` has run. The filter is asked about the cell as rendered, before `effect` touched it, so
    * `filtered(CellFilter.fg(Color.Red))(fadeOut(…))` keeps fading the red text however dark it has become.
    *
    * A continuation cell is not written back. Restoring the lead reclaims its filler, and writing that blank would
    * erase the wide grapheme the filter kept.
    *
    * Costs one snapshot of the buffer per frame. The duration is `effect`'s.
    */
  def filtered(filter: CellFilter)(effect: Effect): Effect =
    new Effect:
      def duration: Duration                                                 = effect.duration
      override private[core] def releaseCache(): Unit                        = effect.releaseCache()
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        val rendered = buffer.snapshot
        effect.process(elapsed, buffer, area)
        buffer.foreachIndex(area): (x, y, index) =>
          if !rendered.continuations(index) then
            val cell    = rendered.cells(index)
            val changed = !buffer.sameCell(buffer.cells(index), cell) || buffer.continuations(index)
            if changed && !filter.matches(cell, x, y, area) then
              val width = if rendered.isWideAt(x, index) then 2 else 1
              buffer.setMeasured(x, y, cell, width)

  /** `effect` played with a spatial shape: each cell runs through `effect` at its own progress, which `pattern` derives
    * from the whole run's progress and the cell's position — a fade that blooms from the centre is
    * `patterned(Pattern.radial(center))(fadeIn(…))`.
    *
    * Each cell's progress is rounded to one of [[PatternLevels]] steps, `effect` is evaluated over a scratch copy of
    * the rendered frame once per step a cell needs, and each cell takes its result from the evaluation at its own step;
    * so the cost of a frame is bounded by that step count, not by the area. Effects that move content between cells
    * (`slideIn`) compose too, though a cell then shows whatever its own step put there.
    *
    * '''Evaluations are cached across frames.''' An evaluation depends only on its step, the rendered frame and the
    * area — `effect` is a pure function of the `elapsed` it is handed, as every effect is — so while the rendered frame
    * underneath stays the same, a step evaluated on an earlier frame is reused rather than evaluated again. A whole run
    * over unchanging content then evaluates `effect` at most once per step, `PatternLevels + 1` times in all, however
    * many frames it spans; a frame whose content differs from the last one (compared cell by cell) starts the cache
    * afresh. The cache holds one area's worth of cells per step reached and is dropped when the run ends. It is kept
    * per thread, so one returned value can be shared by runners on different render threads; views on the same thread
    * that share one value stay correct but evaluate afresh whenever they alternate frames.
    *
    * The duration is `effect`'s; an endless `effect` has no run to spread over the area, so it plays unpatterned.
    */
  def patterned(pattern: Pattern)(effect: Effect): Effect =
    effect.duration match
      case total: FiniteDuration => PatternedEffect(pattern, effect, total)
      case _                     => effect

  /** How finely [[patterned]] resolves each cell's progress: 64 steps is smoother than a terminal's colour ramps show.
    */
  val PatternLevels: Int = 64

  /** Content fades up from the background: cell colors interpolate from black to their rendered values. */
  def fadeIn(duration: FiniteDuration, easing: Easing = Easing.QuadOut): Effect =
    fade(duration, easing, level = identity)

  /** Content fades away to black. */
  def fadeOut(duration: FiniteDuration, easing: Easing = Easing.QuadIn): Effect =
    fade(duration, easing, level = 1 - _)

  /** Cells materialize in a seeded pseudo-random order (tachyonfx's `coalesce`). */
  def coalesce(duration: FiniteDuration, easing: Easing = Easing.QuadOut, seed: Int = 42): Effect =
    scatter(duration, easing, seed, threshold = identity)

  /** Cells dissolve away in a seeded pseudo-random order. */
  def dissolve(duration: FiniteDuration, easing: Easing = Easing.QuadIn, seed: Int = 42): Effect =
    scatter(duration, easing, seed, threshold = 1 - _)

  /** Content reveals column by column, left to right. */
  def sweepIn(duration: FiniteDuration, easing: Easing = Easing.QuadOut): Effect =
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        val visibleColumns = math.round(progress * area.width).toInt
        eraseWhere(buffer, area)((x, _) => x - area.x >= visibleColumns)

  /** Content slides in from the right edge — [[slideIn]] travelling [[MotionDirection.Left]]. */
  def slideInFromRight(duration: FiniteDuration, easing: Easing = Easing.QuadOut): Effect =
    slideIn(MotionDirection.Left, duration, easing)

  /** Content slides into place travelling in `direction`: `Up` enters from the bottom edge, `Left` from the right one.
    * Cells the content has not reached yet are blank.
    */
  def slideIn(direction: MotionDirection, duration: FiniteDuration, easing: Easing = Easing.QuadOut): Effect =
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        val remaining        = 1 - progress
        // where the content currently sits relative to its resting place: a cell shows the source cell this far back
        val (shiftX, shiftY) = direction match
          case MotionDirection.Left  => (math.round(remaining * area.width).toInt, 0)
          case MotionDirection.Right => (-math.round(remaining * area.width).toInt, 0)
          case MotionDirection.Up    => (0, math.round(remaining * area.height).toInt)
          case MotionDirection.Down  => (0, -math.round(remaining * area.height).toInt)
        if shiftX != 0 || shiftY != 0 then
          val clipped = area.intersection(buffer.area)
          if !clipped.isEmpty then
            if math.abs(shiftX) >= area.width || math.abs(shiftY) >= area.height then buffer.fill(clipped, Cell.Empty)
            else
              val count = clipped.area
              val cells = new Array[Cell](count)
              val wide  = new Array[Boolean](count)
              buffer.foreachIndex(clipped): (x, y, idx) =>
                val i = (y - clipped.y) * clipped.width + (x - clipped.x)
                cells(i) = buffer.cells(idx)
                wide(i) = buffer.isWideAt(x, idx)
              var y     = clipped.y
              while y < clipped.bottom do
                // right to left, so a wide grapheme is written after the continuation column it then reclaims
                var x = clipped.right - 1
                while x >= clipped.x do
                  val sourceX = x - shiftX
                  val sourceY = y - shiftY
                  if clipped.contains(sourceX, sourceY) then
                    val srcIdx = (sourceY - clipped.y) * clipped.width + (sourceX - clipped.x)
                    setInsideMeasured(buffer, area, x, y, cells(srcIdx), if wide(srcIdx) then 2 else 1)
                  else buffer.setMeasured(x, y, Cell.Empty, 1)
                  x -= 1
                y += 1

  /** Cells reveal in reading order (row-major), like typing. */
  def typewriter(duration: FiniteDuration, easing: Easing = Easing.Linear): Effect =
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        val total   = area.area
        val visible = math.round(progress * total).toInt
        eraseWhere(buffer, area)((x, y) => (y - area.y) * area.width + (x - area.x) >= visible)

  /** Endless brightness oscillation with the given period, which is clamped to at least one millisecond. */
  def pulse(period: FiniteDuration = 1.second): Effect =
    new Effect:
      // the phase is computed at millisecond resolution, so a sub-millisecond period would divide by zero and unwind
      // the render loop; one millisecond is the shortest cycle that resolution can express (as in `Async.every`)
      private val periodMillis                                               = math.max(1L, period.toMillis)
      def duration: Duration                                                 = Duration.Inf
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        val phase      = (elapsed.toMillis % periodMillis).toDouble / periodMillis
        val brightness = PulseMidBrightness + PulseBrightnessSwing * math.sin(phase * 2 * math.Pi)
        mapCells(buffer, area)(style => withFgScaled(style, brightness))

  /** Shifts every text cell's foreground around the HSL wheel: by the end of the run its hue has turned `hue` degrees
    * and its saturation and lightness have moved by `saturation` and `lightness` (fractions, clamped to `[0, 1]` as
    * [[Color.hsl]] does). A cell with no foreground of its own is shifted from white. `target` picks the layer — see
    * [[ColorTarget]]; with `Background` every cell's background is shifted instead, a cell with none from black.
    */
  def hslShift(
      hue: Double,
      saturation: Double,
      lightness: Double,
      duration: FiniteDuration,
      easing: Easing = Easing.Linear,
      target: ColorTarget = ColorTarget.Foreground,
  ): Effect =
    def shifted(color: Color, progress: Double): Color =
      val (h, s, l) = Color.toHsl(color)
      Color.hsl(h + hue * progress, s + saturation * progress, l + lightness * progress)
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        mapLayers(buffer, area, target)(
          fg = style => style.withFg(shifted(style.fg.getOrElse(Color.White), progress)),
          bg = style => style.withBg(shifted(style.bg.getOrElse(Color.Black), progress)),
        )

  /** Paints every text cell's foreground towards `color`, reaching it at the end of the run (an RGB mix). `target`
    * picks the layer — see [[ColorTarget]]; a background is mixed from black where a cell has none of its own.
    */
  def paint(
      color: Color,
      duration: FiniteDuration,
      easing: Easing = Easing.Linear,
      target: ColorTarget = ColorTarget.Foreground,
  ): Effect =
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        if progress > 0 then
          mapLayers(buffer, area, target)(
            fg = style => style.withFg(Color.mix(style.fg.getOrElse(Color.White), color, progress)),
            bg = style => style.withBg(Color.mix(style.bg.getOrElse(Color.Black), color, progress)),
          )

  /** Scrambles a share of the text cells — `intensity` in `[0, 1]` of them — into [[GlitchGlyphs]] for the length of
    * the run, picking new cells and glyphs [[GlitchRate]] times a second. Seeded and a pure function of `elapsed`, so a
    * given moment always shows the same frame; the frame the run ends on is clean.
    */
  def glitch(intensity: Double, duration: FiniteDuration, seed: Int = 42): Effect =
    val total = duration
    new Effect:
      def duration: Duration                                                 = total
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        if elapsed < total && intensity > 0 then
          // which reshuffle this moment falls in, wrapped well inside Int so it can be folded into the noise seed
          val shuffle = Progress.steppedAtRate(elapsed, GlitchRate, GlitchShuffles)
          val frame   = seed + shuffle * NoiseMixSeed
          area.foreachPosition: (x, y) =>
            val cell = buffer.get(x, y)
            if !cell.isBlank && cellNoise(x, y, frame) < intensity then
              val glyph = (cellNoise(y, x, frame + 1) * GlitchGlyphs.length).toInt.min(GlitchGlyphs.length - 1)
              buffer.set(x, y, cell.copy(symbol = GlitchGlyphs(glyph)))

  /** The glyphs [[glitch]] scrambles cells into: block shades and line noise, all one column wide. */
  val GlitchGlyphs: IndexedSeq[String] =
    IndexedSeq("░", "▒", "▓", "█", "▚", "▞", "#", "%", "&", "@", "$", "*", "/", "\\")

  /** How many times a second [[glitch]] picks new cells and glyphs. */
  val GlitchRate: Double = 15.0

  private val GlitchShuffles: Int = 1 << 20

  /** Runs every text cell through `symbols` in order, then settles it on its real glyph: the run is cut into one more
    * step than there are symbols, and the last step is the content. The cell keeps its style throughout. An empty
    * `symbols` changes nothing. [[ShadeSymbols]] is the light-to-solid block ramp.
    */
  def evolve(symbols: Seq[String], duration: FiniteDuration, easing: Easing = Easing.Linear): Effect =
    val steps  = symbols.toIndexedSeq
    val widths = steps.map(CharWidth.ofCluster)
    new TimedEffect(duration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        // Back/Elastic easings dip below zero mid-flight; that shows the first symbol, the same as progress zero
        val step = math.max(0, math.min(steps.length, math.floor(progress * (steps.length + 1)).toInt))
        if step < steps.length then
          val symbol = steps(step)
          val width  = widths(step)
          buffer.foreachIndex(area): (x, y, index) =>
            val cell = buffer.cells(index)
            if !cell.isBlank then setInsideMeasured(buffer, area, x, y, cell.copy(symbol = symbol), width)

  /** Writes `cell` at `(x, y)` without letting it reach past `area`: a two-column cluster on the area's last column
    * would claim the column to its right, outside the effect's area, so it becomes a blank in its own style instead —
    * the same edge rule [[Buffer.fill]] and [[Buffer.blit]] apply.
    */
  private[core] def setInside(buffer: Buffer, area: Rect, x: Int, y: Int, cell: Cell): Unit =
    setInsideMeasured(buffer, area, x, y, cell, CharWidth.ofCluster(cell.symbol))

  /** [[setInside]] for a caller that already knows `cell`'s display width (`2` for wide, otherwise `1`). */
  private[core] def setInsideMeasured(buffer: Buffer, area: Rect, x: Int, y: Int, cell: Cell, width: Int): Unit =
    if x == area.right - 1 && width == 2 then buffer.setMeasured(x, y, Cell(" ", cell.style), 1)
    else buffer.setMeasured(x, y, cell, width)

  /** Light shade to full block — the default ramp for [[evolve]]. */
  val ShadeSymbols: Seq[String] = Seq("░", "▒", "▓", "█")

  /** `effect` played backwards: its end first, its start last. An endless effect has no end to start from and plays
    * unchanged.
    */
  def reversed(effect: Effect): Effect =
    effect.duration match
      case total: FiniteDuration =>
        new Effect:
          def duration: Duration                                                 = total
          override private[core] def releaseCache(): Unit                        = effect.releaseCache()
          def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
            val back = total - elapsed
            effect.process(if back > Duration.Zero then back else Duration.Zero, buffer, area)
            if elapsed >= total then effect.releaseCache()
      case _                     => effect

  /** `effect` forwards then backwards, in twice its duration, so it ends on the frame it began with — a flash that
    * comes back. An endless effect plays unchanged.
    */
  def pingPong(effect: Effect): Effect =
    effect.duration match
      case total: FiniteDuration =>
        new Effect:
          def duration: Duration                                                 = saturatingTimes(total, 2)
          override private[core] def releaseCache(): Unit                        = effect.releaseCache()
          def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
            // `total - (elapsed - total)` rather than `total * 2 - elapsed`: doubling a long span overflows
            val at =
              if elapsed <= total then elapsed
              else
                val back = total - (elapsed - total)
                if back > Duration.Zero then back else Duration.Zero
            effect.process(at, buffer, area)
            if total <= Duration.Zero || (elapsed >= total && (elapsed - total) >= total) then effect.releaseCache()
      case _                     => effect

  /** Runs `effects` one after another. */
  def sequence(effects: Effect*): Effect =
    val steps = effects.toIndexedSeq
    new Effect:
      def duration: Duration = steps.foldLeft(Duration.Zero: Duration)((acc, e) => saturatingPlus(acc, e.duration))
      override private[core] def releaseCache(): Unit                        = steps.foreach(_.releaseCache())
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        // a non-final effect is finished once `remaining` reaches its duration, so the next one starts. The last
        // effect is finished only *past* its duration: at the exact end it still paints, which is its end state.
        @scala.annotation.tailrec
        def findStep(index: Int, remaining: FiniteDuration): Unit =
          if index < steps.length then
            val step = steps(index)
            val last = index + 1 == steps.length
            step.duration match
              case finite: FiniteDuration if remaining > finite || (remaining == finite && !last) =>
                step.releaseCache()
                findStep(index + 1, remaining - finite)
              case _                                                                              =>
                step.process(remaining, buffer, area)
                if step.isDone(remaining) then step.releaseCache()
        findStep(0, elapsed)

  /** Runs `effects` simultaneously; done when the longest finishes. */
  def parallel(effects: Effect*): Effect =
    new Effect:
      def duration: Duration = effects.iterator.map(_.duration).maxOption.getOrElse(Duration.Zero)
      override private[core] def releaseCache(): Unit                        = effects.foreach(_.releaseCache())
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        effects.foreach { e =>
          e.process(elapsed, buffer, area)
          if e.isDone(elapsed) then e.releaseCache()
        }

  /** Waits `pause` before `effect` starts (the effect is held at progress zero during the wait). */
  def delay(pause: FiniteDuration, effect: Effect): Effect =
    new Effect:
      def duration: Duration                                                 = saturatingPlus(effect.duration, pause)
      override private[core] def releaseCache(): Unit                        = effect.releaseCache()
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        if elapsed >= pause then
          val afterPause = elapsed - pause
          effect.process(afterPause, buffer, area)
          if effect.isDone(afterPause) then effect.releaseCache()
        else effect.process(Duration.Zero, buffer, area)

  /** Repeats `effect` `times` times; `times <= 0` plays it not at all. */
  def repeat(effect: Effect, times: Int): Effect =
    new Effect:
      // "not at all" is a zero-length effect, not an undefined one: `Duration.Inf * 0` is `Duration.Undefined`, which
      // `isDone` can never satisfy, so the runtime would keep the effect (and its per-tick redraws) alive forever
      def duration: Duration                                                 =
        if times <= 0 then Duration.Zero else saturatingTimes(effect.duration, times)
      override private[core] def releaseCache(): Unit                        = effect.releaseCache()
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        if times > 0 then
          effect.duration match
            case finite: FiniteDuration if finite.toNanos > 0 =>
              val elapsedNanos = elapsed.toNanos
              val spanNanos    = finite.toNanos
              val cycle        = elapsedNanos / spanNanos
              val withinNanos  = elapsedNanos % spanNanos
              // a cycle boundary's modulo is 0, the start of the next cycle. The last boundary is the end state.
              if cycle < times then effect.process(withinNanos.nanos, buffer, area)
              else
                if cycle == times.toLong && withinNanos == 0L then effect.process(finite, buffer, area)
                effect.releaseCache()
            case _                                            =>
              effect.process(elapsed, buffer, area)
              if effect.isDone(elapsed) then effect.releaseCache()

  // ---- shared machinery ----

  // `pulse` oscillates each cell's brightness between 10% and 100% of its colour: the midpoint is where the sine sits
  // at phase zero, the swing is how far either side of it the sine reaches. Kept as the midpoint/swing pair the sine
  // consumes rather than as a min/max pair, so the numbers the curve uses are the numbers written here.
  private val PulseMidBrightness   = 0.55
  private val PulseBrightnessSwing = 0.45

  /** `span * times` for `times > 0`, saturating to [[Duration.Inf]] past what a `FiniteDuration` can hold rather than
    * throwing: `isDone` reads `duration` on every tick, so a throw there would end the render loop, not construction.
    */
  private def saturatingTimes(span: Duration, times: Int): Duration =
    span match
      case finite: FiniteDuration if finite.toNanos > Long.MaxValue / times => Duration.Inf
      case finite: FiniteDuration                                           => finite * times.toLong
      case endless                                                          => endless * times.toDouble

  /** `left + right`, saturating to [[Duration.Inf]] past what a `FiniteDuration` can hold, for the same reason as
    * [[saturatingTimes]].
    */
  private def saturatingPlus(left: Duration, right: Duration): Duration =
    (left, right) match
      case (l: FiniteDuration, r: FiniteDuration) if r.toNanos > 0 && l.toNanos > Long.MaxValue - r.toNanos =>
        Duration.Inf
      case _ => left + right

  private abstract class TimedEffect(val totalDuration: FiniteDuration, easing: Easing = Easing.Linear) extends Effect:
    def duration: Duration                                                       = totalDuration
    def transform(progress: Double, buffer: Buffer, area: Rect): Unit
    final def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
      transform(easing(Progress.normalized(elapsed, totalDuration)), buffer, area)

  /** Brightness ramp shared by [[fadeIn]] and [[fadeOut]]. `level` turns eased progress into the fraction of each
    * cell's colour that survives — `identity` fades content up, `1 - _` fades it down to black.
    */
  private def fade(totalDuration: FiniteDuration, easing: Easing, level: Double => Double): Effect =
    new TimedEffect(totalDuration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        val scale = level(progress)
        if scale < 1.0 then mapCells(buffer, area)(style => withFgScaled(style, scale))

  /** Seeded per-cell reveal shared by [[coalesce]] and [[dissolve]]. `threshold` turns eased progress into the noise
    * cutoff a cell must beat to stay hidden — `identity` reveals cells as progress rises, `1 - _` hides them.
    */
  private def scatter(totalDuration: FiniteDuration, easing: Easing, seed: Int, threshold: Double => Double): Effect =
    new TimedEffect(totalDuration, easing):
      def transform(progress: Double, buffer: Buffer, area: Rect): Unit =
        val cutoff = threshold(progress)
        eraseWhere(buffer, area)((x, y) => cellNoise(x, y, seed) >= cutoff)

  // the mixing constants of the integer hash `cellNoise` applies per cell — arbitrary large odd constants, chosen so
  // neighbouring coordinates and neighbouring seeds avalanche apart in the product
  private val NoiseMixX: Int     = 374761393
  private val NoiseMixY: Int     = 668265263
  private val NoiseMixSeed: Int  = 987654323
  private val NoiseFinalMix: Int = 1274126177

  /** Deterministic per-cell noise in `[0, 1)` — a small integer hash, stable across frames. */
  private def cellNoise(x: Int, y: Int, seed: Int): Double =
    var h = x * NoiseMixX + y * NoiseMixY + seed * NoiseMixSeed
    h = (h ^ (h >>> 13)) * NoiseFinalMix
    ((h ^ (h >>> 16)) & 0x7fffffff).toDouble / 0x80000000L.toDouble

  private inline def eraseWhere(buffer: Buffer, area: Rect)(inline hide: (Int, Int) => Boolean): Unit =
    buffer.foreachIndex(area): (x, y, index) =>
      if (!buffer.sameCell(buffer.cells(index), Cell.Empty) || buffer.continuations(index)) && hide(x, y) then
        buffer.setMeasured(x, y, Cell.Empty, 1)

  /** [[mapCells]] for the colour layers `target` names: `fg` on text cells, `bg` on every cell, each memoized. */
  private def mapLayers(buffer: Buffer, area: Rect, target: ColorTarget)(fg: Style => Style, bg: Style => Style): Unit =
    if target == ColorTarget.Foreground then mapCells(buffer, area)(fg)
    else
      val foreground = MemoizedStyleTransform(fg)
      val background = MemoizedStyleTransform(bg)
      buffer.restyleCells(area): cell =>
        background(if target.foreground && !cell.isBlank then foreground(cell.style) else cell.style)

  /** Replaces every non-blank cell's style in `area` with `transform` of it.
    *
    * `transform` must be a pure function of the style: the walk runs through a [[MemoizedStyleTransform]], which
    * re-derives the result only when the style actually changes. Without that, a whole-frame fade built a fresh `Color`
    * and `Style` for each of a frame's ten thousand cells to arrive at the same answer.
    */
  private def mapCells(buffer: Buffer, area: Rect)(transform: Style => Style): Unit =
    val memoized = MemoizedStyleTransform(transform)
    buffer.restyleCells(area)(cell => if cell.isBlank then cell.style else memoized(cell.style))

  /** Scales a style's foreground by `level`.
    *
    * `Color.rgb` rather than the bare `Rgb` constructor because the overshoot easings (`Back*`, `Elastic*`) dip below
    * zero mid-flight, and an unclamped negative channel would reach the terminal as a literal `38;2;-7;-7;-7`.
    */
  private def withFgScaled(style: Style, level: Double): Style =
    val (r, g, b) = Color.approximateRgb(style.fg.getOrElse(Color.White))
    style.withFg(
      Color.rgb(
        math.round(r * level).toInt,
        math.round(g * level).toInt,
        math.round(b * level).toInt,
      )
    )

/** The running form of [[Effect.patterned]], with its per-step evaluation cache kept per thread: each render thread
  * that runs one shared value gets its own [[PatternCache]], so two runners can never read each other's steps.
  */
private final class PatternedEffect(pattern: Pattern, effect: Effect, total: FiniteDuration) extends Effect:

  private val caches: ThreadLocal[PatternCache] = ThreadLocal.withInitial(() => PatternCache())

  def duration: Duration = total

  override private[core] def releaseCache(): Unit =
    caches.get().forget()
    effect.releaseCache()

  def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
    // one lookup per frame, not per cell
    val cache    = caches.get()
    val progress = Progress.normalized(elapsed, total)
    if !area.isEmpty then
      val state = cache.stateFor(buffer, area)
      // right to left, so a wide grapheme is written after the continuation column it then reclaims; the pattern reads
      // only positions, never the buffer, so the writes cannot change a later cell's step
      var y     = area.bottom - 1
      while y >= area.y do
        var x = area.right - 1
        while x >= area.x do
          val level  = levelOf(pattern(progress, x, y, area))
          val step   = state.evaluated(level) match
            case Some(known) => known
            case None        =>
              val fresh = evaluate(level, state.frame, state.scratch, area)
              state.evaluated(level) = Some(fresh)
              fresh
          val offset = (y - area.y) * area.width + (x - area.x)
          Effect.setInsideMeasured(
            buffer,
            area,
            x,
            y,
            step.cells(offset),
            if step.wide(offset) then 2 else 1,
          )
          x -= 1
        y -= 1
    // a finished run will not ask again; the cells are an area's worth per step, so do not keep them around
    if elapsed >= total then releaseCache()

  /** A cell's pattern progress as its step in `0..PatternLevels`. A user [[Pattern]] is only documented to answer in
    * `[0, 1]`, so anything outside is clamped (and `NaN` counts as not started): an unclamped step would cost an
    * evaluation and an area's worth of cached cells per distinct value, and a negative one a negative `elapsed`.
    */
  private def levelOf(local: Double): Int =
    if local.isNaN then 0 else math.round(math.max(0.0, math.min(1.0, local)) * Effect.PatternLevels).toInt

  /** `effect` at step `level` over a fresh copy of `rendered`, read back as the area's cells and wide flags in
    * row-major order.
    */
  private def evaluate(level: Int, rendered: Buffer, scratch: Buffer, area: Rect): PatternCache.Step =
    scratch.copyFrom(rendered)
    // the top step is `total` itself, not a division of it rounded down a few nanoseconds short of the end
    val at    =
      if level >= Effect.PatternLevels then total else (total.toNanos / Effect.PatternLevels * level).nanos
    effect.process(at, scratch, area)
    val count = area.area
    val cells =
      if area.intersection(scratch.area) == area then new Array[Cell](count)
      else Array.fill(count)(Cell.Empty)
    val wide  = new Array[Boolean](count)
    scratch.foreachIndex(area): (x, y, idx) =>
      val offset = (y - area.y) * area.width + (x - area.x)
      cells(offset) = scratch.cells(idx)
      wide(offset) = scratch.isWideAt(x, idx)
    PatternCache.Step(cells, wide)

/** One thread's [[PatternedEffect]] cache, held softly so GC can reclaim abandoned runs under memory pressure even when
  * no final `elapsed >= total` frame runs, and dropped deterministically via [[forget]] when the run finishes. Touched
  * only by the thread that owns it, so it needs no lock.
  */
private final class PatternCache:

  private var stateRef: Option[SoftReference[PatternCache.State]] = None

  /** The cached frame, reusable scratch buffer, and step table for `(buffer, area)`, re-evaluating only when the area
    * moved, the content changed, or GC cleared the soft reference. Reuses `frame` and `scratch` across content updates
    * whenever `buffer.area` stays the same.
    */
  def stateFor(buffer: Buffer, area: Rect): PatternCache.State =
    stateRef.flatMap(ref => Option(ref.get())) match
      case Some(state) if area == state.area && state.frame == buffer => state
      case Some(state) if state.frame.area == buffer.area             =>
        state.forgetSteps()
        state.frame.copyFrom(buffer)
        state.area = area
        state
      case _                                                          =>
        forget()
        val state = PatternCache.State(buffer.snapshot, Buffer(buffer.area), area)
        stateRef = Some(SoftReference(state))
        state

  /** Drops the frame, scratch buffer, and every evaluated step, for a finished run. */
  def forget(): Unit =
    stateRef.foreach(_.clear())
    stateRef = None

private object PatternCache:

  final class Step(val cells: Array[Cell], val wide: Array[Boolean])

  final class State(val frame: Buffer, val scratch: Buffer, var area: Rect):
    val evaluated: Array[Option[Step]] = Array.fill(Effect.PatternLevels + 1)(None)

    def forgetSteps(): Unit =
      var level = 0
      while level < evaluated.length do
        evaluated(level) = None
        level += 1
