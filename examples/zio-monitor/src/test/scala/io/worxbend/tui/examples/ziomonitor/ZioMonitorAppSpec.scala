package io.worxbend.tui.examples.ziomonitor

import io.worxbend.tui.core.Size
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.Pilot
import org.scalatest.funsuite.AnyFunSuite

final class ZioMonitorAppSpec extends AnyFunSuite:

  private def waitUntil(condition: => Boolean, timeoutMs: Long = 3000L, stepMs: Long = 10L): Unit =
    val deadline = System.currentTimeMillis() + timeoutMs
    while !condition && System.currentTimeMillis() < deadline do Thread.sleep(stepMs)
    assert(condition, s"condition was not met within ${timeoutMs}ms")

  test("renders live sampled telemetry, toggles pause, adjusts rate, resets, and quits cleanly"):
    val backend = HeadlessBackend(Size(80, 20))
    val app     = new ZioMonitorApp()
    Pilot.using(backend) { app.runWith(backend) } { pilot =>
      waitUntil(app.snapshot.peek.tick >= 1L && pilot.screenText.contains("Streaming"))
      pilot.waitForIdle()
      assert(pilot.a11yReport(app).isEmpty, pilot.a11yReport(app).mkString("\n"))
      assert(pilot.screenText.contains("zio-monitor"))

      pilot.press("+").waitForIdle()
      waitUntil(app.rateHz.peek == 70)
      pilot.press("-").waitForIdle()
      waitUntil(app.rateHz.peek == 60)

      pilot.press("p").waitForIdle()
      waitUntil(app.paused.peek && pilot.screenText.contains("Paused"))

      pilot.press("r").waitForIdle()
      waitUntil(app.snapshot.peek.tick == 0L)

      pilot.press("q")
      assert(pilot.awaitTermination())
    }
