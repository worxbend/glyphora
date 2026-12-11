package io.worxbend.tui.terminal

import java.io.InterruptedIOException

/** Feeding [[InputDecoder]] a fixed script of characters, the way every decoder suite needs to.
  *
  * These three things — the sentinel a read function returns when nothing is available, the decoder built over an
  * iterator of character codes, and the two escape-sequence builders — were written out separately in six suites that
  * could not see each other. They are one vocabulary: what a byte script *is*. A suite's own higher-level wrappers
  * (`decoded`, `dropped`, `replay`) stay where they are, because those encode what that suite is asking, not how a
  * script is spelled.
  */
private[terminal] object ScriptedInput:

  /** What the decoder's read function returns when no character is available.
    *
    * Any negative value means "nothing arrived"; naming it once keeps a suite from writing `-1` — which is also
    * [[InputDecoder]]'s own "no pushback" marker — and wondering why the script behaves oddly. It is the decoder's own
    * [[InputDecoder.ReadExpired]] rather than a copy of its value, so the two cannot drift apart.
    */
  val NothingAvailable: Int = InputDecoder.ReadExpired

  /** The escape character every sequence below starts with. */
  val Esc: Int = 0x1b

  /** A decoder fed from a fixed script of character codes; reads past the end report a timeout. */
  def decoder(chars: Int*): InputDecoder =
    val iterator = chars.iterator
    InputDecoder(_ => if iterator.hasNext then iterator.next() else NothingAvailable)

  /** The character codes of the CSI sequence `ESC [ body`. */
  def csi(body: String): Seq[Int] = Esc +: '['.toInt +: body.map(_.toInt)

  /** The character codes of the SS3 sequence `ESC O body`. */
  def ss3(body: String): Seq[Int] = Esc +: 'O'.toInt +: body.map(_.toInt)

  /** A decoder over `script` whose read throws `InterruptedIOException` — a wake — once for each entry of `wakesAt`;
    * reads past the end of the script answer `exhausted`.
    */
  def interrupting(script: IndexedSeq[Int], wakesAt: List[Int], exhausted: Int): InterruptingScript =
    InterruptingScript(at => if at < script.length then script(at) else exhausted, wakesAt)

  /** As above, over a script generated entry by entry — for multi-megabyte synthetic payloads no suite should build. */
  def interrupting(entryAt: Int => Int, wakesAt: List[Int]): InterruptingScript = InterruptingScript(entryAt, wakesAt)

  /** A scripted read that a wake can cut short.
    *
    * `wakesAt` lists consumed-entry counts in ascending order: a wake fires when the script has handed out exactly that
    * many entries, *instead of* the next one, so a wake never swallows a character or a timeout. Listing a count twice
    * wakes twice at the same point. Single-threaded, like the decoder it feeds.
    */
  final class InterruptingScript(entryAt: Int => Int, wakesAt: List[Int]):
    private var consumedCount = 0
    private var pendingWakes  = wakesAt
    private var readCount     = 0

    /** The decoder reading from this script. */
    val decoder: InputDecoder = InputDecoder { _ =>
      readCount += 1
      if pendingWakes.headOption.contains(consumedCount) then
        pendingWakes = pendingWakes.tail
        throw new InterruptedIOException("wake")
      else
        val entry = entryAt(consumedCount)
        consumedCount += 1
        entry
    }

    /** Script entries handed out so far, wakes excluded. */
    def consumed: Int = consumedCount

    /** Read calls so far, wakes included. */
    def reads: Int = readCount
