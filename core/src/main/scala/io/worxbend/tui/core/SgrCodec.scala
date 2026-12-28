package io.worxbend.tui.core

/** The SGR (Select Graphic Rendition) grammar: a [[Style]] in, the escape sequence that paints it out, under an
  * [[AnsiColors]] policy.
  *
  * The one copy of that grammar. `terminal.Sgr` (the frame encoder's codec), [[BufferExport.ansi]] and
  * [[BufferExport.ansiLines]] all write through it, so a new [[Style]] field or a corrected code is added once and
  * reaches the screen, print mode and every export alike. It lives in `tui-core` because the exports do, and the module
  * tiers only point downward. Pure; callable from any thread.
  */
private[tui] object SgrCodec:

  private val Esc = "\u001b"

  /** Full SGR sequence for `style`, starting from a reset so no previous attribute leaks through. */
  def absolute(style: Style, colors: AnsiColors): String =
    val codes = StringBuilder()
    appendAbsolute(codes, style, colors)
    codes.result()

  /** Appends the full SGR sequence for `style` directly to `out`, avoiding intermediate builder/string allocations. */
  def appendAbsolute(out: StringBuilder, style: Style, colors: AnsiColors): Unit =
    val _         = out.append(Esc).append("[0")
    val effective = colors.legible(style)
    if colors.emitsColor then
      effective.fg match
        case Some(color) =>
          val _ = out.append(';')
          appendColorCode(out, colors.downsample(color), ForegroundBase)
        case None        => ()
      effective.bg match
        case Some(color) =>
          val _ = out.append(';')
          appendColorCode(out, colors.downsample(color), BackgroundBase)
        case None        => ()
    val _         = appendModifiers(out, Modifiers.bits(effective.modifiers), wroteAny = true)
    // the styled-underline selector is a text attribute (kept without colour); the underline color is a color (dropped)
    appendUnderlineStyle(out, effective.underlineStyle)
    if colors.emitsColor then
      effective.underlineColor match
        case Some(color) if color != Color.Reset =>
          val _ = out.append(';')
          appendUnderlineColorCode(out, colors.downsample(color))
        case _                                   => ()
    val _         = out.append('m')

  /** The SGR that moves a terminal already showing `from` to showing `to`, writing only what actually changed; the
    * empty string when the two render identically. Falls back to `absolute(to, colors)` byte for byte whenever the
    * difference cannot be expressed safely as a delta (see `deltaIsSafe`). The caller must know the terminal is in
    * exactly `from`.
    */
  def delta(from: Style, to: Style, colors: AnsiColors): String =
    if from == to then ""
    else
      val codes = StringBuilder()
      appendDelta(codes, from, to, colors)
      codes.result()

  /** Appends the SGR delta from `from` to `to` directly to `out`, writing nothing when the two render identically. */
  def appendDelta(out: StringBuilder, from: Style, to: Style, colors: AnsiColors): Unit =
    if from != to then
      val before = colors.legible(from)
      val after  = colors.legible(to)
      if !deltaIsSafe(before, after, colors) then appendAbsolute(out, to, colors)
      else appendDeltaCodes(out, before, after, colors)

  /** Whether the step from `from` to `to` can be written as a delta at all.
    *
    * Turning an attribute *off* needs a reset code, and three of them are either not universally implemented or too
    * blunt to use here:
    *
    *   - SGR 59 ("default underline colour") is missing from several emulators, so dropping an underline colour back to
    *     the terminal default cannot be done by delta. When colours are not emitted the underline colour never is
    *     either, so a change to it is not a difference at all.
    *   - The `4:0` styled-underline selector has the same patchy support, so any change of [[UnderlineStyle]] — into,
    *     out of, or between the styled forms — takes the absolute path.
    *   - SGR 24 ("no underline") clears the styled underline along with the plain one. So switching the plain
    *     [[Modifiers.Underline]] flag on or off while a styled underline is in force would silently take the style with
    *     it; that combination also takes the absolute path.
    */
  private def deltaIsSafe(from: Style, to: Style, colors: AnsiColors): Boolean =
    val underlineStyleUnchanged = from.underlineStyle == to.underlineStyle
    val underlineFlagUnchanged  = from.modifiers.hasAny(Modifiers.Underline) == to.modifiers.hasAny(Modifiers.Underline)
    val underlineColorKept      =
      !colors.emitsColor || hasNonResetColor(to.underlineColor) || !underlineColorDiffers(
        from.underlineColor,
        to.underlineColor,
      )
    underlineStyleUnchanged &&
    (underlineFlagUnchanged || to.underlineStyle == UnderlineStyle.None) &&
    underlineColorKept

  /** Builds the delta itself directly into `out`. Only called once `deltaIsSafe` has agreed the step is expressible. */
  private def appendDeltaCodes(out: StringBuilder, from: Style, to: Style, colors: AnsiColors): Unit =
    var wroteAny    = false
    val fromBits    = Modifiers.bits(from.modifiers)
    val toBits      = Modifiers.bits(to.modifiers)
    val removedBits = FlagBits.without(fromBits, toBits)
    // Flags that have to be stated again because the reset code for one of them also cleared a sibling that survives:
    // SGR 22 clears bold *and* dim, and SGR 25 clears both blink rates. Dropping bold from a bold+dim style therefore
    // has to write `22;2`, not a bare `22`, or the dim goes with it. Collected first so each reset is written once.
    var reassert    = 0
    if !FlagBits.isEmpty(removedBits) then
      var i = 0
      while i < ResetFlags.length do
        val group = ResetFlags(i)
        if FlagBits.hasAny(removedBits, group) then
          wroteAny = appendSep(out, wroteAny)
          val _ = out.append(ResetSgrCodes(i))
          reassert = FlagBits.union(reassert, FlagBits.intersect(toBits, group))
        i += 1
    val addedBits   = FlagBits.union(FlagBits.without(toBits, fromBits), reassert)
    wroteAny = appendModifiers(out, addedBits, wroteAny)
    if colors.emitsColor then
      // `Color.Reset` is SGR 39/49, "back to the terminal's own colour", which is exactly what a colour going from
      // `Some` to `None` means. A policy passes `Reset` through untouched at every rung rather than thresholding it —
      // otherwise "let the terminal choose" would come back out of a two-tone policy as "paint it white".
      if from.fg != to.fg then
        wroteAny = appendSep(out, wroteAny)
        appendColorCode(out, to.fg.fold(Color.Reset)(colors.downsample), ForegroundBase)
      if from.bg != to.bg then
        wroteAny = appendSep(out, wroteAny)
        appendColorCode(out, to.bg.fold(Color.Reset)(colors.downsample), BackgroundBase)
      if underlineColorDiffers(from.underlineColor, to.underlineColor) then
        to.underlineColor match
          case Some(color) if color != Color.Reset =>
            wroteAny = appendSep(out, wroteAny)
            appendUnderlineColorCode(out, colors.downsample(color))
          case _                                   => ()
    if wroteAny then
      val _ = out.append('m')

  private def appendSep(out: StringBuilder, wroteAny: Boolean): Boolean =
    val _ = if wroteAny then out.append(';') else out.append(Esc).append('[')
    true

  private def hasNonResetColor(color: Option[Color]): Boolean =
    color match
      case Some(c) => c != Color.Reset
      case None    => false

  private def underlineColorDiffers(from: Option[Color], to: Option[Color]): Boolean =
    (from, to) match
      case (Some(a), Some(b)) =>
        val aSet = a != Color.Reset
        val bSet = b != Color.Reset
        if aSet != bSet then true
        else if !aSet then false
        else a != b
      case _                  => hasNonResetColor(from) != hasNonResetColor(to)

  /** SGR 4:n styled-underline selectors; `None`/`Straight` defer to the plain `4` from `ModifierCodes`. */
  private def appendUnderlineStyle(out: StringBuilder, style: UnderlineStyle): Unit =
    style match
      case UnderlineStyle.None | UnderlineStyle.Straight => ()
      case UnderlineStyle.Double                         => val _ = out.append(";4:2")
      case UnderlineStyle.Curly                          => val _ = out.append(";4:3")
      case UnderlineStyle.Dotted                         => val _ = out.append(";4:4")
      case UnderlineStyle.Dashed                         => val _ = out.append(";4:5")

  /** SGR 58 sets the underline color independently of the foreground; 256/truecolor forms mirror SGR 38. */
  private def appendUnderlineColorCode(out: StringBuilder, color: Color): Unit =
    color match
      case Color.Indexed(index) =>
        val _ = out.append("58:5:").append(Color.clampIndex(index))
      case other                =>
        // `Color.approximateRgb` clamps, which is the point of routing an `Rgb` through it as well as a named colour:
        // the channels of an `Rgb` are whatever the caller passed, and an out-of-range one must not reach the terminal.
        val (r, g, b) = Color.approximateRgb(other)
        val _         = out.append("58:2::").append(r).append(':').append(g).append(':').append(b)

  /** The base SGR code of the foreground colour group; every other foreground code is an offset from it. */
  private val ForegroundBase = 30

  /** The background group sits ten codes above the foreground one, and mirrors it entry for entry. */
  private val BackgroundBase = 40

  /** One SGR colour code, offset from `base` — 30 for the foreground, 40 for the background.
    *
    * Foreground and background differ by nothing but that constant (ECMA-48 §8.3.117-118): the eight named colours are
    * `base + 0` to `base + 7`, their bright variants sit 60 codes higher, `Reset` is `base + 9`, and the 256-colour and
    * truecolour extensions (ISO 8613-6) share the selector `base + 8`. Encoding that once means a new [[Color]] case or
    * a corrected SGR form cannot be added to one half and forgotten in the other.
    *
    * The match stays explicit rather than deriving the offset from `Color.ordinal`, so adding an enum case still fails
    * compilation instead of silently emitting a wrong code.
    */
  private def appendColorCode(out: StringBuilder, color: Color, base: Int): Unit =
    color match
      case Color.Reset          => val _ = out.append(base + 9)
      case Color.Black          => val _ = out.append(base + 0)
      case Color.Red            => val _ = out.append(base + 1)
      case Color.Green          => val _ = out.append(base + 2)
      case Color.Yellow         => val _ = out.append(base + 3)
      case Color.Blue           => val _ = out.append(base + 4)
      case Color.Magenta        => val _ = out.append(base + 5)
      case Color.Cyan           => val _ = out.append(base + 6)
      case Color.White          => val _ = out.append(base + 7)
      case Color.BrightBlack    => val _ = out.append(base + 60)
      case Color.BrightRed      => val _ = out.append(base + 61)
      case Color.BrightGreen    => val _ = out.append(base + 62)
      case Color.BrightYellow   => val _ = out.append(base + 63)
      case Color.BrightBlue     => val _ = out.append(base + 64)
      case Color.BrightMagenta  => val _ = out.append(base + 65)
      case Color.BrightCyan     => val _ = out.append(base + 66)
      case Color.BrightWhite    => val _ = out.append(base + 67)
      // Both extended forms clamp: an index or a channel outside `0..255` is not a valid CSI parameter, and a negative
      // one is not even syntactically SGR — a terminal that gives up on the sequence prints the remainder on screen.
      case Color.Indexed(index) =>
        val _ = out.append(base + 8).append(";5;").append(Color.clampIndex(index))
      case rgb: Color.Rgb       =>
        val (r, g, b) = Color.approximateRgb(rgb)
        val _         = out.append(base + 8).append(";2;").append(r).append(';').append(g).append(';').append(b)

  private def appendModifiers(out: StringBuilder, bits: Int, wroteAny: Boolean): Boolean =
    var emitted = wroteAny
    if !FlagBits.isEmpty(bits) then
      var i = 0
      while i < ModifierFlags.length do
        if FlagBits.hasAny(bits, ModifierFlags(i)) then
          emitted = appendSep(out, emitted)
          val _ = out.append(ModifierSgrCodes(i))
        i += 1
    emitted

  /** Every text attribute with its SGR code, in the order they are emitted.
    *
    * Parallel primitive `Int` and `String` arrays rather than `List[(Modifiers, String)]`: `sgr` runs once per style
    * change on a frame, and avoiding tuples, boxed `Modifiers`, and `foreach` closures keeps the render path
    * allocation- free for modifier lookups.
    */
  private val ModifierFlags: Array[Int] =
    Array(
      Modifiers.bits(Modifiers.Bold),
      Modifiers.bits(Modifiers.Dim),
      Modifiers.bits(Modifiers.Italic),
      Modifiers.bits(Modifiers.Underline),
      Modifiers.bits(Modifiers.Blink),
      Modifiers.bits(Modifiers.RapidBlink),
      Modifiers.bits(Modifiers.Reverse),
      Modifiers.bits(Modifiers.Hidden),
      Modifiers.bits(Modifiers.CrossedOut),
    )

  private val ModifierSgrCodes: Array[String] =
    Array("1", "2", "3", "4", "5", "6", "7", "8", "9")

  /** The reset code for each group of text attributes, in the order they are emitted.
    *
    * Grouped rather than one entry per flag because ECMA-48 does not give every attribute its own "off" code: SGR 22
    * turns off bold *and* dim, and SGR 25 turns off both blink rates. `buildDelta` therefore works group by group,
    * writing each reset at most once and restating whichever members of the group survive.
    */
  private val ResetFlags: Array[Int] =
    Array(
      Modifiers.bits(Modifiers.Bold | Modifiers.Dim),
      Modifiers.bits(Modifiers.Italic),
      Modifiers.bits(Modifiers.Underline),
      Modifiers.bits(Modifiers.Blink | Modifiers.RapidBlink),
      Modifiers.bits(Modifiers.Reverse),
      Modifiers.bits(Modifiers.Hidden),
      Modifiers.bits(Modifiers.CrossedOut),
    )

  private val ResetSgrCodes: Array[String] =
    Array("22", "23", "24", "25", "27", "28", "29")

  require(ModifierFlags.length == ModifierSgrCodes.length)
  require(ResetFlags.length == ResetSgrCodes.length)
  Modifiers.requireCovered(ModifierFlags.toSeq.map(Modifiers.fromBits), "SgrCodec.ModifierCodes")
  Modifiers.requireCovered(ResetFlags.toSeq.map(Modifiers.fromBits), "SgrCodec.ResetCodes")
