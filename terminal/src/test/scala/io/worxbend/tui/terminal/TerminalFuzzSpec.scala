package io.worxbend.tui.terminal

import io.worxbend.tui.testsupport.FuzzHarness

import org.scalatest.funsuite.AnyFunSuite

final class TerminalFuzzSpec extends AnyFunSuite:

  test("fuzz InputDecoder on arbitrary ANSI, Unicode, and byte sequences"):
    FuzzHarness.check("InputDecoder", iterations = 400) { gen =>
      val input = if gen.nextBoolean() then gen.nextAnsiString(32) else gen.nextUnicodeString(32)
      val units = input.toCharArray.map(_.toInt)
      var idx   = 0
      val dec   = InputDecoder(
        _ =>
          if idx < units.length then
            val v = units(idx)
            idx += 1
            v
          else InputDecoder.ReadExpired,
        escapeTimeoutMillis = 1L,
        nanoTime = () => 0L,
      )
      var steps = 0
      while (idx < units.length || dec.hasPending) && steps < 512 do
        val _ = dec.decode(1L)
        steps += 1
    }

  test("fuzz MouseReports on arbitrary parameter tuples and extremes"):
    val extremes = IndexedSeq(Int.MinValue, Int.MinValue + 1, -1, 0, 1, 32, 64, 128, 255, 1000, Int.MaxValue)
    FuzzHarness.check("MouseReports", iterations = 500) { gen =>
      val p1 = if gen.nextBoolean() then gen.choose(extremes) else gen.nextInt()
      val p2 = if gen.nextBoolean() then gen.choose(extremes) else gen.nextInt()
      val p3 = if gen.nextBoolean() then gen.choose(extremes) else gen.nextInt()
      val _  = MouseReports.sgr(Seq(p1, p2, p3), gen.nextBoolean())
      val _  = MouseReports.urxvt(Seq(p1, p2, p3))
      val _  = MouseReports.x10(p1, p2, p3)
    }

  test("fuzz SixelEncoder on arbitrary small RGBA images"):
    FuzzHarness.check("SixelEncoder", iterations = 200) { gen =>
      val img = gen.nextRgbaImage(maxDim = 18)
      SixelEncoder.encodeBody(img) match
        case Right(body) =>
          assert(SixelEncoder.validateBody(body).isRight)
          assert(SixelEncoder.wrap(body) == SixelEncoder.Introducer + body + SixelEncoder.Terminator)
        case Left(_)     => ()
    }

  test("fuzz SixelEncoder round-trip with 252-color worst-case bands"):
    val palette = Array.tabulate(252) { i =>
      val r = (i / 42) * 51
      val g = ((i / 6) % 7) * 42
      val b = (i       % 6) * 51
      0xff000000 | (r << 16) | (g << 8) | b
    }
    FuzzHarness.check("SixelEncoder-252color", iterations = 50) { gen =>
      val w   = gen.nextIntBetween(42, 320)
      val h   = gen.nextIntBetween(6, 24)
      val off = gen.nextInt(palette.length)
      val img = io.worxbend.tui.core.RgbaImage.tabulate(w, h) { (x, y) =>
        if gen.nextInt(3) == 0 then 0x00000000
        else if x >= w - 42 then palette(((x - (w - 42)) * 6 + (y % 6) + off) % palette.length)
        else palette((x + y * 7 + off)                                        % palette.length)
      }
      SixelEncoder.encodeBody(img) match
        case Right(body) =>
          assert(SixelEncoder.validateBody(body).isRight)
          assert(SixelEncoder.wrap(body) == SixelEncoder.Introducer + body + SixelEncoder.Terminator)
        case Left(_)     => ()
    }

  test("fuzz AnsiSequences.tmuxPassthrough escapes every inner ESC and rejects NUL/empty"):
    FuzzHarness.check("tmuxPassthrough", iterations = 400) { gen =>
      val raw = if gen.nextBoolean() then gen.nextAnsiString(24) else gen.nextUnicodeString(24)
      AnsiSequences.tmuxPassthrough(raw) match
        case None          => assert(raw.isEmpty || raw.indexOf('\u0000') >= 0)
        case Some(wrapped) =>
          assert(wrapped.startsWith("\u001bPtmux;"))
          assert(wrapped.endsWith("\u001b\\"))
          val innerLen = wrapped.length - "\u001bPtmux;".length - "\u001b\\".length
          var i        = "\u001bPtmux;".length
          val end      = i + innerLen
          while i < end do
            if wrapped.charAt(i) == '\u001b' then
              assert(i + 1 < end && wrapped.charAt(i + 1) == '\u001b', "unescaped ESC inside tmuxPassthrough")
              i += 2
            else i += 1
    }
