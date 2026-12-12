package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

final class EffectSpec extends AnyFunSuite:

  private def filledBuffer(width: Int = 6, height: Int = 2): Buffer =
    val buffer = Buffer(Rect(0, 0, width, height))
    (0 until height).foreach(y => buffer.setString(0, y, "x" * width, Style.Default.withFg(Color.White)))
    buffer

  private def visibleCells(buffer: Buffer): Int =
    (0 until buffer.area.height)
      .map(y => (0 until buffer.area.width).count(x => !buffer.get(x, y).isBlank))
      .sum

  test("easing curves hit both endpoints; the non-overshoot families are monotone"):
    // Back/Elastic/Bounce intentionally overshoot or bounce, so they are excluded from the monotonicity check.
    val overshoots = Set(
      Easing.BackIn,
      Easing.BackOut,
      Easing.BackInOut,
      Easing.ElasticIn,
      Easing.ElasticOut,
      Easing.ElasticInOut,
      Easing.BounceIn,
      Easing.BounceOut,
      Easing.BounceInOut,
    )
    Easing.values.foreach { easing =>
      assert(math.abs(easing(0.0)) < 1e-9, easing)
      assert(math.abs(easing(1.0) - 1.0) < 1e-9, easing)
      assert(easing(-1.0) == easing(0.0)) // inputs below 0 clamp to the start
      if !overshoots.contains(easing) then
        val samples = (0 to 10).map(i => easing(i / 10.0))
        assert(samples.zip(samples.tail).forall(_ <= _), s"$easing not monotone: $samples")
    }

  test("a tween interpolates between endpoints and reports completion"):
    val tween = Tween(0.0, 10.0, 1.second, Easing.Linear)
    assert(tween.at(Duration.Zero) == 0.0)
    assert(math.abs(tween.at(500.millis) - 5.0) < 1e-9)
    assert(tween.at(2.seconds) == 10.0)
    assert(!tween.isDone(500.millis))
    assert(tween.isDone(1.second))

  test("sweepIn reveals columns monotonically until everything shows"):
    val effect = Effect.sweepIn(1.second, Easing.Linear)
    val half   = filledBuffer()
    effect.process(500.millis, half, half.area)
    assert(visibleCells(half) == 6) // half of 12 cells
    val done = filledBuffer()
    effect.process(1.second, done, done.area)
    assert(visibleCells(done) == 12)
    assert(effect.isDone(1.second))

  test("coalesce reveals more cells as time passes and finishes complete"):
    val effect = Effect.coalesce(1.second, Easing.Linear)
    val counts = Seq(100.millis, 500.millis, 900.millis, 1.second).map { elapsed =>
      val buffer = filledBuffer(10, 4)
      effect.process(elapsed, buffer, buffer.area)
      visibleCells(buffer)
    }
    assert(counts.zip(counts.tail).forall(_ <= _), counts)
    assert(counts.last == 40)

  test("dissolve is coalesce reversed: everything visible at start, nothing at the end"):
    val effect = Effect.dissolve(1.second, Easing.Linear)
    val start  = filledBuffer(10, 4)
    effect.process(Duration.Zero, start, start.area)
    assert(visibleCells(start) == 40)
    val end    = filledBuffer(10, 4)
    effect.process(1.second, end, end.area)
    assert(visibleCells(end) == 0)

  test("fadeIn scales foreground colors up from black"):
    val effect = Effect.fadeIn(1.second, Easing.Linear)
    val dark   = filledBuffer()
    effect.process(Duration.Zero, dark, dark.area)
    assert(dark.get(0, 0).style.fg.contains(Color.Rgb(0, 0, 0)))
    val bright = filledBuffer()
    effect.process(1.second, bright, bright.area)
    assert(bright.get(0, 0).style.fg.contains(Color.White)) // completed fade leaves the original colors intact

  test("a fadeIn with a negative duration is already finished"):
    val buffer = filledBuffer()
    Effect.fadeIn((-1).second, Easing.Linear).process(Duration.Zero, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.White))

  test("typewriter reveals cells in reading order"):
    val effect = Effect.typewriter(1.second)
    val buffer = filledBuffer(6, 2)
    effect.process(500.millis, buffer, buffer.area)
    assert((0 until 6).forall(x => !buffer.get(x, 0).isBlank)) // first row complete
    assert((0 until 6).forall(x => buffer.get(x, 1).isBlank)) // second row still hidden

  test("sequence runs children back to back with shifted elapsed time"):
    val effect = Effect.sequence(Effect.dissolve(1.second, Easing.Linear), Effect.sweepIn(1.second, Easing.Linear))
    assert(effect.duration == 2.seconds)
    val during = filledBuffer()
    effect.process(1500.millis, during, during.area) // 500ms into sweepIn
    assert(visibleCells(during) == 6)
    assert(effect.isDone(2.seconds))

  test("parallel lasts as long as its longest child"):
    assert(Effect.parallel(Effect.fadeIn(1.second), Effect.typewriter(2.seconds)).duration == 2.seconds)

  test("an empty parallel takes no time; one with an endless child never ends"):
    assert(Effect.parallel().duration == Duration.Zero)
    assert(Effect.parallel(Effect.pulse(), Effect.fadeIn(1.second)).duration == Duration.Inf)

  test("parallel applies each child to the same frame in order"):
    val first    = Effect.fadeIn(1.second, Easing.Linear)
    val second   = Effect.typewriter(1.second)
    val combined = Buffer(Rect(0, 0, 4, 1))
    combined.setString(0, 0, "abcd", Style.Default.withFg(Color.White))
    val expected = combined.snapshot
    Effect.parallel(first, second).process(500.millis, combined, combined.area)
    first.process(500.millis, expected, expected.area)
    second.process(500.millis, expected, expected.area)
    assert(combined == expected)

  test("sequence at its exact duration paints the inner effect's end state"):
    val effect = Effect.sequence(Effect.fadeOut(1.second, Easing.Linear))
    val buffer = filledBuffer()
    effect.process(1.second, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.Rgb(0, 0, 0)))

  test("sequence at an interior boundary starts the next effect"):
    val effect = Effect.sequence(Effect.fadeOut(1.second, Easing.Linear), Effect.dissolve(1.second, Easing.Linear))
    val buffer = filledBuffer()
    effect.process(1.second, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.White))
    assert(!buffer.get(0, 0).isBlank)

  test("sequence of two at its exact duration paints the last effect's end state"):
    val effect = Effect.sequence(Effect.fadeIn(1.second, Easing.Linear), Effect.fadeOut(1.second, Easing.Linear))
    val buffer = filledBuffer()
    effect.process(2.seconds, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.Rgb(0, 0, 0)))

  test("an empty sequence has zero duration and leaves the buffer untouched; a finished one skips all steps"):
    val empty     = Effect.sequence()
    assert(empty.duration == Duration.Zero)
    val untouched = filledBuffer()
    empty.process(Duration.Zero, untouched, untouched.area)
    assert(untouched == filledBuffer())

    val listSteps = List(Effect.fadeOut(1.second, Easing.Linear), Effect.sweepIn(1.second, Easing.Linear))
    val chained   = Effect.sequence(listSteps*)
    val pastEnd   = filledBuffer()
    chained.process(3.seconds, pastEnd, pastEnd.area)
    assert(pastEnd == filledBuffer())

  test("repeat once at its exact duration paints the effect's end state"):
    val effect = Effect.repeat(Effect.fadeOut(1.second, Easing.Linear), 1)
    val buffer = filledBuffer()
    effect.process(1.second, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.Rgb(0, 0, 0)))

  test("repeat at the boundary between cycles restarts the effect"):
    val effect = Effect.repeat(Effect.fadeOut(1.second, Easing.Linear), 2)
    val buffer = filledBuffer()
    effect.process(1.second, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.White))

  test("repeat at its exact duration paints the last cycle's end state"):
    val effect = Effect.repeat(Effect.fadeOut(1.second, Easing.Linear), 2)
    val buffer = filledBuffer()
    effect.process(2.seconds, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.Rgb(0, 0, 0)))

  test("delay holds the effect at progress zero, then plays it"):
    val effect  = Effect.delay(1.second, Effect.sweepIn(1.second, Easing.Linear))
    val held    = filledBuffer()
    effect.process(500.millis, held, held.area)
    assert(visibleCells(held) == 0)
    val playing = filledBuffer()
    effect.process(1500.millis, playing, playing.area)
    assert(visibleCells(playing) == 6)

  test("pulse never finishes"):
    val effect = Effect.pulse(100.millis)
    assert(!effect.isDone(1.hour))

  test("a pulse period shorter than a millisecond does not divide by zero on the render thread"):
    // an ArithmeticException here escapes `Frame.applyEffect` and unwinds the whole render loop
    val subMilli = filledBuffer()
    Effect.pulse(500.micros).process(3.millis, subMilli, subMilli.area)
    assert(subMilli.get(0, 0).style.fg.nonEmpty)
    val zero     = filledBuffer()
    Effect.pulse(Duration.Zero).process(3.millis, zero, zero.area)
    assert(zero.get(0, 0).style.fg.nonEmpty)

  test("no easing makes a fade emit an out-of-range rgb channel"):
    val elapsedSamples = Seq(0, 50, 100, 150, 200, 400, 600, 800, 1000).map(_.millis)
    Easing.values.foreach { easing =>
      Seq(Effect.fadeIn(1.second, easing), Effect.fadeOut(1.second, easing)).foreach { effect =>
        elapsedSamples.foreach { elapsed =>
          val buffer = filledBuffer()
          effect.process(elapsed, buffer, buffer.area)
          buffer.get(0, 0).style.fg.foreach {
            case Color.Rgb(r, g, b) =>
              assert(
                Seq(r, g, b).forall(channel => channel >= 0 && channel <= 255),
                s"$easing at $elapsed produced Rgb($r, $g, $b)",
              )
            case _                  => ()
          }
        }
      }
    }

  test("repeating an endless effect zero times finishes immediately instead of never"):
    val effect = Effect.repeat(Effect.pulse(), 0)
    assert(effect.duration == Duration.Zero)
    assert(effect.isDone(Duration.Zero), "an effect that is never played must not hold its tick-rate redraws open")
    val buffer = filledBuffer()
    effect.process(1.second, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.White)) // zero repetitions render nothing

  test("evolve under an easing that dips below zero shows the first symbol instead of indexing before it"):
    val buffer = Buffer(Rect(0, 0, 1, 1))
    buffer.setString(0, 0, "a", Style.Default)
    Effect.evolve(Effect.ShadeSymbols, 1.second, Easing.BackIn).process(100.millis, buffer, buffer.area)
    assert(buffer.get(0, 0).symbol == "░")

  test("no easing makes evolve index outside its symbols"):
    val elapsedSamples = (0 to 20).map(i => (i * 50).millis)
    Easing.values.foreach { easing =>
      elapsedSamples.foreach { elapsed =>
        val buffer = filledBuffer()
        Effect.evolve(Effect.ShadeSymbols, 1.second, easing).process(elapsed, buffer, buffer.area)
        assert((Effect.ShadeSymbols :+ "x").contains(buffer.get(0, 0).symbol), s"$easing at $elapsed")
      }
    }

  test("repeating an effect practically forever saturates its duration instead of throwing"):
    val effect = Effect.repeat(Effect.fadeIn(10.seconds), Int.MaxValue)
    assert(effect.duration == Duration.Inf)
    assert(!effect.isDone(1.hour))

  test("a sequence longer than a FiniteDuration can hold saturates its duration instead of throwing"):
    val huge   = Effect.fadeIn(Duration.fromNanos(Long.MaxValue / 2 + 1))
    val effect = Effect.sequence(huge, huge)
    assert(effect.duration == Duration.Inf)
    assert(!effect.isDone(1.hour))

  test("a ping-pong of an effect too long to double saturates its duration instead of throwing"):
    val effect = Effect.pingPong(Effect.fadeIn(Duration.fromNanos(Long.MaxValue / 2 + 1)))
    assert(effect.duration == Duration.Inf)
    assert(!effect.isDone(1.hour))

  test("a ping-pong of an effect too long to double still plays its way back"):
    val span   = Duration.fromNanos(Long.MaxValue / 2 + 1)
    val effect = Effect.pingPong(Effect.fadeIn(span, Easing.Linear))
    val buffer = filledBuffer()
    effect.process(span + 1.nano, buffer, buffer.area)
    assert(buffer.get(0, 0).style.fg.contains(Color.White))

  test("a delay that pushes a long effect past what a FiniteDuration can hold saturates instead of throwing"):
    val effect = Effect.delay((100 * 365).days, Effect.fadeIn((200 * 365).days))
    assert(effect.duration == Duration.Inf)
    assert(!effect.isDone(1.second))

  private def wideAtEdgeFrame(): Buffer =
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "ab漢", Style.Default)
    buffer.setString(4, 0, "XY", Style.Default)
    buffer

  test("slideIn never lets a wide glyph on the area's last column spill past it"):
    val buffer = wideAtEdgeFrame()
    Effect.slideIn(MotionDirection.Left, 4.seconds, Easing.Linear).process(3.seconds, buffer, Rect(0, 0, 4, 1))
    assert(buffer.get(3, 0) == Cell(" ", Style.Default))
    assert(buffer.get(4, 0).symbol == "X")

  test("evolve never lets a wide symbol on the area's last column spill past it"):
    // column 3 is the area's last and holds text, so evolve writes its symbol there
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "ab cXY", Style.Default)
    Effect.evolve(Seq("漢"), 1.second).process(Duration.Zero, buffer, Rect(0, 0, 4, 1))
    assert(buffer.get(3, 0) == Cell(" ", Style.Default))
    assert(buffer.get(4, 0).symbol == "X")

  test("patterned never copies a wide glyph on the area's last column past it"):
    val buffer     = wideAtEdgeFrame()
    val wideAtEdge = new Effect:
      def duration: Duration                                                 = 1.second
      def process(elapsed: FiniteDuration, buffer: Buffer, area: Rect): Unit =
        buffer.set(area.right - 1, area.y, Cell("漢", Style.Default))
    Effect.patterned((progress, _, _, _) => progress)(wideAtEdge).process(Duration.Zero, buffer, Rect(0, 0, 4, 1))
    assert(buffer.get(4, 0).symbol == "X")

  test("evolve preserves wide symbol continuations and leaves blanks and outside cells untouched"):
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "a bXY", Style.Default)
    Effect.evolve(Seq("漢"), 1.second).process(Duration.Zero, buffer, Rect(0, 0, 3, 1))
    assert(buffer.get(0, 0).symbol == "漢")
    assert(buffer.isContinuation(1, 0))
    assert(buffer.get(2, 0) == Cell(" ", Style.Default))
    assert(buffer.get(3, 0).symbol == "X")

  test("slideIn shifts wide graphemes cleanly inside a sub-area and clears when shifted past extent"):
    val area   = Rect(1, 0, 4, 1)
    val buffer = Buffer(Rect(0, 0, 6, 1))
    buffer.setString(0, 0, "L漢abR", Style.Default)
    val start  = buffer.snapshot
    Effect.slideIn(MotionDirection.Left, 1.second, Easing.Linear).process(Duration.Zero, start, area)
    assert(start.get(0, 0).symbol == "L")
    assert((1 until 5).forall(x => start.get(x, 0).isBlank))
    assert(start.get(5, 0).symbol == "R")

    val leftMid = buffer.snapshot
    Effect.slideIn(MotionDirection.Left, 4.seconds, Easing.Linear).process(2.seconds, leftMid, area)
    assert(leftMid.get(0, 0).symbol == "L")
    assert(leftMid.get(1, 0).isBlank)
    assert(leftMid.get(2, 0).isBlank)
    assert(leftMid.get(3, 0).symbol == "漢")
    assert(leftMid.isContinuation(4, 0))
    assert(leftMid.get(5, 0).symbol == "R")

    val rightBuf = Buffer(Rect(0, 0, 6, 1))
    rightBuf.setString(0, 0, "Lab漢R", Style.Default)
    Effect.slideIn(MotionDirection.Right, 4.seconds, Easing.Linear).process(2.seconds, rightBuf, area)
    assert(rightBuf.get(0, 0).symbol == "L")
    assert(rightBuf.get(1, 0).symbol == "漢")
    assert(rightBuf.isContinuation(2, 0))
    assert(rightBuf.get(3, 0).isBlank)
    assert(rightBuf.get(4, 0).isBlank)
    assert(rightBuf.get(5, 0).symbol == "R")

  test("sweepIn erases wide graphemes cleanly and clips areas extending past buffer bounds"):
    val buffer = Buffer(Rect(0, 0, 4, 1))
    buffer.setString(0, 0, "漢字", Style.Default)
    Effect.sweepIn(4.seconds, Easing.Linear).process(1.second, buffer, Rect(0, 0, 6, 1))
    assert(buffer.get(0, 0).symbol == "漢")
    assert(buffer.isContinuation(1, 0))
    assert(buffer.get(2, 0).isBlank)
    assert(buffer.get(3, 0).isBlank)

    val cutHalf = Buffer(Rect(0, 0, 4, 1))
    cutHalf.setString(0, 0, "漢字", Style.Default)
    Effect.sweepIn(4.seconds, Easing.Linear).process(1.second, cutHalf, cutHalf.area)
    assert(cutHalf.get(0, 0).isBlank)
    assert(cutHalf.get(1, 0).isBlank)
    assert(cutHalf.get(2, 0).isBlank)
    assert(cutHalf.get(3, 0).isBlank)
