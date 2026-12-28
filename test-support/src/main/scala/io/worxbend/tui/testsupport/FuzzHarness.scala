package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{Constraint, Rect, RgbaImage}

/** Deterministic, seed-reproducible pseudo-random generator for fuzz and property tests.
  *
  * Backed by a self-contained SplitMix64 state machine so sequences are bit-for-bit identical across JDK releases and
  * platforms. Every generator avoids unbounded allocation and mixes normal inputs with boundary values (Unicode CJK,
  * emoji ZWJ, combining marks, bidi overrides, control bytes, ANSI/CSI/OSC/DCS escapes, degenerate rects, extreme
  * floats).
  */
final class FuzzGen private[testsupport] (private var state: Long):

  /** Returns the next 64-bit pseudo-random value. */
  def nextLong(): Long =
    state += FuzzGen.GoldenGamma
    FuzzGen.mix64(state)

  /** Returns the next 32-bit pseudo-random integer. */
  def nextInt(): Int = nextLong().toInt

  /** Returns a uniformly distributed integer in `[0, bound)`. */
  def nextInt(bound: Int): Int =
    require(bound > 0, s"bound must be positive, got $bound")
    val b         = bound.toLong
    val limit     = (1L << 31) - ((1L << 31) % b)
    var candidate = nextInt() & 0x7fffffff
    while candidate.toLong >= limit do candidate = nextInt() & 0x7fffffff
    (candidate.toLong % b).toInt

  /** Returns a uniformly distributed integer in `[min, maxInclusive]`. */
  def nextIntBetween(min: Int, maxInclusive: Int): Int =
    require(min <= maxInclusive, s"empty range [$min, $maxInclusive]")
    val span = maxInclusive.toLong - min.toLong + 1L
    if span <= Int.MaxValue.toLong then min + nextInt(span.toInt)
    else
      val raw = nextLong()
      (min.toLong + java.lang.Long.remainderUnsigned(raw, span)).toInt

  /** Returns a pseudo-random boolean. */
  def nextBoolean(): Boolean = (nextLong() & 1L) != 0L

  /** Returns a pseudo-random `Double` in `[0.0, 1.0)`. */
  def nextDouble(): Double = (nextLong() >>> 11) * FuzzGen.DoubleUnit

  /** Returns a `Double` mixing ordinary values with `0.0`, `-0.0`, `NaN`, infinities, and extreme magnitudes. */
  def nextDoubleSpecial(): Double =
    nextInt(16) match
      case 0 => Double.NaN
      case 1 => Double.PositiveInfinity
      case 2 => Double.NegativeInfinity
      case 3 => 0.0
      case 4 => -0.0
      case 5 => Double.MaxValue
      case 6 => Double.MinValue
      case 7 => Double.MinPositiveValue
      case 8 => -1e100
      case 9 => 1e100
      case _ => (nextDouble() - 0.5) * 1000.0

  /** Selects one element uniformly from non-empty `values`. */
  def choose[A](values: IndexedSeq[A]): A =
    require(values.nonEmpty, "cannot choose from empty sequence")
    values(nextInt(values.length))

  /** Generates a byte array of length `0..maxLen`, mixing ASCII, control bytes, ESC, and high UTF-8/arbitrary bytes. */
  def nextByteArray(maxLen: Int = 128): Array[Byte] =
    val len = nextInt(math.max(0, maxLen) + 1)
    val out = new Array[Byte](len)
    var i   = 0
    while i < len do
      out(i) = nextInt(8) match
        case 0 => 0x1b.toByte
        case 1 => choose(FuzzGen.ControlBytes)
        case _ => nextInt(256).toByte
      i += 1
    out

  /** Generates a printable ASCII string of length `0..maxLen`. */
  def nextAsciiString(maxLen: Int = 64): String =
    val len = nextInt(math.max(0, maxLen) + 1)
    val sb  = StringBuilder(len)
    var i   = 0
    while i < len do
      sb.append((0x20 + nextInt(0x7f - 0x20)).toChar)
      i += 1
    sb.result()

  /** Generates a Unicode stress string mixing ASCII, Latin-1, combining marks, CJK wide glyphs, emoji/ZWJ, bidi
    * overrides/isolates, control characters, unpaired surrogates, and `NUL`/`DEL`.
    */
  def nextUnicodeString(maxChunks: Int = 48): String =
    val chunks = nextInt(math.max(0, maxChunks) + 1)
    val sb     = StringBuilder()
    var i      = 0
    while i < chunks do
      nextInt(10) match
        case 0 => sb.append(choose(FuzzGen.CjkSamples))
        case 1 => sb.append(choose(FuzzGen.EmojiSamples))
        case 2 => sb.append(choose(FuzzGen.CombiningSamples))
        case 3 => sb.append(choose(FuzzGen.BidiSamples))
        case 4 => sb.append(choose(FuzzGen.ControlStrings))
        case 5 => sb.append(choose(FuzzGen.SurrogateEdgeSamples))
        case _ => sb.append((0x20 + nextInt(0x7f - 0x20)).toChar)
      i += 1
    sb.result()

  /** Generates a string mixing plain/Unicode text with well-formed and malformed ANSI/CSI/OSC/DCS/APC/SS3 sequences. */
  def nextAnsiString(maxChunks: Int = 32): String =
    val chunks = nextInt(math.max(0, maxChunks) + 1)
    val sb     = StringBuilder()
    var i      = 0
    while i < chunks do
      nextInt(6) match
        case 0 => sb.append(choose(FuzzGen.AnsiFragments))
        case 1 =>
          // Random CSI sequence with possible private prefix, sub-params, or truncation
          sb.append('\u001b').append('[')
          if nextBoolean() then sb.append(choose(FuzzGen.CsiPrefixes))
          val params = nextInt(6)
          var p      = 0
          while p < params do
            if p > 0 then sb.append(if nextInt(4) == 0 then ':' else ';')
            if nextInt(5) != 0 then sb.append(nextInt(300))
            p += 1
          if nextInt(5) != 0 then sb.append((0x40 + nextInt(0x7f - 0x40)).toChar)
        case 2 =>
          // Random OSC/DCS/APC control string, occasionally unterminated
          val intro = choose(FuzzGen.ControlIntros)
          sb.append(intro).append(nextAsciiString(16))
          nextInt(3) match
            case 0 => sb.append('\u0007')
            case 1 => sb.append("\u001b\\")
            case _ => ()
        case 3 => sb.append(choose(FuzzGen.CjkSamples))
        case 4 => sb.append(choose(FuzzGen.EmojiSamples))
        case _ => sb.append(nextAsciiString(8))
      i += 1
    sb.result()

  /** Generates a `Rect` including zero/edge dimensions (and optionally negative coordinates). */
  def nextRect(maxCoord: Int = 40, maxDim: Int = 40, allowNegative: Boolean = false): Rect =
    val minC = if allowNegative then -maxCoord else 0
    val x    = nextIntBetween(minC, maxCoord)
    val y    = nextIntBetween(minC, maxCoord)
    val w    = nextInt(math.max(0, maxDim) + 1)
    val h    = nextInt(math.max(0, maxDim) + 1)
    Rect(x, y, w, h)

  /** Generates a list of layout [[Constraint]]s covering every variant and edge values. */
  def nextConstraints(maxCount: Int = 8): Seq[Constraint] =
    val len = nextInt(math.max(0, maxCount) + 1)
    Vector.fill(len) {
      nextInt(6) match
        case 0 => Constraint.Length(nextIntBetween(0, 64))
        case 1 => Constraint.Percentage(nextIntBetween(0, 120))
        case 2 =>
          val denom = if nextInt(10) == 0 then 0 else nextIntBetween(1, 16)
          val num   = nextIntBetween(0, 16)
          Constraint.Ratio(num, if denom == 0 then 1 else denom)
        case 3 => Constraint.Min(nextIntBetween(0, 40))
        case 4 => Constraint.Max(nextIntBetween(0, 64))
        case _ => Constraint.Fill(if nextInt(8) == 0 then 0 else nextIntBetween(1, 10))
    }

  /** Generates a small [[RgbaImage]] including 1x1, transparent pixels, and random color data. */
  def nextRgbaImage(maxDim: Int = 20): RgbaImage =
    val w = nextIntBetween(1, math.max(1, maxDim))
    val h = nextIntBetween(1, math.max(1, maxDim))
    RgbaImage.tabulate(w, h) { (_, _) =>
      nextInt(5) match
        case 0 => 0x00000000
        case 1 => 0xff000000
        case 2 => 0xffffffff
        case _ => nextInt()
    }

private[testsupport] object FuzzGen:
  private val GoldenGamma: Long  = 0x9e3779b97f4a7c15L
  private val DoubleUnit: Double = 1.0 / (1L << 53).toDouble

  private[testsupport] def mix64(input: Long): Long =
    var z = input
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL
    z ^ (z >>> 31)

  private val ControlBytes: IndexedSeq[Byte] =
    IndexedSeq(0x00, 0x07, 0x08, 0x09, 0x0a, 0x0d, 0x1b, 0x1f, 0x7f).map(_.toByte)

  private val CjkSamples: IndexedSeq[String] =
    IndexedSeq("漢", "字", "東", "京", "한", "글", "Ａ", "Ｂ", "全", "角")

  private val EmojiSamples: IndexedSeq[String] =
    IndexedSeq("😀", "🎉", "👨‍👩‍👧‍👦", "🇺🇸", "👩🏽‍💻", "❤\ufe0f", "🧪", "1\ufe0f\u20e3")

  private val CombiningSamples: IndexedSeq[String] =
    IndexedSeq("e\u0301", "a\u0308\u0323", "\u0301", "\u200d", "\ufe0f", "Z\u0336")

  private val BidiSamples: IndexedSeq[String] =
    IndexedSeq("\u202e", "\u202a", "\u202c", "\u2066", "\u2069", "\u200e", "\u200f", "\u061c")

  private val ControlStrings: IndexedSeq[String] =
    IndexedSeq("\u0000", "\u0007", "\u0008", "\t", "\n", "\r", "\u001b", "\u007f", "\u0080", "\u009b", "\u009c")

  private val SurrogateEdgeSamples: IndexedSeq[String] =
    IndexedSeq("\ud800", "\udfff", "\ud83d", "\ude00")

  private val CsiPrefixes: IndexedSeq[String] = IndexedSeq("?", ">", "=", "<")

  private val ControlIntros: IndexedSeq[String] = IndexedSeq("\u001b]", "\u001bP", "\u001b_")

  private val AnsiFragments: IndexedSeq[String] = IndexedSeq(
    "\u001b[0m",
    "\u001b[1;38;2;255;128;0m",
    "\u001b[38;5;196;48;5;232m",
    "\u001b[4:3m",
    "\u001b[2J",
    "\u001b[H",
    "\u001b[10;20r",
    "\u001b[r",
    "\u001b[?1049h",
    "\u001b[?1049l",
    "\u001b[?25l",
    "\u001b[?25h",
    "\u001b[200~hello\u001b[201~",
    "\u001b[<0;10;5M",
    "\u001b[<64;1;1m",
    "\u001b[M !#",
    "\u001b[97;5:3u",
    "\u001b[1;5A",
    "\u001b[48;24;80;480;640t",
    "\u001b]8;;https://example.com\u001b\\link\u001b]8;;\u001b\\",
    "\u001b]8;;javascript:alert(1)\u0007bad\u001b]8;;\u0007",
    "\u001b]0;title\u0007",
    "\u001bOA",
    "\u001b7",
    "\u001b8",
    "\u001bc",
    "\u001b[",
    "\u001b",
    "\u001b[99999999999999999999m",
    "\u001b]52;c;YQ==\u001b\\",
  )

/** Deterministic, seed-reproducible fuzz/property test runner.
  *
  * Every iteration derives its own sub-seed from `(seed, iteration)`, so any failure prints the exact `seed` and
  * `iteration` needed to replay the single failing input with [[checkAt]].
  */
object FuzzHarness:

  /** Default reproducible seed used when callers do not supply one. */
  val DefaultSeed: Long = 0x5eed_cafe_beef_1234L

  private val IterationStride: Long = 0x9e3779b97f4a7c15L

  /** Runs `body` for `iterations` deterministic steps derived from `seed`. Fails with an `AssertionError` naming
    * `name`, `seed`, `iteration`, and `iterSeed` on the first failure.
    */
  def check(name: String, seed: Long = DefaultSeed, iterations: Int = 500)(body: FuzzGen => Unit): Unit =
    require(iterations > 0, s"iterations must be positive, got $iterations")
    var i = 0
    while i < iterations do
      checkAt(name, seed, i)(body)
      i += 1

  /** Replays a single deterministic iteration `(seed, iteration)` of a fuzz check. */
  def checkAt(name: String, seed: Long, iteration: Int)(body: FuzzGen => Unit): Unit =
    val iterSeed = FuzzGen.mix64(seed + iteration.toLong * IterationStride)
    val gen      = new FuzzGen(iterSeed)
    try body(gen)
    catch
      case fatal: (VirtualMachineError | LinkageError) => throw fatal
      case error: Throwable                            =>
        val detail = Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getSimpleName)
        throw new AssertionError(
          s"Fuzz check '$name' failed at iteration $iteration (seed=${seed}L, iterSeed=${iterSeed}L): $detail",
          error,
        )
