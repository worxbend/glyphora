package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Buffer, Rect}

/** One frame after it reached the terminal: the exact cells that were flushed, the area they covered, and which frame
  * of the run this was.
  *
  * `buffer` is a snapshot, not the composer's live buffer. The composer reuses one buffer for as long as the terminal
  * keeps its size, so handing out the live one would give an observer a value that quietly changes underneath it on the
  * next frame. Retaining this snapshot is safe, and is the point. The snapshot isolates later rendering, not caller
  * mutation: `Buffer` is publicly mutable. Treat it as read-only when sharing a frame with another thread. `lines` and
  * `text` intentionally recompute rather than caching a result that mutation could make stale.
  *
  * `count` is the same number the [[Frame]] carried: the first frame of a run is `0`. It counts *composed* frames, so a
  * frame the backend's diff turned into no output at all is still counted here.
  *
  * Handed to [[RunnerConfig.onFrame]] on the render thread, inside the frame it describes. Keep the body short and do
  * not block in it: the loop is not reading input while it runs.
  */
final case class CompletedFrame(buffer: Buffer, area: Rect, count: Long):

  /** The frame as one string per row, trailing blanks stripped — for a log line, a bug report, or an "export what is on
    * screen" command. A wide grapheme occupies one entry and its continuation columns none, so the text matches what
    * the terminal shows rather than how many cells it took.
    */
  def lines: Seq[String] = FrameText.lines(buffer)

  /** [[lines]] joined with newlines. */
  def text: String = lines.mkString("\n")

/** Turns a [[Buffer]] into plain text: the one owner of that rule for [[CompletedFrame]] and for `test-support`'s
  * `BufferAssertions`, which depends on `runtime` and delegates here so the two readings cannot drift.
  */
private[tui] object FrameText:

  /** Each row as a string with trailing blanks stripped. */
  def lines(buffer: Buffer): Seq[String] =
    for y <- buffer.area.y until buffer.area.bottom
    yield strippedRow(buffer, y)

  /** Each row as a string with trailing blanks kept, so every row spans the full width. */
  def rows(buffer: Buffer): Seq[String] =
    for y <- buffer.area.y until buffer.area.bottom
    yield row(buffer, y)

  /** One row as a string, skipping the continuation columns a wide grapheme occupies.
    *
    * The buffer is asked which columns it reserved, rather than the symbol just read being re-measured: `Buffer.set`
    * reserves columns per cluster, so a cell holding several clusters re-measures wider than its reservation and would
    * hide the cells after it. `FrameEncoder.advanceOf` steps the real terminal by the same rule.
    */
  def row(buffer: Buffer, y: Int): String =
    val text = StringBuilder()
    var x    = buffer.area.x
    while x < buffer.area.right do
      if !buffer.isContinuation(x, y) then text ++= buffer.get(x, y).symbol
      x += 1
    text.result()

  /** [[row]] with trailing whitespace dropped, in one linear pass: a `\s+$` regex backtracks quadratically over every
    * interior run of blanks, and TUI rows are mostly blank runs. Whitespace is Java's `\s` set, so the result is what
    * that regex produced.
    */
  private def strippedRow(buffer: Buffer, y: Int): String =
    val text = StringBuilder()
    var keep = 0
    var x    = buffer.area.x
    while x < buffer.area.right do
      if !buffer.isContinuation(x, y) then
        val symbol = buffer.get(x, y).symbol
        val start  = text.length
        text ++= symbol
        var i      = 0
        while i < symbol.length do
          if !isAsciiWhitespace(symbol.charAt(i)) then keep = start + i + 1
          i += 1
      x += 1
    text.setLength(keep)
    text.result()

  private def isAsciiWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r'
