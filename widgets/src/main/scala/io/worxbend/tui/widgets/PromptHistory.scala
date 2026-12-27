package io.worxbend.tui.widgets

import io.worxbend.tui.core.CharWidth

import scala.collection.mutable

/** A [[PromptComposerState]]'s submissions and the recall position into them: which entry `Up` is showing, the draft to
  * come back to past the newest, and the lookups the reverse search and the ghost suggestion make.
  *
  * Owned by one composer state and, like it, render-thread-only. It never touches the editor: each step answers the
  * text to load, and the state loads it.
  */
private[widgets] final class PromptHistory(initial: Seq[String]):
  private val entries               = mutable.ArrayBuffer.from(initial.takeRight(PromptHistory.MaxEntries))
  private var recalled: Option[Int] = None
  private var draft: String         = ""

  /** Submissions so far, oldest first. */
  def all: Seq[String] = entries.toSeq

  /** The entry at `index`, oldest first. */
  def apply(index: Int): String = entries(index)

  /** Steps one entry back, keeping `current` as the draft when this starts a recall; `None` when the history is empty.
    */
  def previous(current: String): Option[String] =
    Option.when(entries.nonEmpty) {
      val index = recalled.fold(entries.size - 1)(at => math.max(0, at - 1))
      if recalled.isEmpty then draft = current
      recalled = Some(index)
      entries(index)
    }

  /** Steps one entry forward; past the newest, the kept draft. `None` when no recall is in progress. */
  def next(): Option[String] =
    recalled.map { at =>
      if at + 1 < entries.size then
        recalled = Some(at + 1)
        entries(at + 1)
      else
        recalled = None
        draft
    }

  /** Appends `text` unless it repeats the newest entry, keeping at most [[PromptHistory.MaxEntries]] entries. */
  def record(text: String): Unit =
    if !entries.lastOption.contains(text) then
      entries += text
      if entries.size > PromptHistory.MaxEntries then entries.remove(0, entries.size - PromptHistory.MaxEntries)

  /** Ends any recall without recording anything. */
  def forgetRecall(): Unit = recalled = None

  /** The newest index before `before` (or anywhere, when `None`) whose entry contains `query`; `before` itself when
    * nothing older matches, so a search that runs out stays on its last hit.
    */
  def findOlder(query: String, before: Option[Int]): Option[Int] =
    val from = before.fold(entries.size - 1)(_ - 1)
    (from to 0 by -1).find(index => entries(index).contains(query)).orElse(before)

  /** The rest of the newest entry that extends `typed` by at least one grapheme cluster; `None` when none does. */
  def continuationOf(typed: Vector[String]): Option[String] =
    // a cluster prefix is always a string prefix, so the cheap test skips segmenting entries that cannot match
    val text                  = typed.mkString
    var idx                   = entries.size - 1
    var found: Option[String] = None
    while idx >= 0 && found.isEmpty do
      val entry = entries(idx)
      if entry.length > text.length && entry.startsWith(text) then
        val clusters = CharWidth.graphemeClusters(entry)
        var i        = 0
        var matched  = true
        while matched && i < typed.size && clusters.hasNext do
          matched = clusters.next() == typed(i)
          i += 1
        if matched && i == typed.size && clusters.hasNext then found = Some(entry.drop(text.length))
      idx -= 1
    found

private[widgets] object PromptHistory:
  val MaxEntries: Int = 1000
