package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Buffer, Color, Rect, Size}
import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

final class CompositingSpec extends AnyFunSuite with PilotFixture:

  private val red: Color   = Color.Rgb(200, 0, 0)
  private val blue: Color  = Color.Rgb(0, 0, 200)
  private val black: Color = Color.Rgb(0, 0, 0)

  private def renderHost(width: Int, height: Int)(view: View): Buffer =
    val area   = Rect(0, 0, width, height)
    val buffer = Buffer(area)
    val host   = ElementHost()
    host.render(area, buffer, Theme.Dark, view)(using ReactiveScope.untracked)
    buffer

  test("opacity 0.0 hides the element and leaves underlying text intact"):
    val buf = renderHost(10, 2) {
      layers(
        text("UNDER").fg(blue),
        text("ABOVE").fg(red).opacity(0.0),
      )
    }
    assert(buf.get(0, 0).symbol == "U")
    assert(buf.get(0, 0).style.fg.contains(blue))
    assert(buf.get(4, 0).symbol == "R")

  test("opacity clamps NaN and negative to 0.0 and >1.0 to 1.0"):
    val el = text("X")
    assert(el.opacity(Double.NaN).props.opacity == 0.0)
    assert(el.opacity(-0.5).props.opacity == 0.0)
    assert(el.opacity(2.5).props.opacity == 1.0)
    assert(el.tint(black, Double.NaN).props.tint.contains((black, 0.0)))
    assert(el.tint(black, 3.0).props.tint.contains((black, 1.0)))

  test("opacity 0.5 blends foreground and background over underlying layer"):
    val buf = renderHost(6, 1) {
      layers(
        text("AAAAAA").fg(Color.White).bg(blue),
        text("BB").fg(red).bg(Color.Rgb(0, 200, 0)).opacity(0.5),
      )
    }
    assert(buf.get(0, 0).symbol == "B")
    assert(buf.get(0, 0).style.fg.contains(Color.blend(red, Color.White, 0.5)))
    assert(buf.get(0, 0).style.bg.contains(Color.blend(Color.Rgb(0, 200, 0), blue, 0.5)))
    // unstyled blanks outside "BB" preserve "A"
    assert(buf.get(2, 0).symbol == "A")
    assert(buf.get(2, 0).style.bg.contains(blue))

  test("tint applies a scrim over both element glyphs and unstyled blanks revealing underneath"):
    val buf = renderHost(6, 1) {
      layers(
        text("AAAAAA").fg(Color.White).bg(blue),
        text("BB").fg(red).bg(blue).tint(black, 0.5),
      )
    }
    assert(buf.get(0, 0).symbol == "B")
    assert(buf.get(0, 0).style.fg.contains(Color.blend(black, red, 0.5)))
    assert(buf.get(0, 0).style.bg.contains(Color.blend(black, blue, 0.5)))
    // unstyled blank at x=2 keeps underlying "A" and tints it
    assert(buf.get(2, 0).symbol == "A")
    assert(buf.get(2, 0).style.fg.contains(Color.blend(black, Color.White, 0.5)))
    assert(buf.get(2, 0).style.bg.contains(Color.blend(black, blue, 0.5)))

  test("zIndex orders children in layers stably"):
    val buf = renderHost(6, 1) {
      layers(
        text("TOP   ").zIndex(10),
        text("MID1  ").zIndex(0),
        text("MID2  ").zIndex(0),
        text("UNDER ").zIndex(-1),
      )
    }
    assert(buf.get(0, 0).symbol == "T")
    assert(buf.get(1, 0).symbol == "O")
    assert(buf.get(2, 0).symbol == "P")

    // Equal zIndex preserves exact declaration order (later paints over earlier)
    val ties = renderHost(6, 1) {
      layers(
        text("FIRST ").zIndex(5),
        text("SECOND").zIndex(5),
      )
    }
    assert(ties.get(0, 0).symbol == "S")
    assert(ties.get(5, 0).symbol == "D")

    // Negative zIndex paints behind default 0
    val neg = renderHost(6, 1) {
      layers(
        text("ZERO  "),
        text("MINUS ").zIndex(-2),
      )
    }
    assert(neg.get(0, 0).symbol == "Z")

  test("zIndex orders queued portals stably and portal opacity/tint composite over base layer"):
    val backend = HeadlessBackend(Size(12, 3))
    val app     = new TuiApp:
      def view(using ReactiveScope, Theme): Element =
        layers(
          text("BASEBASEBASE").fg(Color.White).bg(blue),
          portal(dx = 0, dy = 0, width = 6, height = 1)(text("HIGHHH")).zIndex(10),
          portal(dx = 0, dy = 0, width = 6, height = 1)(text("LOWWWW")).zIndex(-1),
          portal(dx = 0, dy = 1, width = 6, height = 1)(text("FIRST ")).zIndex(2),
          portal(dx = 0, dy = 1, width = 6, height = 1)(text("SECOND")).zIndex(2),
          portal(dx = 0, dy = 2, width = 4, height = 1)(text("OPAQ").fg(red).bg(blue)).opacity(0.5),
        )
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    val lines   = pilot.screenLines
    val buf     = pilot.lastFrame
    pilot.interrupt()
    val _       = pilot.awaitTermination()

    assert(lines(0).startsWith("HIGHHH"))
    assert(lines(1).startsWith("SECOND"))
    assert(lines(2).startsWith("OPAQ"))
    assert(buf.get(0, 2).style.fg.contains(Color.blend(red, Color.White, 0.5)))

  test("zIndex on portal content applies when portal wrapper has default zIndex"):
    val backend = HeadlessBackend(Size(10, 1))
    val app     = new TuiApp:
      def view(using ReactiveScope, Theme): Element =
        layers(
          portal(dx = 0, dy = 0, width = 6, height = 1)(text("FRONT ").zIndex(5)),
          portal(dx = 0, dy = 0, width = 6, height = 1)(text("BACK  ").zIndex(1)),
        )
    val pilot   = startPilot(backend)(app.runWith(backend))
    pilot.waitForIdle()
    val line    = pilot.screenLines.head
    pilot.interrupt()
    val _       = pilot.awaitTermination()

    assert(line.startsWith("FRONT"))
