package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.{Duration, DurationInt, DurationLong, FiniteDuration}

final class PatternSpec extends AnyFunSuite:

  private val area = Rect(0, 0, 9, 5)

  test("radial: the centre has finished while the corner has not started at t=0.5"):
    val radial = Pattern.radial(Position(4, 2))
    assert(radial(0.5, 4, 2, area) == 1.0)
    assert(radial(0.5, 0, 0, area) == 0.0)
    assert(radial(0.0, 4, 2, area) == 0.0)
    assert(radial(1.0, 0, 0, area) == 1.0)

  test("diagonal runs from the top-left corner to the bottom-right one"):
    val diagonal = Pattern.diagonal()
    assert(diagonal(0.5, 0, 0, area) == 1.0)
    assert(diagonal(0.5, 8, 4, area) == 0.0)
    assert(diagonal(1.0, 8, 4, area) == 1.0)

  test("sweep leads from the edge opposite the direction it travels"):
    assert(Pattern.sweep(MotionDirection.Right)(0.5, 0, 2, area) == 1.0)
    assert(Pattern.sweep(MotionDirection.Right)(0.5, 8, 2, area) == 0.0)
    assert(Pattern.sweep(MotionDirection.Left)(0.5, 8, 2, area) == 1.0)
    assert(Pattern.sweep(MotionDirection.Down)(0.5, 3, 0, area) == 1.0)
    assert(Pattern.sweep(MotionDirection.Up)(0.5, 3, 0, area) == 0.0)
    assert(Pattern.sweep(MotionDirection.Up)(0.5, 3, 4, area) == 1.0)

  test("checker alternates squares: one colour plays the first half, the other the second"):
    val checker = Pattern.checker(2)
    assert(checker(0.25, 0, 0, area) == 0.5)
    assert(checker(0.25, 2, 0, area) == 0.0) // next square along the row
    assert(checker(0.25, 0, 2, area) == 0.0) // next square down the column
    assert(checker(0.25, 2, 2, area) == 0.5) // diagonal neighbour shares the colour
    assert(checker(0.5, 0, 0, area) == 1.0)
    assert(checker(0.75, 1, 3, area) == 0.5)

  test("wave staggers columns by a sinusoid of the row"):
    val wave = Pattern.wave(1.0)
    assert(wave(0.0, 0, 0, area) == 0.0)
    assert(wave(1.0, 8, 4, area) == 1.0)
    val rowA = wave(0.5, 4, 1, area)
    val rowB = wave(0.5, 4, 3, area)
    assert(rowA != rowB, "rows a half wave apart reach the same column at different times")

  test("every pattern stays in [0, 1] and is finished at t=1, even on a one-cell area"):
    val tiny     = Rect(3, 3, 1, 1)
    val patterns = Seq(
      Pattern.radial(Position(0, 0)),
      Pattern.diagonal(),
      Pattern.sweep(MotionDirection.Left),
      Pattern.checker(0),
      Pattern.wave(3.0),
    )
    for p <- patterns; a <- Seq(area, tiny); t <- Seq(-0.5, 0.0, 0.3, 0.7, 1.0, 1.5) do
      a.foreachPosition: (x, y) =>
        val v = p(t, x, y, a)
        assert(v >= 0.0 && v <= 1.0, s"$p at $t ($x,$y) = $v")
        if t >= 1.0 then assert(v == 1.0)

  test("Progress.staggered: a cell with no delay leads, a cell with full delay trails"):
    assert(Progress.staggered(0.0, delay = 0.0, softness = 0.5) == 0.0)
    assert(Progress.staggered(1.0, delay = 1.0, softness = 0.5) == 1.0)
    assert(math.abs(Progress.staggered(0.5, delay = 0.0, softness = 0.5) - 1.0) < 1e-9)
    assert(Progress.staggered(0.5, delay = 1.0, softness = 0.5) == 0.0)

  test("patterned gives each cell its own progress through the inner effect"):
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "abcdef", Style.Default)
    Effect
      .patterned(Pattern.sweep(MotionDirection.Right, softness = 0.0001))(Effect.dissolve(1.second))
      .process(
        500.millis,
        buffer,
        buffer.area,
      )
    // the leading half has finished dissolving, the trailing half has not started
    assert((0 until 3).forall(x => buffer.get(x, 0).isBlank))
    assert((3 until 6).forall(x => !buffer.get(x, 0).isBlank))

  /** An effect that counts how often it is evaluated, painting each cell with the progress step it was asked for. */
  private final class Counting(total: FiniteDuration) extends Effect:
    var calls: Int                                                         = 0
    def duration: Duration                                                 = total
    def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
      calls += 1
      area.foreachPosition((x, y) =>
        buffer.set(x, y, buffer.get(x, y).copy(symbol = (elapsed.toMillis / 100).toString))
      )

  private def frame(text: String): Buffer =
    val buffer = Buffer(Rect(0, 0, 9, 1))
    buffer.setString(0, 0, text, Style.Default)
    buffer

  test("patterned evaluates its inner effect once per progress step over a whole run of unchanged frames"):
    val inner = Counting(1.second)
    val fx    = Effect.patterned(Pattern.sweep(MotionDirection.Right))(inner)
    (0 to 60).foreach(f => fx.process((1000L * f / 60).millis, frame("abcdefghi"), Rect(0, 0, 9, 1)))
    // 65 steps exist (0..64); 61 frames each spreading nine cells over several steps used to cost far more
    assert(inner.calls <= Effect.PatternLevels + 1, s"${inner.calls} evaluations")

  test("patterned clamps a custom pattern's out-of-range progress to the run's ends"):
    // cells 0..2 ask for -1, 3..5 for 5 and 6..8 for NaN: none may reach a step outside 0..PatternLevels
    val wild: Pattern = (_, x, _, _) => if x < 3 then -1.0 else if x < 6 then 5.0 else Double.NaN
    val inner         = Counting(1.second)
    val buffer        = frame("abcdefghi")
    Effect.patterned(wild)(inner).process(500.millis, buffer, buffer.area)
    assert(inner.calls == 2, s"${inner.calls} evaluations")
    assert((0 until 3).forall(x => buffer.get(x, 0).symbol == "0"))
    assert((3 until 6).forall(x => buffer.get(x, 0).symbol == "10"))
    assert((6 until 9).forall(x => buffer.get(x, 0).symbol == "0"))

  test("patterned keeps a wide grapheme when it replays a cached step"):
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.setString(0, 0, "漢字", Style.Default.withFg(Color.White))
    Effect
      .patterned(Pattern.sweep(MotionDirection.Right))(Effect.fadeIn(1.second))
      .process(Duration.Zero, buffer, buffer.area)
    assert(buffer.get(0, 0).symbol == "漢")
    assert(buffer.isContinuation(1, 0))
    assert(buffer.get(2, 0).symbol == "字")
    assert(buffer.isContinuation(3, 0))

  test("patterned re-evaluates when the rendered content changes under it"):
    val fx     = Effect.patterned(Pattern.sweep(MotionDirection.Right, softness = 0.0001))(Effect.dissolve(1.second))
    val first  = frame("abcdefghi")
    fx.process(500.millis, first, first.area)
    val second = frame("ABCDEFGHI")
    fx.process(500.millis, second, second.area)
    // the trailing cells have not started dissolving, so they must show the *new* content, not a cached copy
    assert(second.get(8, 0).symbol == "I")
    assert(second.get(0, 0).isBlank)

  test("one patterned value shared by two render threads keeps each thread's cached steps to its own frame"):
    // thread A pauses inside its first evaluation while thread B runs a whole frame over a different area and content;
    // a cache shared between them would hand A one of B's steps, sized and filled for B's frame
    val entered        = java.util.concurrent.CountDownLatch(1)
    val release        = java.util.concurrent.CountDownLatch(1)
    val pausingA       = new Effect:
      def duration: Duration                                                 = 1.second
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        if Thread.currentThread.getName == "pattern-a" && entered.getCount > 0 then
          entered.countDown()
          release.await()
    val split: Pattern = (_, x, _, _) => if x % 2 == 0 then 0.0 else 1.0
    val fx             = Effect.patterned(split)(pausingA)
    val bufferA        = Buffer(Rect(0, 0, 2, 1))
    bufferA.setString(0, 0, "ab", Style.Default)
    val threadA        = Thread(() => fx.process(500.millis, bufferA, bufferA.area), "pattern-a")
    threadA.start()
    entered.await()
    val bufferB        = Buffer(Rect(0, 0, 3, 1))
    bufferB.setString(0, 0, "XYZ", Style.Default)
    fx.process(500.millis, bufferB, bufferB.area)
    release.countDown()
    threadA.join()
    assert(bufferA.get(0, 0).symbol == "a")
    assert(bufferA.get(1, 0).symbol == "b")
    assert(bufferB.get(0, 0).symbol == "X")

  test("every pattern reads positions relative to its area, so shifting the area shifts the pattern with it"):
    val shifted = Rect(10, 4, 9, 5)
    val pairs   = Seq(
      Pattern.diagonal()                   -> Pattern.diagonal(),
      Pattern.sweep(MotionDirection.Right) -> Pattern.sweep(MotionDirection.Right),
      Pattern.sweep(MotionDirection.Left)  -> Pattern.sweep(MotionDirection.Left),
      Pattern.sweep(MotionDirection.Up)    -> Pattern.sweep(MotionDirection.Up),
      Pattern.sweep(MotionDirection.Down)  -> Pattern.sweep(MotionDirection.Down),
      Pattern.checker(2)                   -> Pattern.checker(2),
      Pattern.wave(1.0)                    -> Pattern.wave(1.0),
      Pattern.radial(Position(4, 2))       -> Pattern.radial(Position(14, 6)),
    )
    for (atOrigin, atShift) <- pairs; t <- Seq(0.25, 0.5, 0.75) do
      area.foreachPosition: (x, y) =>
        assert(atShift(t, x + 10, y + 4, shifted) == atOrigin(t, x, y, area), s"$atOrigin at $t ($x,$y)")

  test("radial with a centre outside the area leads from the nearest edge and still finishes every cell"):
    val radial = Pattern.radial(Position(-5, 2))
    assert(radial(0.5, 0, 2, area) > radial(0.5, 8, 2, area))
    area.foreachPosition((x, y) => assert(radial(1.0, x, y, area) == 1.0))

  test("patterned clears its cache when reversed completes"):
    val inner    = Counting(1.second)
    val fx       = Effect.reversed(Effect.patterned(Pattern.sweep(MotionDirection.Right))(inner))
    val rect     = Rect(0, 0, 9, 1)
    fx.process(500.millis, frame("abcdefghi"), rect)
    val afterMid = inner.calls
    assert(afterMid > 0)
    fx.process(1.second, frame("abcdefghi"), rect)
    val afterEnd = inner.calls
    fx.process(500.millis, frame("abcdefghi"), rect)
    assert(inner.calls > afterEnd)

  test("patterned clears its cache when pingPong completes"):
    val inner    = Counting(1.second)
    val fx       = Effect.pingPong(Effect.patterned(Pattern.sweep(MotionDirection.Right))(inner))
    val rect     = Rect(0, 0, 9, 1)
    fx.process(500.millis, frame("abcdefghi"), rect)
    val afterMid = inner.calls
    fx.process(1500.millis, frame("abcdefghi"), rect)
    assert(inner.calls == afterMid)
    fx.process(2.seconds, frame("abcdefghi"), rect)
    val afterEnd = inner.calls
    fx.process(500.millis, frame("abcdefghi"), rect)
    assert(inner.calls > afterEnd)

  test("patterned clears its cache when sequence moves past a child"):
    val inner = Counting(1.second)
    val fx    = Effect.sequence(Effect.patterned(Pattern.sweep(MotionDirection.Right))(inner), Effect.fadeIn(1.second))
    val rect  = Rect(0, 0, 9, 1)
    fx.process(500.millis, frame("abcdefghi"), rect)
    val afterFirst = inner.calls
    assert(afterFirst > 0)
    fx.process(1.second, frame("abcdefghi"), rect)
    fx.process(500.millis, frame("abcdefghi"), rect)
    assert(inner.calls > afterFirst)

  test("patterned clears its cache when repeat overshoots its final cycle"):
    val inner           = Counting(1.second)
    val fx              = Effect.repeat(Effect.patterned(Pattern.sweep(MotionDirection.Right))(inner), 2)
    val rect            = Rect(0, 0, 9, 1)
    fx.process(500.millis, frame("abcdefghi"), rect)
    val afterFirstCycle = inner.calls
    fx.process(1500.millis, frame("abcdefghi"), rect)
    assert(inner.calls == afterFirstCycle)
    fx.process(2500.millis, frame("abcdefghi"), rect)
    fx.process(500.millis, frame("abcdefghi"), rect)
    assert(inner.calls > afterFirstCycle)

  test("patterned clips cleanly when area extends past buffer bounds and re-evaluates when area moves"):
    val fx     = Effect.patterned(Pattern.sweep(MotionDirection.Right, softness = 0.0001))(Effect.fadeIn(1.second))
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.setString(0, 0, "漢字", Style.Default.withFg(Color.White))
    fx.process(500.millis, buffer, Rect(0, 0, 6, 1))
    assert(buffer.get(0, 0).symbol == "漢")
    assert(buffer.isContinuation(1, 0))
    val moved  = Buffer(Rect(0, 0, 4, 1))
    moved.setString(0, 0, "漢字", Style.Default.withFg(Color.White))
    fx.process(500.millis, moved, Rect(2, 0, 2, 1))
    assert(moved.get(0, 0).symbol == "漢")
    assert(moved.get(2, 0).symbol == "字")
    assert(moved.isContinuation(3, 0))
