package io.worxbend.tui.core

/** A `Style => Style` transform that remembers recent inputs and results in a small fixed-size cache, so a whole-region
  * restyle pass pays for the transform only when a style is not already cached.
  *
  * Neighbouring cells nearly always share one style, and a run of cells written by one call usually shares the very
  * same `Style` object, so the hot path checks reference equality against the last-used entry first and falls back to a
  * tiny fixed ring buffer (8 slots, allocated lazily on the second distinct style) so alternating styles such as zebra
  * rows, syntax highlighting, and borders do not thrash. Without the memo a full-frame pass would build a fresh `Style`
  * for each of a frame's ten thousand cells to arrive at the same answers thousands of times.
  *
  * The wrapped transform must be a pure function of the style it is handed, because it is *not* called once per cell.
  *
  * Shared by [[Buffer.mapStyle]], [[Buffer.applyTint]], [[Buffer.blitComposite]], and the effects in [[Effect]]. Not
  * thread-safe; one instance belongs to one pass over one region.
  */
private[core] final class MemoizedStyleTransform(transform: Style => Style):

  // `primed` distinguishes "no cell seen yet" from "the last cell happened to carry Style.Default", so the transform
  // is never run on a style no cell in the region actually has
  private var primed: Boolean      = false
  private var lastIn: Style        = Style.Default
  private var lastOut: Style       = Style.Default
  private var keys: Array[Style]   = MemoizedStyleTransform.EmptyStyles
  private var values: Array[Style] = MemoizedStyleTransform.EmptyStyles
  private var count: Int           = 0
  private var nextSlot: Int        = 0

  def apply(style: Style): Style =
    if primed && ((style eq lastIn) || style == lastIn) then lastOut
    else lookupOrCompute(style)

  private def lookupOrCompute(style: Style): Style =
    if !primed then
      val out = transform(style)
      lastIn = style
      lastOut = out
      primed = true
      out
    else
      val hit = findSlot(style)
      if hit >= 0 then
        lastIn = keys(hit)
        lastOut = values(hit)
        lastOut
      else
        val out = transform(style)
        store(style, out)
        lastIn = style
        lastOut = out
        out

  private def findSlot(style: Style): Int =
    var i     = 0
    var found = -1
    while found < 0 && i < count do
      val k = keys(i)
      if (style eq k) || style == k then found = i
      i += 1
    found

  private def store(style: Style, out: Style): Unit =
    if keys.length == 0 then
      keys = Array.fill(MemoizedStyleTransform.CacheSize)(Style.Default)
      values = Array.fill(MemoizedStyleTransform.CacheSize)(Style.Default)
      keys(0) = lastIn
      values(0) = lastOut
      keys(1) = style
      values(1) = out
      count = 2
      nextSlot = 2
    else
      keys(nextSlot) = style
      values(nextSlot) = out
      if count < MemoizedStyleTransform.CacheSize then count += 1
      nextSlot = (nextSlot + 1) & MemoizedStyleTransform.CacheMask

private[core] object MemoizedStyleTransform:
  private val CacheSize: Int            = 8
  private val CacheMask: Int            = CacheSize - 1
  private val EmptyStyles: Array[Style] = Array.empty[Style]
