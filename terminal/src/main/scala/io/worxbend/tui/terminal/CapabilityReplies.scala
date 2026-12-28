package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Color, ColorScheme}

/** Reads a terminal's replies to the capability queries into a [[TerminalCapabilities]].
  *
  * Pure, and separate from the decoder that receives those replies, so the wire formats can be read against their
  * specifications — and tested — without a terminal, a thread, or a timeout anywhere in sight.
  *
  * Five reply shapes matter. Four are CSI sequences whose parameters begin with `?`, the fifth is an OSC string:
  *   - **DECRPM**, `CSI ? mode ; state $ y` — the answer to "is this DEC private mode recognised?". `state` is 0 for
  *     "not recognised" and 1/2/3/4 for set, reset, permanently set and permanently reset. Only 0 is a [[Support.No]].
  *   - **Kitty keyboard**, `CSI ? flags u` — sent only by a terminal that implements the protocol, so its arrival is
  *     the answer and its contents do not matter.
  *   - **Colour-scheme report**, `CSI ? 997 ; state n` — the answer to `CSI ? 996 n`, and what a terminal with mode
  *     2031 on sends whenever the scheme changes. 1 is dark, 2 is light.
  *   - **OSC 11**, `ESC ] 11 ; rgb:RRRR/GGGG/BBBB ST` — the background colour, answered to `ESC ] 11 ; ? ST`.
  *   - **DA1**, `CSI ? … c` — the primary device attributes reply. Every terminal answers it, which is what makes it
  *     the fence: terminals answer queries in the order they arrived, so once DA1 is back, anything still unanswered
  *     was never going to be answered.
  */
private[terminal] object CapabilityReplies:

  /** The DEC private modes glyphora asks about, by the sequence each one gates. */
  val SynchronizedOutputMode = 2026
  val BracketedPasteMode     = 2004
  val FocusReportingMode     = 1004
  val ColorSchemeUpdatesMode = 2031
  val InBandResizeMode       = 2048
  val UnicodeWidthMode       = 2027

  /** The DSR parameter a terminal reports a colour-scheme change with — `CSI ? 997 ; 1 n` for dark, `; 2 n` for light —
    * whether as the answer to the `CSI ? 996 n` query or as a mode 2031 notification.
    */
  val ColorSchemeReport = 997

  /** The OSC number of the background-colour query and its reply. */
  val BackgroundColorOsc = "11"

  /** The DA1 parameter indicating Sixel graphics support (`CSI ? ... ; 4 ; ... c`). */
  val Da1SixelAttribute = 4

  /** `capabilities` updated with whatever this reply said, or unchanged when it said nothing this cares about. */
  def fold(capabilities: TerminalCapabilities, params: String, finalByte: Int): TerminalCapabilities =
    finalByte match
      case 'u' if params.startsWith("?") => capabilities.copy(kittyKeyboard = Support.Yes)
      case 'y'                           => foldModeReport(capabilities, params)
      case 'n'                           =>
        colorSchemeReport(params).fold(capabilities)(scheme => capabilities.copy(reportedColorScheme = Some(scheme)))
      case 'c'                           =>
        if da1ReportsSixel(params) then capabilities.copy(sixelGraphics = Support.Yes) else capabilities
      case _                             => capabilities

  /** Whether a primary device attributes reply (`CSI ? ... c`) advertises Sixel graphics (attribute `4`). Secondary
    * device attributes (`CSI > ... c`) and other numbers containing the digit `4` (such as `64` or `14`) return
    * `false`.
    */
  def da1ReportsSixel(params: String): Boolean =
    params.startsWith("?") && params.drop(1).split(';').exists(_.toIntOption.contains(Da1SixelAttribute))

  /** `capabilities` with the background colour an OSC reply carried, or unchanged when the reply was about something
    * else. `payload` is everything between `ESC ]` and the terminator.
    */
  def foldOsc(capabilities: TerminalCapabilities, payload: String): TerminalCapabilities =
    terminalVersion(payload) match
      case Some(version) => capabilities.copy(terminalVersion = Some(version))
      case None          =>
        backgroundColor(payload).fold(capabilities)(color => capabilities.copy(backgroundColor = Some(color)))

  /** The name and version an XTVERSION reply carries — the DCS payload `>|kitty(0.35.2)` — or `None` for any other
    * control string. The text is the terminal's own, free-form, and only ever shown, never parsed for features.
    */
  def terminalVersion(payload: String): Option[String] =
    Option
      .when(payload.startsWith(">|"))(io.worxbend.tui.core.TerminalText.stripOscControls(payload.drop(2)).trim)
      .filter(_.nonEmpty)

  /** `capabilities` updated with whatever a completed OSC, DCS or APC reply said: the kitty graphics query's answer, or
    * whatever [[foldOsc]] reads (the XTVERSION name, the OSC 11 background colour). They cannot be confused — a kitty
    * graphics reply starts with `G`, an XTVERSION one with `>|`, an OSC 11 one with `11;`.
    */
  def foldControlString(capabilities: TerminalCapabilities, payload: String): TerminalCapabilities =
    KittyGraphics.queryReply(payload) match
      case Some(support) => capabilities.copy(kittyGraphics = support)
      case None          => foldOsc(capabilities, payload)

  /** The scheme a `CSI ? 997 ; state n` report names, or `None` for any other DSR.
    *
    * The states are the ones the mode 2031 specification defines: 1 is dark, 2 is light. Anything else is a report this
    * library does not understand and is dropped rather than guessed at.
    */
  def colorSchemeReport(params: String): Option[ColorScheme] =
    if !params.startsWith("?") then None
    else
      params.drop(1).split(';').toSeq match
        case Seq(report, state) if report.toIntOption.contains(ColorSchemeReport) =>
          state.toIntOption.collect {
            case 1 => ColorScheme.Dark
            case 2 => ColorScheme.Light
          }
        case _                                                                    => None

  /** The colour an OSC 11 reply carries, or `None` when the payload is not a readable background-colour answer.
    *
    * xterm answers `11;rgb:RRRR/GGGG/BBBB` with one to four hex digits per channel (XTerm `ctlseqs.ms`, "Operating
    * System Commands", via `XParseColor`); a few terminals answer with a `#` form of three, six, nine or twelve hex
    * digits. Each channel is scaled to eight bits by its own width — `f` is `ff`, `1e1e` is `1e` — so every form lands
    * on the same [[io.worxbend.tui.core.Color.Rgb]].
    */
  def backgroundColor(payload: String): Option[Color] =
    val prefix = BackgroundColorOsc + ";"
    if !payload.startsWith(prefix) then None
    else
      val spec = payload.drop(prefix.length)
      if spec.startsWith("rgb:") then
        spec.drop(4).split('/').toSeq match
          case Seq(r, g, b) => rgb(r, g, b)
          case _            => None
      else if spec.startsWith("#") then
        val digits = spec.drop(1)
        val width  = digits.length / 3
        if width >= 1 && width <= 4 && digits.length == width * 3 then
          rgb(digits.take(width), digits.slice(width, width * 2), digits.drop(width * 2))
        else None
      else None

  /** Three hex channels of one to four digits each, scaled to `0..255`. */
  private def rgb(r: String, g: String, b: String): Option[Color] =
    for
      red   <- channel(r)
      green <- channel(g)
      blue  <- channel(b)
    yield Color.Rgb(red, green, blue)

  /** One hex channel scaled to eight bits by its own width, so `f`, `ff`, `fff` and `ffff` all read as 255. */
  private def channel(digits: String): Option[Int] =
    if digits.isEmpty || digits.length > 4 || !digits.forall(c => Character.digit(c, 16) >= 0) then None
    else
      val value = Integer.parseInt(digits, 16)
      val max   = (1 << (4 * digits.length)) - 1
      Some((value * 255 + max / 2) / max)

  /** Whether this reply is the DA1 fence that ends the probe.
    *
    * The final byte alone decides it. A `c` on a private-parameter CSI is a device-attributes answer and nothing else,
    * so there is no parameter text to inspect — primary (`?…c`) and secondary (`>…c`) attributes both close the probe,
    * which is what a terminal answering only one of the two needs.
    */
  def endsProbe(finalByte: Int): Boolean = finalByte == 'c'

  /** One DECRPM answer, applied to whichever field its mode number names.
    *
    * A mode glyphora did not ask about is ignored rather than guessed at: a terminal may answer a query something else
    * in the process sent, and folding that into a field would report a capability nobody established.
    */
  private def foldModeReport(capabilities: TerminalCapabilities, params: String): TerminalCapabilities =
    modeReport(params) match
      case Some((SynchronizedOutputMode, support)) => capabilities.copy(synchronizedOutput = support)
      case Some((BracketedPasteMode, support))     => capabilities.copy(bracketedPaste = support)
      case Some((FocusReportingMode, support))     => capabilities.copy(focusReporting = support)
      case Some((ColorSchemeUpdatesMode, support)) => capabilities.copy(colorSchemeUpdates = support)
      case Some((InBandResizeMode, support))       => capabilities.copy(inBandResize = support)
      case Some((UnicodeWidthMode, support))       => capabilities.copy(unicodeWidth = support)
      case _                                       => capabilities

  /** The mode a DECRPM reply is about and what it said, or `None` when the reply is not a readable one.
    *
    * The parameter text of `CSI ? 2026 ; 2 $ y` is `?2026;2$`: a leading `?`, the two numbers, and the `$` intermediate
    * byte the scanner keeps with the parameters. Both are stripped by taking digits only, which is also what keeps a
    * malformed reply from being read as a mode number.
    *
    * This deliberately does not use the decoder's parameter reading: a DECRPM reply carries the `$` intermediate byte
    * inside its last field, which that reading would drop as unparseable, and the two fields here are matched by
    * position rather than skipped when empty.
    */
  private[terminal] def modeReport(params: String): Option[(Int, Support)] =
    if !params.startsWith("?") then None
    else
      params.drop(1).split(';').toSeq.map(_.takeWhile(_.isDigit)) match
        case Seq(mode, state) =>
          for
            modeNumber  <- mode.toIntOption
            stateNumber <- state.toIntOption
          yield (modeNumber, if stateNumber == 0 then Support.No else Support.Yes)
        case _                => None
