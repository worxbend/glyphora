package io.worxbend.tui.widgets

import scala.collection.mutable

/** The large pastes a [[PromptComposerState]] has folded into placeholders, and the expansion back to their text.
  *
  * Owned by one composer state and, like it, render-thread-only.
  */
private[widgets] final class PasteStore:
  private val pastes     = mutable.LinkedHashMap.empty[String, String]
  private var totalChars = 0L
  private var nextSerial = 1

  /** Stores `text` under `label`, or under a numbered variant when `label` is taken, and answers the placeholder used.
    * A repeat is numbered inside the closing bracket when the label has one: `[Pasted 3 lines #2]`.
    */
  def add(label: String, text: String): String =
    val placeholder =
      if !pastes.contains(label) then label
      else
        nextSerial += 1
        if label.endsWith("]") then s"${label.dropRight(1)} #$nextSerial]" else s"$label #$nextSerial"
    val stored      = if text.length > PasteStore.MaxTotalChars then text.take(PasteStore.MaxTotalChars) else text
    pastes.get(placeholder).foreach(previous => totalChars -= previous.length.toLong)
    pastes(placeholder) = stored
    totalChars += stored.length.toLong
    while pastes.size > PasteStore.MaxPastes || (pastes.size > 1 && totalChars > PasteStore.MaxTotalChars.toLong) do
      val (oldestKey, oldestValue) = pastes.head
      pastes.remove(oldestKey)
      totalChars -= oldestValue.length.toLong
    placeholder

  /** `text` with every placeholder replaced by the paste it stands for, longest placeholder first. Replacement payloads
    * are never re-scanned, so a paste that happens to contain a placeholder is not expanded recursively. Expansion
    * stops replacing once the output would exceed [[PasteStore.MaxExpandedChars]] so repeated placeholders cannot
    * exhaust heap.
    */
  def expand(text: String): String =
    val keys   = pastes.keys.toVector.sortBy(key => -key.length)
    val result = new java.lang.StringBuilder
    var offset = 0
    while offset < text.length do
      keys.find(text.startsWith(_, offset)) match
        case Some(key) =>
          val replacement = pastes(key)
          if result.length.toLong + replacement.length.toLong <= PasteStore.MaxExpandedChars.toLong then
            result.append(replacement)
          else result.append(key)
          offset += key.length
        case None      =>
          val point = text.codePointAt(offset)
          result.appendCodePoint(point)
          offset += Character.charCount(point)
    result.toString

  /** Forgets every paste. */
  def clear(): Unit =
    pastes.clear()
    totalChars = 0L
    nextSerial = 1

private[widgets] object PasteStore:
  val MaxPastes: Int        = 128
  val MaxTotalChars: Int    = 8 * 1024 * 1024
  val MaxExpandedChars: Int = 8 * 1024 * 1024
