package io.worxbend.tui.core

/** The one owner of what text may reach a terminal verbatim: the control-character class, the cell-symbol guard, and
  * the OSC 8 hyperlink framing with its URL sanitising.
  *
  * `BufferExport` (in this module) and the terminal module's frame encoder and `AnsiSequences` all write cell symbols
  * and link targets into an ANSI stream, so a disagreement between them about what counts as a control would be a hole
  * in that stream. `private[tui]` rather than `private[core]` so the terminal module shares it, the way it shares
  * `CharWidth.ofCluster`. Pure and stateless: safe from any thread.
  */
private[tui] object TerminalText:

  private val Esc = "\u001b"

  /** The OSC 8 close: an open with an empty URL. */
  val LinkClose: String = s"$Esc]8;;$Esc\\"

  /** Whether `c` is a control code a terminal would act on rather than draw: a C0 code, DEL, or a C1 code. */
  def isControl(c: Char): Boolean =
    c < 0x20 || c == 0x7f || (c >= 0x80 && c <= 0x9f)

  /** Whether `cp` is a Unicode bidirectional override, isolate, or directional mark that can visually reorder text to
    * spoof filenames, commands, or URLs (Trojan Source class, CWE-1007).
    */
  def isBidiControl(cp: Int): Boolean =
    (cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069) || cp == 0x061c || cp == 0x200e || cp == 0x200f

  /** `text` with C0 controls, DEL, C1 controls and Unicode bidi controls removed, tab kept; `text` itself when it holds
    * none.
    */
  def stripControls(text: String): String =
    if text.forall(isSafeText) then text else text.filter(isSafeText)

  /** `text` with all C0 controls (including tab), DEL, C1 controls and Unicode bidi controls removed, for OSC payloads
    * (hyperlinks, window titles, desktop notifications) where tabs are neither expected nor legal in URIs.
    */
  def stripOscControls(text: String): String =
    if text.forall(isSafeOscText) then text else text.filter(isSafeOscText)

  /** The OSC 8 open for `url`. An OSC string ends at BEL or ST, so a control character inside the URL would end the
    * link early and let the rest execute as terminal commands; [[stripOscControls]] drops all controls (including tab
    * and bidi overrides). Link targets come from untrusted text, so this is a security boundary, and RFC 3986 §2
    * forbids these bytes in a URI anyway.
    */
  def linkOpen(url: String): String = s"$Esc]8;;${stripOscControls(url)}$Esc\\"

  /** `symbol`, or a single blank if it is empty or carries a control or bidi-override code: a control byte written
    * verbatim would reach the terminal as if the application had emitted it, so the column is claimed and nothing is
    * smuggled through.
    */
  def guardedSymbol(symbol: String): String =
    if symbol.isEmpty then " "
    else if CharWidth.isPrintableAscii(symbol) then symbol
    else if containsUnsafeChar(symbol) then " "
    else symbol

  private def isSafeText(c: Char): Boolean = c == '\t' || (!isControl(c) && !isBidiControl(c.toInt))

  private def isSafeOscText(c: Char): Boolean =
    !isControl(c) && !isBidiControl(c.toInt) && c != '\u2028' && c != '\u2029'

  /** A plain `charAt` loop rather than `codePoints().anyMatch(...)`: this runs for every non-ASCII cell of every frame,
    * and the stream that view allocates per call is a real cost on the render hot path.
    */
  private def containsUnsafeChar(symbol: String): Boolean =
    var index = 0
    var found = false
    while !found && index < symbol.length do
      val c = symbol.charAt(index)
      if isControl(c) || isBidiControl(c.toInt) then found = true
      index += 1
    found
end TerminalText
