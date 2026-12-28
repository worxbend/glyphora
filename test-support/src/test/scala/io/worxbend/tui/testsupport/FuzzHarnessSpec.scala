package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{AnsiParser, Buffer, CharWidth, Color, GridLayout, LayoutSolver, Rect, TerminalEmulator}

import org.scalatest.funsuite.AnyFunSuite

final class FuzzHarnessSpec extends AnyFunSuite:

  test("same seed produces identical sequences and different seeds diverge"):
    val a = Vector.newBuilder[Long]
    val b = Vector.newBuilder[Long]
    val c = Vector.newBuilder[Long]
    FuzzHarness.check("seq-a", seed = 12345L, iterations = 25)(gen => a += gen.nextLong())
    FuzzHarness.check("seq-b", seed = 12345L, iterations = 25)(gen => b += gen.nextLong())
    FuzzHarness.check("seq-c", seed = 99999L, iterations = 25)(gen => c += gen.nextLong())
    assert(a.result() == b.result())
    assert(a.result() != c.result())

  test("failure message reports exact seed and iteration for checkAt replay"):
    var captured = ""
    val err      = intercept[AssertionError] {
      FuzzHarness.check("boom", seed = 77L, iterations = 10) { gen =>
        val v = gen.nextInt(1000)
        assert(v != v || gen.nextInt(5) != 3, s"hit $v")
      }
    }
    captured = err.getMessage
    assert(captured.contains("boom"))
    assert(captured.contains("seed=77L"))
    assert(captured.contains("iteration"))

  test("fuzz AnsiParser on arbitrary Unicode and ANSI streams"):
    FuzzHarness.check("AnsiParser", iterations = 400) { gen =>
      val parser = AnsiParser()
      val input  = if gen.nextBoolean() then gen.nextAnsiString(40) else gen.nextUnicodeString(40)
      val lines  = parser.feed(input)
      assert(lines.forall(_.width >= 0))
    }

  test("fuzz TerminalEmulator on arbitrary ANSI, Unicode, and resizes"):
    FuzzHarness.check("TerminalEmulator", iterations = 200) { gen =>
      val cols = gen.nextIntBetween(1, 60)
      val rows = gen.nextIntBetween(1, 24)
      val emu  = TerminalEmulator(cols, rows, maxScrollback = gen.nextIntBetween(0, 100))
      emu.feed(gen.nextAnsiString(48))
      emu.feed(gen.nextUnicodeString(32))
      val buf  = Buffer(Rect(0, 0, cols, rows))
      emu.renderTo(buf.area, buf, scrollOffset = gen.nextIntBetween(0, 20), showCursor = gen.nextBoolean())
      assert(buf.area.width == cols && buf.area.height == rows)
    }

  test("fuzz LayoutSolver on arbitrary constraints and available space"):
    FuzzHarness.check("LayoutSolver", iterations = 500) { gen =>
      val constraints = gen.nextConstraints(10)
      val available   = gen.nextIntBetween(0, 200)
      val sizes       = LayoutSolver.solve(constraints, available)
      assert(sizes.length == constraints.length)
      assert(sizes.forall(_ >= 0))
      val rects       = io.worxbend.tui.core.Layout.horizontal(constraints*).split(Rect(0, 0, available, 10))
      assert(rects.length == constraints.length)
      assert(rects.forall(r => r.x >= 0 && r.width >= 0 && r.right <= available))
    }

  test("fuzz GridLayout on arbitrary rows, columns, gaps, and areas"):
    FuzzHarness.check("GridLayout", iterations = 300) { gen =>
      val cols   = gen.nextConstraints(6)
      val rows   = gen.nextConstraints(6)
      val grid   = GridLayout(cols, rows).withGap(gen.nextIntBetween(0, 3), gen.nextIntBetween(0, 3))
      val area   = gen.nextRect(maxCoord = 20, maxDim = 80)
      val tracks = grid.tracks(area)
      assert(tracks.columns.length == cols.length)
      assert(tracks.rows.length == rows.length)
      if cols.nonEmpty && rows.nonEmpty then
        val c    = gen.nextIntBetween(0, cols.length - 1)
        val r    = gen.nextIntBetween(0, rows.length - 1)
        val cell = grid.cell(tracks, io.worxbend.tui.core.GridPlacement(c, r))
        assert(cell.width >= 0 && cell.height >= 0)
    }

  test("fuzz Buffer.blitComposite on arbitrary rects, opacities, and tints"):
    FuzzHarness.check("Buffer.blitComposite", iterations = 300) { gen =>
      val dst  = Buffer(Rect(0, 0, gen.nextIntBetween(0, 20), gen.nextIntBetween(0, 12)))
      val src  = Buffer(Rect(0, 0, gen.nextIntBetween(0, 20), gen.nextIntBetween(0, 12)))
      if !src.area.isEmpty then
        src.setString(0, 0, gen.nextUnicodeString(16), io.worxbend.tui.core.Style.Default.withFg(Color.Cyan))
      val pos  = io.worxbend.tui.core.Position(gen.nextIntBetween(-5, 25), gen.nextIntBetween(-5, 15))
      val tint = if gen.nextBoolean() then Some((Color.Magenta, gen.nextDoubleSpecial())) else None
      dst.blitComposite(src, pos, gen.nextDoubleSpecial(), tint)
    }

  test("fuzz CharWidth on arbitrary Unicode, CJK, emoji, bidi, and surrogates"):
    FuzzHarness.check("CharWidth", iterations = 500) { gen =>
      val s = gen.nextUnicodeString(64)
      assert(CharWidth.of(s) >= 0)
      assert(CharWidth.substringByWidth(s, gen.nextIntBetween(0, 40)).length <= s.length)
    }
