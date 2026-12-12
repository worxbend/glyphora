package io.worxbend.tui.terminal

import org.scalatest.funsuite.AnyFunSuite

import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.{DurationInt, DurationLong}

import io.worxbend.tui.terminal.ScriptedInput.{csi, decoder}

/** The `GLYPHORA_*` switches a user sets when a terminal misreports itself: colour depth, keyboard protocol, mouse mode
  * escape delay and the capability probe. Each one only ever narrows what the library would otherwise do.
  */
final class EnvironmentOverridesSpec extends AnyFunSuite:

  test("GLYPHORA_COLOR_DEPTH pins the palette over every other variable"):
    val kitty = Map("TERM" -> "xterm-kitty", "COLORTERM" -> "truecolor")
    assert(ColorDepth.detect(kitty + ("GLYPHORA_COLOR_DEPTH" -> "16")) == ColorDepth.Ansi16)
    assert(ColorDepth.detect(kitty + ("GLYPHORA_COLOR_DEPTH" -> "256")) == ColorDepth.Ansi256)
    assert(ColorDepth.detect(Map("TERM" -> "vt100", "GLYPHORA_COLOR_DEPTH" -> "truecolor")) == ColorDepth.TrueColor)
    assert(ColorDepth.detect(kitty + ("GLYPHORA_COLOR_DEPTH" -> "mono")) == ColorDepth.Monochrome)
    assert(ColorDepth.detect(kitty + ("GLYPHORA_COLOR_DEPTH" -> "none")) == ColorDepth.NoColor)
    assert(ColorDepth.detect(kitty + ("GLYPHORA_COLOR_DEPTH" -> "lots")) == ColorDepth.TrueColor, "unknown is ignored")

  test("GLYPHORA_KEYBOARD=legacy keeps the kitty keyboard protocol off even when the terminal offers it"):
    val offered = TerminalCapabilities(kittyKeyboard = Support.Yes)
    assert(JLine3Backend.gatedByEnvironment(offered, Map("GLYPHORA_KEYBOARD" -> "legacy")).kittyKeyboard == Support.No)
    assert(JLine3Backend.gatedByEnvironment(offered, Map.empty).kittyKeyboard == Support.Yes)

  test("GLYPHORA_MOUSE turns capture off, or holds it to buttons when an app asks for all motion"):
    val off     = Map("GLYPHORA_MOUSE" -> "off")
    val buttons = Map("GLYPHORA_MOUSE" -> "buttons")
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.AllMotion, off) == MouseCaptureMode.Off)
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.AllMotion, buttons) == MouseCaptureMode.Buttons)
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.AllMotion, Map.empty) == MouseCaptureMode.AllMotion)
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.Buttons, buttons) == MouseCaptureMode.Buttons)
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.Off, buttons) == MouseCaptureMode.Off)

  test("GLYPHORA_ESCAPE_DELAY sets how long a lone Esc waits, in milliseconds, within bounds"):
    assert(EnvironmentOverrides.escapeDelayMillis(Map.empty) == InputDecoder.DefaultEscapeTimeoutMillis)
    assert(EnvironmentOverrides.escapeDelayMillis(Map("GLYPHORA_ESCAPE_DELAY" -> "200")) == 200L)
    assert(EnvironmentOverrides.escapeDelayMillis(Map("GLYPHORA_ESCAPE_DELAY" -> "0")) == 1L)
    assert(EnvironmentOverrides.escapeDelayMillis(Map("GLYPHORA_ESCAPE_DELAY" -> "99999")) == 2000L)
    assert(
      EnvironmentOverrides.escapeDelayMillis(Map("GLYPHORA_ESCAPE_DELAY" -> "soon")) ==
        InputDecoder.DefaultEscapeTimeoutMillis
    )

  test("escapeDelay returns a FiniteDuration matching escapeDelayMillis and env defaults work"):
    assert(EnvironmentOverrides.escapeDelay(Map.empty) == InputDecoder.DefaultEscapeTimeoutMillis.millis)
    assert(EnvironmentOverrides.escapeDelay(Map("GLYPHORA_ESCAPE_DELAY" -> "200")) == 200.millis)
    assert(EnvironmentOverrides.escapeDelay(Map("GLYPHORA_ESCAPE_DELAY" -> "0")) == 1.millis)
    assert(EnvironmentOverrides.escapeDelay(Map("GLYPHORA_ESCAPE_DELAY" -> "99999")) == 2000.millis)
    assert(
      EnvironmentOverrides.escapeDelay(Map("GLYPHORA_ESCAPE_DELAY" -> "soon")) ==
        InputDecoder.DefaultEscapeTimeoutMillis.millis
    )
    assert(EnvironmentOverrides.escapeDelay() == EnvironmentOverrides.escapeDelayMillis().millis)
    assert(EnvironmentOverrides.mouseMode(MouseCaptureMode.Off) == MouseCaptureMode.Off)

  test("GLYPHORA_NO_CAPABILITY_PROBE is read from the given environment, trimmed, and only when non-empty"):
    assert(EnvironmentOverrides.skipsCapabilityProbe(Map("GLYPHORA_NO_CAPABILITY_PROBE" -> "1")))
    assert(!EnvironmentOverrides.skipsCapabilityProbe(Map("GLYPHORA_NO_CAPABILITY_PROBE" -> "  ")))
    assert(!EnvironmentOverrides.skipsCapabilityProbe(Map.empty))

  test("GLYPHORA_NO_CAPABILITY_PROBE in the injected environment writes no query at all"):
    val written = ArrayBuffer.empty[String]
    val queries = ReplyQueries(
      Object(),
      query => { val _ = written += query },
      EventPump(decoder(csi("?62;1;4c")*)),
      Map("GLYPHORA_NO_CAPABILITY_PROBE" -> "1"),
    )
    assert(queries.probeCapabilities(2.seconds) == TerminalCapabilities.unknown)
    assert(written.isEmpty)
