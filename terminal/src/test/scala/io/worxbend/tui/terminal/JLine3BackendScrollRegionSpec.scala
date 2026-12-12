package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Rect, Size, Style}

import org.jline.terminal.Size as JLineSize

import org.scalatest.funsuite.AnyFunSuite

/** The bytes [[JLine3Backend]] writes for a hardware scroll, and the diff baseline it leaves behind.
  *
  * `ScrollRegionSpec` pins the sequence builders and the headless backend; nothing else reaches the JLine path, where
  * the region is set, scrolled and released in one write and the frame baseline is shifted to match. That shift is the
  * whole point of a hardware scroll, so the last test here checks that the next draw repaints only the exposed row.
  */
final class JLine3BackendScrollRegionSpec extends AnyFunSuite:

  private val Width  = 10
  private val Height = 5

  private def scrolling[A](body: WiredTerminal => A): A =
    WiredTerminal.using("xterm-256color") { harness =>
      harness.terminal.setSize(JLineSize.of(Width, Height))
      body(harness)
    }

  private def frame(rows: String*): Buffer =
    val buffer = Buffer(Rect(0, 0, Width, Height))
    rows.zipWithIndex.foreach((text, y) => buffer.setString(0, y, text, Style.Default))
    buffer

  test("a scroll sets the region, scrolls it and releases it in one exact write"):
    scrolling { harness =>
      assert(harness.backend.draw(frame("0", "1", "2", "3", "4")).isRight)
      harness.forget()
      assert(harness.backend.scrollRegionUp(RowRange(1, 3), 1).isRight)
      assert(
        harness.written ==
          AnsiSequences.setScrollRegion(1, 3) + AnsiSequences.scrollUp(1) + AnsiSequences.ResetScrollRegion
      )
    }

  test("a region reaching past the bottom row is refused and writes nothing"):
    scrolling { harness =>
      assert(harness.backend.draw(frame("0")).isRight)
      harness.forget()
      val region  = RowRange(0, Height)
      val refused = harness.backend.scrollRegionUp(region, 1)
      val reason  = s"row range $region does not fit a terminal of ${Size(Width, Height)}"
      assert(refused == Left(BackendError.UnsupportedTerminal(reason)))
      assert(harness.written == "")
    }

  test("scrolling by zero lines succeeds and writes nothing"):
    scrolling { harness =>
      assert(harness.backend.draw(frame("0")).isRight)
      harness.forget()
      assert(harness.backend.scrollRegionDown(RowRange(0, 3), 0) == Right(()))
      assert(harness.written == "")
    }

  test("the draw after a scroll writes only the row the scroll exposed"):
    scrolling { harness =>
      assert(harness.backend.draw(frame("0", "1", "2", "3", "4")).isRight)
      assert(harness.backend.scrollRegionUp(RowRange(1, 3), 1).isRight)
      harness.forget()
      assert(harness.backend.draw(frame("0", "2", "3", "x", "4")).isRight)
      val exposedRow = AnsiSequences.moveTo(0, 3) + Sgr.sgr(Style.Default, ColorDepth.TrueColor) + "x"
      assert(harness.written == AnsiSequences.frame(exposedRow, synchronizedOutput = true))
    }

  test("scrollRegion accepts ScrollDirection directly"):
    scrolling { harness =>
      assert(harness.backend.draw(frame("0", "1", "2", "3", "4")).isRight)
      harness.forget()
      assert(harness.backend.scrollRegion(RowRange(1, 3), 1, ScrollDirection.Down).isRight)
      assert(
        harness.written ==
          AnsiSequences.setScrollRegion(1, 3) + AnsiSequences.scrollDown(1) + AnsiSequences.ResetScrollRegion
      )
    }
