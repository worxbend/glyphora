package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Color, ColorScheme}

/** What is known about one terminal feature: it works, it does not, or nobody ever asked.
  *
  * Three states and not a `Boolean`, because "the terminal said no" and "the terminal said nothing" call for opposite
  * behaviour and a boolean can only carry one of them. Almost every terminal ignores a query it does not implement
  * rather than answering it, so silence has to mean "carry on" — see [[TerminalCapabilities]].
  */
enum Support:
  case Yes, No, Unknown

  /** Whether a feature in this state should be used. Everything except an explicit
    * [No](https://worxbend.github.io/glyphora/api/terminal/io/worxbend/tui/terminal/Support.html#No-0) is a yes — see
    * [[TerminalCapabilities]] for why silence means "carry on".
    *
    * It lives on the state rather than on [[TerminalCapabilities]] so that reading a field says what it means at the
    * point of use — `probed.bracketedPaste.usable` — and so that a capability field added later carries the rule
    * without anyone having to remember to give it one.
    */
  def usable: Boolean = this != Support.No

/** What the terminal said about itself when it was asked, once, at start-up.
  *
  * Every `Support` field starts at [[Support.Unknown]], and every caller must read `Unknown` as "go ahead and use the
  * feature" — with one exception, named on the field: `inBandResize` is acted on only when the terminal said yes,
  * because the signal-driven resize it would replace already works everywhere. That is the conservative reading even
  * though it looks like the optimistic one: a terminal that ignores the query usually still honours the mode, so
  * switching a feature off on silence would disable synchronised output and bracketed paste on the majority of
  * terminals that answer nothing. Only an explicit [[Support.No]] — a mode report that came back saying "not
  * recognised" — turns anything off.
  *
  * Immutable, and owned by the backend that probed: a `Backend` hands out the value it established and never mutates
  * one it gave away.
  *
  * The fields past the first four arrived with the modern OSC and mode set:
  *   - `backgroundColor` — the OSC 11 answer, the colour behind the text; `reportedColorScheme` — a mode 2031 report's
  *     light/dark verdict. [[colorScheme]] combines the two.
  *   - `colorSchemeUpdates` (mode 2031), `inBandResize` (mode 2048) and `unicodeWidth` (mode 2027) — what the DECRQM
  *     for each mode said. A `Yes` on `unicodeWidth` means the terminal measures with grapheme-cluster widths, as
  *     `CharWidth` does.
  *   - `pointerShapes` (OSC 22), `desktopNotifications` (OSC 9/777/99) and `taskbarProgress` (OSC 9;4) cannot be
  *     probed; they stay `Unknown` unless the environment rules them out — a multiplexer that swallows unknown OSC
  *     strings — in which case the backend marks them `No` and never writes the sequence.
  *   - `kittyGraphics` — the answer to the kitty graphics protocol's documented query; `inlineImages` — iTerm2's
  *     inline-image protocol, which cannot be probed and is set to `Yes` by the environment (`TERM_PROGRAM` naming
  *     iTerm2 or WezTerm, or `LC_TERMINAL=iTerm2`); `sixelGraphics` — set to `Yes` when the primary device attributes
  *     (DA1) reply includes attribute `4`. These three are the second exception to "silence means go ahead": like
  *     `inBandResize` they are acted on only on `Yes`, because a picture sent to a terminal that does not draw it is
  *     not a mode quietly left off but a screenful of escape text — see [[ImageProtocol.select]]. A multiplexer marks
  *     all three `No` unless `GLYPHORA_TMUX_PASSTHROUGH=1` opts in under `tmux`.
  */
final case class TerminalCapabilities(
    synchronizedOutput: Support = Support.Unknown,
    kittyKeyboard: Support = Support.Unknown,
    bracketedPaste: Support = Support.Unknown,
    focusReporting: Support = Support.Unknown,
    backgroundColor: Option[Color] = None,
    reportedColorScheme: Option[ColorScheme] = None,
    colorSchemeUpdates: Support = Support.Unknown,
    inBandResize: Support = Support.Unknown,
    unicodeWidth: Support = Support.Unknown,
    pointerShapes: Support = Support.Unknown,
    desktopNotifications: Support = Support.Unknown,
    taskbarProgress: Support = Support.Unknown,
    terminalVersion: Option[String] = None,
    kittyGraphics: Support = Support.Unknown,
    inlineImages: Support = Support.Unknown,
    sixelGraphics: Support = Support.Unknown,
):

  /** Whether the terminal is light or dark, as far as it said.
    *
    * Two sources, in order of authority. A mode 2031 colour-scheme report (`reportedColorScheme`) is the terminal's own
    * judgement and wins outright; failing that, the OSC 11 background colour (`backgroundColor`) is read through
    * [[io.worxbend.tui.core.ColorScheme.of]]. A terminal that answered neither is
    * [ColorScheme.Unknown](https://worxbend.github.io/glyphora/api/core/io/worxbend/tui/core/ColorScheme.html#Unknown-0),
    * which every caller reads as "dark" — what every terminal was assumed to be before any of them could be asked.
    */
  def colorScheme: ColorScheme =
    reportedColorScheme.orElse(backgroundColor.map(ColorScheme.of)).getOrElse(ColorScheme.Unknown)

  /** Whether a feature in state `support` should be used. Write `support.usable`, which asks the state itself rather
    * than routing the question through an unrelated capability value; this forwarder is kept for source compatibility
    * with 0.13.0, answers exactly the same question, and is deprecated so a caller is told to move before it goes.
    */
  @deprecated("use Support.usable", since = "0.19.0")
  def enabled(support: Support): Boolean = support.usable

object TerminalCapabilities:

  /** What a backend with no device to ask reports: nothing was established, so everything stays on. */
  val unknown: TerminalCapabilities = TerminalCapabilities()
