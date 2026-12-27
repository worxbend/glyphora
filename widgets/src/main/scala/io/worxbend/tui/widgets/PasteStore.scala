package io.worxbend.tui.widgets

import scala.collection.mutable

/** The large pastes a [[PromptComposerState]] has folded into placeholders, and the expansion back to their text.
  *
  * Owned by one composer state and, like it, render-thread-only.
  */
private[widgets] final class PasteStore:
  private val pastes     = mutable.LinkedHashMap.empty[String, String]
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
    pastes(placeholder) = text
    while pastes.size > PasteStore.MaxPastes do pastes.remove(pastes.head._1)
    placeholder

  /** `text` with every placeholder replaced by the paste it stands for, longest placeholder first. Replacement payloads
    * are never re-scanned, so a paste that happens to contain a placeholder is not expanded recursively.
    */
  def expand(text: String): String =
    val keys   = pastes.keys.toVector.sortBy(key => -key.length)
    val result = new java.lang.StringBuilder
    var offset = 0
    while offset < text.length do
      keys.find(text.startsWith(_, offset)) match
        case Some(key) =>
          result.append(pastes(key))
          offset += key.length
        case None      =>
          val point = text.codePointAt(offset)
          result.appendCodePoint(point)
          offset += Character.charCount(point)
    result.toString

  /** Forgets every paste. */
  def clear(): Unit =
    pastes.clear()
    nextSerial = 1

private[widgets] object PasteStore:
  val MaxPastes: Int = 128
