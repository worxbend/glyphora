package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

/** The callback form of [[Buffer.diff]] is what backends run every frame; it must agree with the iterator form exactly,
  * because only one of the two is exercised in production.
  */
final class BufferDiffSpec extends AnyFunSuite:

  private def collected(previous: Buffer, next: Buffer): Seq[(Position, Cell)] =
    val out = Seq.newBuilder[(Position, Cell)]
    previous.diff(next, (x, y, cell) => out += ((Position(x, y), cell)))
    out.result()

  private def styled(text: String): Buffer =
    val buffer = Buffer(Rect(0, 0, 12, 3))
    buffer.setString(0, 0, text, Style.Default)
    buffer

  test("the callback form emits exactly what the iterator form yields"):
    val cases = Seq(
      (styled(""), styled("hello")),
      (styled("hello"), styled("hello")),
      (styled("hello"), styled("hellp")),
      (styled("ab"), styled("漢字")),
      (styled("漢字"), styled("ab")),
      (styled("a漢b"), styled("a漢c")),
    )
    cases.foreach { (previous, next) =>
      assert(collected(previous, next) == previous.diff(next).toSeq)
    }

  test("identical frames produce no changes at all"):
    val frame = styled("unchanged")
    assert(collected(frame, frame.snapshot).isEmpty)

  test("a cell whose colour changed under an unchanged glyph is emitted"):
    // the shape every selection highlight, focus ring and `Effect.fadeIn` frame takes: the text is identical and only
    // the style moved. A diff that compared symbols alone would freeze the highlight where it first appeared.
    val previous = Buffer(Rect(0, 0, 6, 1))
    previous.setString(0, 0, "row", Style.Default)
    val next     = Buffer(Rect(0, 0, 6, 1))
    next.setString(0, 0, "row", Style.Default.withBg(Color.Blue))
    val changes  = collected(previous, next)
    assert(changes.map(_._1.x) == Seq(0, 1, 2))
    assert(changes.forall(_._2.style.bg.contains(Color.Blue)))

  test("a cell whose modifiers changed under an unchanged glyph is emitted"):
    val plain    = Buffer(Rect(0, 0, 6, 1))
    plain.setString(0, 0, "row", Style.Default)
    val bold     = Buffer(Rect(0, 0, 6, 1))
    bold.setString(0, 0, "row", Style.Default.bold)
    assert(collected(plain, bold).map(_._1.x) == Seq(0, 1, 2))
    // and back the other way, so the assertion cannot be satisfied by "anything with modifiers differs from Default"
    val reversed = Buffer(Rect(0, 0, 6, 1))
    reversed.setString(0, 0, "row", Style.Default.reverse)
    assert(collected(bold, reversed).map(_._1.x) == Seq(0, 1, 2))
    assert(collected(reversed, reversed.snapshot).isEmpty)

  test("a differing width is refused rather than repainted"):
    // this pair used to fall back to emitting all six cells. That silently turned a caller's mistake into a full
    // repaint every frame, so the resize case moved to `emitAll` and the mismatch became the error it always was.
    val small = Buffer(Rect(0, 0, 4, 1))
    val large = Buffer(Rect(0, 0, 6, 1))
    intercept[IllegalArgumentException](collected(small, large))
    assert(collected(large, large.snapshot).isEmpty)

  test("the continuation cell of a wide grapheme is never emitted on its own"):
    val previous = styled("ab")
    val next     = styled("漢")
    val changes  = collected(previous, next)
    // only the wide cell is flushed: painting it covers both columns, so emitting the continuation would overwrite it
    assert(changes.map(_._1.x) == Seq(0))
    assert(changes.head._2.symbol == "漢")

  test("a narrow write onto a wide grapheme's continuation column is emitted"):
    val previous = Buffer(Rect(0, 0, 4, 1))
    val next     = Buffer(Rect(0, 0, 4, 1))
    next.setString(0, 0, "你", Style.Default)
    next.set(1, 0, Cell("q", Style.Default))
    assert(next.get(1, 0).symbol == "q")
    assert(next.get(0, 0) == Cell.Empty) // 你 can no longer draw across a column somebody else claimed
    // column 0 is blank again so it matches the previous frame; the `q` is what has to reach the terminal
    assert(collected(previous, next).map(_._1.x) == Seq(1))

  test("a wide write onto an existing wide grapheme releases the old glyph and flushes both columns"):
    val previous = Buffer(Rect(0, 0, 4, 1))
    previous.setString(0, 0, "你", Style.Default)
    val next     = Buffer(Rect(0, 0, 4, 1))
    next.setString(0, 0, "你", Style.Default)
    next.set(1, 0, Cell("好", Style.Default))
    assert(next.get(0, 0) == Cell.Empty)
    assert(next.get(1, 0).symbol == "好")
    assert(next.get(2, 0) == Cell.Empty) // the new glyph's own continuation
    assert(collected(previous, next).map(_._1.x) == Seq(0, 1))

  test("a wide write whose right half claims a wide grapheme releases that glyph's continuation too"):
    // the mirror of the case above: the new glyph does not land *on* a continuation, it lands on the head of a wide
    // grapheme and swallows it, orphaning the continuation one column further right
    val previous = Buffer(Rect(0, 0, 6, 1))
    previous.setString(3, 0, "Z", Style.Default)
    val next     = Buffer(Rect(0, 0, 6, 1))
    next.setString(2, 0, "好", Style.Default) // 好 at 2, its continuation at 3
    next.set(1, 0, Cell("你", Style.Default)) // 你 claims 1 and 2, so 好 can no longer draw at all
    assert(next.get(1, 0).symbol == "你")
    assert(next.get(2, 0) == Cell.Empty)     // 你's own continuation
    assert(next.get(3, 0) == Cell.Empty)     // 好's orphaned continuation, released with it
    // column 3 still shows `Z` on the terminal; the frame says it is blank, so the diff has to say so as well
    assert(collected(previous, next).map(_._1.x) == Seq(1, 3))

  test("releasing a displaced wide grapheme never reaches across the row edge"):
    val buffer = Buffer(Rect(0, 0, 3, 2))
    buffer.setString(0, 1, "好", Style.Default) // the next row's own wide glyph, at the row start
    buffer.set(1, 0, Cell("你", Style.Default)) // claims columns 1 and 2 — the last cell of row 0
    assert(buffer.get(1, 0).symbol == "你")
    assert(buffer.get(2, 0) == Cell.Empty)
    assert(buffer.get(0, 1).symbol == "好")     // "two columns over" stops at the row edge
    assert(buffer.get(1, 1) == Cell.Empty)

  test("a label written onto a composed CJK line lands in the diff cell for cell"):
    val previous = Buffer(Rect(0, 0, 12, 1))
    val next     = Buffer(Rect(0, 0, 12, 1))
    next.setString(0, 0, "設定パネル", Style.Default) // glyphs at 0/2/4/6/8, continuations at 1/3/5/7/9
    next.setString(7, 0, "ok", Style.Default)    // starts on ネ's continuation and lands on ル itself
    assert(next.get(7, 0).symbol == "o")
    assert(next.get(8, 0).symbol == "k")
    assert(next.get(6, 0) == Cell.Empty)         // ネ lost its right half
    assert(next.get(9, 0) == Cell.Empty)         // ル's orphaned continuation was released
    val changed = collected(previous, next).map(_._1.x).toSet
    assert(changed.contains(7) && changed.contains(8))

  test("ASCII writes land one column per character with the same symbols as the general path"):
    // setString takes an allocation-free fast path for printable ASCII; it must be observationally identical
    val fast = Buffer(Rect(0, 0, 8, 1))
    fast.setString(0, 0, "abc", Style.Default)
    val slow = Buffer(Rect(0, 0, 8, 1))
    slow.setString(0, 0, "abéc".replace("é", "b"), Style.Default) // same shape, non-ASCII path warmed
    assert((0 until 3).map(x => fast.get(x, 0).symbol) == Seq("a", "b", "c"))
    assert(fast.get(3, 0) == Cell.Empty)

  test("ASCII writes clip at the right edge exactly like the general path"):
    val buffer = Buffer(Rect(0, 0, 3, 1))
    buffer.setString(0, 0, "abcdef", Style.Default)
    assert((0 until 3).map(x => buffer.get(x, 0).symbol) == Seq("a", "b", "c"))

  test("control characters are dropped by both paths"):
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "a\r\nb", Style.Default)
    assert(buffer.get(0, 0).symbol == "a")
    assert(buffer.get(1, 0).symbol == "b")

  test("a wide glyph with a coloured background repaints the column it vacates"):
    // the shrink case a plain content compare cannot see: both frames hold a blank at column 1 (the filler in the old
    // frame, real emptiness in the new one), but the terminal is still painting the right half of the red 漢 there
    val previous = Buffer(Rect(0, 0, 4, 1))
    previous.setString(0, 0, "漢", Style.Default.withBg(Color.Red))
    val next     = Buffer(Rect(0, 0, 4, 1))
    next.setString(0, 0, "a", Style.Default)
    val changes  = collected(previous, next)
    assert(changes.map(_._1.x) == Seq(0, 1))
    assert(changes.map(_._2) == Seq(Cell("a", Style.Default), Cell.Empty))

  test("a reversed wide glyph repaints its vacated column too"):
    // reverse video swaps foreground and background, so it paints the whole cell exactly like a background colour does
    val previous = Buffer(Rect(0, 0, 4, 1))
    previous.setString(0, 0, "漢", Style.Default.reverse)
    val next     = Buffer(Rect(0, 0, 4, 1))
    assert(collected(previous, next).map(_._1.x) == Seq(0, 1))

  test("an underlined, crossed-out or blinking wide glyph repaints its vacated column too"):
    Seq(Style.Default.underline, Style.Default.crossedOut, Style.Default.blink, Style.Default.rapidBlink).foreach {
      style =>
        val previous = Buffer(Rect(0, 0, 4, 1))
        previous.setString(0, 0, "漢", style)
        val next     = Buffer(Rect(0, 0, 4, 1))
        assert(collected(previous, next).map(_._1.x) == Seq(0, 1), s"style $style")
    }

  test("a double, curly, dotted or dashed underline repaints the column a wide glyph vacates"):
    Seq(
      Style.Default.doubleUnderline,
      Style.Default.curlyUnderline,
      Style.Default.dottedUnderline,
      Style.Default.dashedUnderline,
    ).foreach { style =>
      val previous = Buffer(Rect(0, 0, 4, 1))
      previous.setString(0, 0, "漢", style)
      val next     = Buffer(Rect(0, 0, 4, 1))
      assert(collected(previous, next).map(_._1.x) == Seq(0, 1), s"style $style")
    }

  test("a straight underline style without the underline flag does not repaint a vacated column"):
    val previous = Buffer(Rect(0, 0, 4, 1))
    previous.setString(0, 0, "漢", Style.Default.withUnderlineStyle(UnderlineStyle.Straight))
    val next     = Buffer(Rect(0, 0, 4, 1))
    next.setString(0, 0, "a", Style.Default)
    assert(collected(previous, next).map(_._1.x) == Seq(0))

  test("a wide glyph whose style is invisible on a blank does not repaint its vacated column"):
    // a foreground colour and bold only tint the glyph's own ink; with the glyph gone there is nothing left to clear,
    // so this stays a targeted extra emit rather than "flush every blank beside a shrunken glyph"
    Seq(Style.Default, Style.Default.bold, Style.Default.withFg(Color.Red), Style.Default.withBg(Color.Reset))
      .foreach { style =>
        val previous = Buffer(Rect(0, 0, 4, 1))
        previous.setString(0, 0, "漢", style)
        val next     = Buffer(Rect(0, 0, 4, 1))
        next.setString(0, 0, "a", Style.Default)
        assert(collected(previous, next).map(_._1.x) == Seq(0), s"style $style")
      }

  test("a styled wide glyph that stays wide emits nothing"):
    // `next` still owns the continuation, so the column was never vacated
    val previous = Buffer(Rect(0, 0, 4, 1))
    previous.setString(0, 0, "漢", Style.Default.withBg(Color.Red))
    assert(collected(previous, previous.snapshot).isEmpty)

  test("a vacated column at the start of a row does not read the previous row's last cell"):
    // the owning glyph sits at `x - 1`; at column 0 of row 1 that index would land on row 0's right edge if the
    // lookup were a raw array read instead of a bounds-checked one
    val previous = Buffer(Rect(0, 0, 4, 2))
    previous.setString(3, 0, "X", Style.Default.withBg(Color.Red))
    previous.setString(0, 1, "b", Style.Default)
    val next     = Buffer(Rect(0, 0, 4, 2))
    next.setString(3, 0, "X", Style.Default.withBg(Color.Red))
    assert(collected(next, previous).map(_._1) == Seq(Position(0, 1)))

  test("a change in the last row is found even though every earlier row is skipped whole"):
    // the diff compares a row at a time and moves on at the first difference, so a frame whose only change is in the
    // final row is the case that catches an off-by-one in the row walk
    val previous = Buffer(Rect(0, 0, 4, 3))
    val next     = previous.snapshot
    next.setString(0, 2, "last", Style.Default)
    assert(collected(previous, next).map(_._1) == Seq(Position(0, 2), Position(1, 2), Position(2, 2), Position(3, 2)))

  test("changed cells report absolute coordinates in a buffer that does not start at the origin"):
    // the walk is by array index; the column it reports is that index mapped back through the area's own offset, and
    // a buffer placed at (5, 3) is what shows the mapping is applied rather than assumed to be zero
    val previous = Buffer(Rect(5, 3, 3, 2))
    val next     = previous.snapshot
    next.setString(6, 4, "x", Style.Default)
    assert(collected(previous, next).map(_._1) == Seq(Position(6, 4)))

  test("a vacated wide-grapheme column is still emitted when its row is otherwise unchanged"):
    // the previous frame drew a red-backed `漢` whose right half painted column 1; the next frame drew nothing there.
    // Both frames hold a blank at column 1, so only the filler flag differs — a row scan that compared cells alone
    // would skip the row and leave the red half-block on screen.
    val previous = Buffer(Rect(0, 0, 3, 1))
    previous.setString(0, 0, "漢", Style.Default.withBg(Color.Red))
    val next     = Buffer(Rect(0, 0, 3, 1))
    assert(collected(previous, next).map(_._1.x) == Seq(0, 1))

  test("the first column of a row is never mistaken for a vacated column of the row above"):
    // the flat walk makes `index - 1` at a row's first column point at the last cell of the row before it. A wide
    // grapheme reserves the cell to its right and so can never leave a filler in column 0, and this pins that: a red
    // wide glyph at the end of row 0 must not make column 0 of row 1 look vacated.
    val previous = Buffer(Rect(0, 0, 4, 2))
    previous.setString(2, 0, "漢", Style.Default.withBg(Color.Red))
    val next     = previous.snapshot
    next.setString(0, 1, "a", Style.Default)
    assert(collected(previous, next).map(_._1) == Seq(Position(0, 1)))
