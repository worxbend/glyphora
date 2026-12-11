package io.worxbend.tui.widgets

/** Fenwick prefix sums over logical-line row counts. Owned by TextAreaState, render-thread-only. */
private[widgets] final class WrappedLineIndex(counts: Array[Int]):
  private val tree = Array.fill(counts.length + 1)(0)
  counts.indices.foreach { line =>
    var index = line + 1
    while index < tree.length do
      tree(index) += counts(line)
      index += index & -index
  }

  def before(line: Int): Int =
    var index = line
    var sum   = 0
    while index > 0 do
      sum += tree(index)
      index -= index & -index
    sum

  def total: Int = before(counts.length)

  def update(line: Int, count: Int): Unit =
    val delta = count - counts(line)
    counts(line) = count
    var index = line + 1
    while index < tree.length do
      tree(index) += delta
      index += index & -index

  def lineAt(row: Int): Int =
    var index     = 0
    var remaining = row
    var step      = Integer.highestOneBit(counts.length)
    while step > 0 do
      val next = index + step
      if next < tree.length && tree(next) <= remaining then
        index = next
        remaining -= tree(next)
      step = step >>> 1
    math.min(index, counts.length - 1)
