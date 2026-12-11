package io.worxbend.tui.terminal

/** One bracketed paste in flight: the payload kept so far, the rolling tail the terminator is matched against, and the
  * budgets [[InputDecoder]]'s paste loop spends.
  *
  * Pure state over two `StringBuilder`s: it never touches the decoder's reader, pushback or reply state, which is why
  * it lives apart from the decoder. Mutable and confined to the decoder's one reading thread; retained only until this
  * paste completes.
  */
private[terminal] final class PasteProgress:

  import PasteProgress.*

  val content   = StringBuilder()
  val tail      = StringBuilder()
  var read      = 0
  var batchRead = 0
  var stalls    = 0
  var delivered = false
  var capped    = false

  /** Folds one arrived character into the payload and the rolling tail, answering whether it completed the terminator.
    */
  def consume(c: Int): Boolean =
    stalls = 0
    batchRead += 1
    // Payload accounting stops when its one event is delivered, so an endless drain cannot overflow it.
    if !delivered then
      read += 1
      if keepsPasteChar(c.toChar) then content.append(c.toChar)
    tail.append(c.toChar)
    if tail.length > PasteEnd.length then tail.deleteCharAt(0)
    if isTerminator(tail) then
      if !delivered then trimTerminator(content, read)
      true
    else false

  /** Whether `c` still fits under [[PasteLimit]] without splitting a surrogate pair: a high surrogate in the last free
    * slot would lose its low half to the cap and leave an unpaired surrogate, which corrupts any string the payload is
    * appended to.
    */
  private def keepsPasteChar(c: Char): Boolean =
    // latched: once a high surrogate is refused, its low half must be refused too, though it would still fit
    capped = capped ||
      content.length >= PasteLimit ||
      (content.length == PasteLimit - 1 && Character.isHighSurrogate(c))
    !capped

  /** Drops whatever part of the paste terminator was appended to `content`.
    *
    * `charsRead` counts everything consumed from the wire, the terminator included, while `content` holds only what
    * fitted under [[PasteLimit]] — so the terminator's own characters are in `content` exactly when the payload stayed
    * under the cap, and only that many of them are trimmed off the end.
    */
  private def trimTerminator(content: StringBuilder, charsRead: Int): Unit =
    val payloadChars        = charsRead - PasteEnd.length
    val terminatorCharsKept = math.max(0, content.length - payloadChars)
    content.setLength(content.length - terminatorCharsKept)

  /** Whether the rolling tail *is* the paste terminator. Compared character by character so that a payload the size of
    * a file costs no allocation per byte.
    */
  private def isTerminator(tail: StringBuilder): Boolean =
    tail.length == PasteEnd.length && {
      var offset = 0
      var same   = true
      while same && offset < PasteEnd.length do
        if tail.charAt(offset) != PasteEnd.charAt(offset) then same = false
        offset += 1
      same
    }

private[terminal] object PasteProgress:

  /** How many payload characters a paste keeps; the rest is read and discarded so the stream stays aligned. */
  private val PasteLimit = 1 << 20

  /** The bracketed-paste terminator, `CSI 201 ~`. */
  private val PasteEnd = "\u001b[201~"

  /** How many paste characters one batch may consume before yielding, without abandoning resynchronization. A wake
    * preserves the unfinished batch's budget, so repeated wakes cannot postpone its boundary indefinitely.
    */
  private[terminal] val PasteDrainLimit: Int = PasteLimit * 16
