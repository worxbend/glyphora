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

  /** `text` with C0 controls, DEL and C1 controls removed, tab kept; `text` itself when it holds none. */
  def stripControls(text: String): String =
    if text.forall(isSafeText) then text else text.filter(isSafeText)

  /** The OSC 8 open for `url`. An OSC string ends at BEL or ST, so a control character inside the URL would end the
    * link early and let the rest execute as terminal commands; [[stripControls]] drops them. Link targets come from
    * untrusted text, so this is a security boundary, and RFC 3986 §2 forbids these bytes in a URI anyway.
    */
  def linkOpen(url: String): String = s"$Esc]8;;${stripControls(url)}$Esc\\"

  /** `symbol`, or a single blank if it is empty or carries a control code: a control byte written verbatim would reach
    * the terminal as if the application had emitted it, so the column is claimed and nothing is smuggled through.
    */
  def guardedSymbol(symbol: String): String =
    if symbol.isEmpty then " "
    else if CharWidth.isPrintableAscii(symbol) then symbol
    else if containsControl(symbol) then " "
    else symbol

  private def isSafeText(c: Char): Boolean = c == '\t' || !isControl(c)

  /** A plain `charAt` loop rather than `codePoints().anyMatch(...)`: this runs for every non-ASCII cell of every frame,
    * and the stream that view allocates per call is a real cost on the render hot path.
    */
  private def containsControl(symbol: String): Boolean =
    var index = 0
    var found = false
    while !found && index < symbol.length do
      if isControl(symbol.charAt(index)) then found = true
      index += 1
    found
end TerminalText
