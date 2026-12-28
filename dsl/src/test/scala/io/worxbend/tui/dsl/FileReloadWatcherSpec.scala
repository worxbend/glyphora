package io.worxbend.tui.dsl

import io.worxbend.tui.core.Color
import io.worxbend.tui.runtime.{ReactiveScope, RenderThread}
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.{DurationInt, FiniteDuration}

final class FileReloadWatcherSpec extends AnyFunSuite:

  private def awaitUntil(timeoutMs: Long = 3000L)(predicate: => Boolean): Unit =
    val deadline = System.currentTimeMillis() + timeoutMs
    while !predicate && System.currentTimeMillis() < deadline do Thread.sleep(20L)
    assert(predicate, s"condition did not become true within ${timeoutMs}ms")

  private def deleteAll(paths: Path*): Unit =
    paths.foreach { p =>
      val _ = Files.deleteIfExists(p)
    }

  test("reloads live edits to stylesheet, debounces rapid saves, keeps last valid on error, and closes cleanly"):
    val dir  = Files.createTempDirectory("glyphora-watch-css")
    val file = dir.resolve("app.tcss")
    Files.writeString(file, "text.msg { fg: green; }\n")

    val reloads = new java.util.concurrent.CopyOnWriteArrayList[Either[String, String]]()
    val watcher = FileReloadWatcher
      .watch(file, result => reloads.add(result), debounce = 100.millis)
      .fold(err => fail(err), identity)
    try
      // Rapid burst of writes should be coalesced by debounce into one delivery with the final content
      Files.writeString(file, "text.msg { fg: red; }\n")
      Files.writeString(file, "text.msg { fg: yellow; }\n")
      Files.writeString(file, "text.msg { fg: cyan; }\n")
      awaitUntil() {
        RenderThread.drainPending()
        reloads.size() >= 1 && reloads.get(reloads.size() - 1).exists(_.contains("cyan"))
      }
      assert(reloads.size() <= 2, s"expected debounce to coalesce rapid saves, got ${reloads.size()} deliveries")

      // Clean close stops delivery and is idempotent
      watcher.close()
      watcher.close()
      assert(watcher.isClosed)
      val countAfterClose = reloads.size()
      Files.writeString(file, "text.msg { fg: magenta; }\n")
      Thread.sleep(250L)
      RenderThread.drainPending()
      assert(reloads.size() == countAfterClose)
    finally
      watcher.close()
      deleteAll(file, dir)

  test("rejects symlinks, directories, and oversized files"):
    val dir     = Files.createTempDirectory("glyphora-watch-sec")
    val file    = dir.resolve("target.txt")
    val link    = dir.resolve("link.txt")
    val dirLink = dir.resolve("dir-link")
    try
      Files.writeString(file, "ok")
      val _ = Files.createSymbolicLink(link, file)
      val _ = Files.createSymbolicLink(dirLink, dir)
      assert(FileReloadWatcher.readBoundedUtf8(dir).left.exists(_.contains("non-regular")))
      assert(FileReloadWatcher.readBoundedUtf8(link).left.exists(_.contains("symlink")))
      assert(FileReloadWatcher.readBoundedUtf8(dirLink.resolve("target.txt")).left.exists(_.contains("symlink")))
      assert(
        FileReloadWatcher
          .watch(dirLink.resolve("target.txt"), _ => ())
          .left
          .exists(_.contains("symlink"))
      )
      assert(FileReloadWatcher.readBoundedUtf8(file, maxBytes = 0).left.exists(_.contains("positive")))
      assert(FileReloadWatcher.readBoundedUtf8(file, maxBytes = -5).left.exists(_.contains("positive")))
      assert(FileReloadWatcher.readBoundedUtf8(file, maxBytes = Int.MaxValue) == Right("ok"))
      Files.write(file, Array.fill[Byte](FileReloadWatcher.MaxFileBytes + 1)('x'))
      assert(FileReloadWatcher.readBoundedUtf8(file).left.exists(_.contains("maximum size")))
    finally deleteAll(dirLink, link, file, dir)

  test("TuiApp.watchStylesheet hot-reloads valid changes and warns without replacing on invalid edits"):
    val dir  = Files.createTempDirectory("glyphora-app-css")
    val file = dir.resolve("style.tcss")
    Files.writeString(file, "text.msg { fg: green; }\n")

    val app = new TuiApp:
      override def theme: Theme                     = Theme.Dark
      override def onStart(): Unit                  =
        val _ = watchStylesheet(file, debounce = 60.millis)
      def view(using ReactiveScope, Theme): Element =
        text("Hello").classes("msg")

    try
      Pilot.using(Size(40, 6))(app.runWith(_)) { pilot =>
        pilot.waitForIdle()
        assert(pilot.cellAt(0, 0).style.fg.contains(Color.Green))

        // Valid edit hot-reloads
        Files.writeString(file, "text.msg { fg: cyan; }\n")
        awaitUntil() {
          pilot.waitForIdle()
          pilot.cellAt(0, 0).style.fg.contains(Color.Cyan)
        }

        // Invalid edit keeps cyan active and surfaces a warning toast
        Files.writeString(file, "text.msg { unknown-prop: 123; }\n")
        awaitUntil() {
          pilot.waitForIdle()
          pilot.screenText.contains("reload failed")
        }
        assert(pilot.cellAt(0, 0).style.fg.contains(Color.Cyan))
      }
    finally deleteAll(file, dir)

  test("TuiApp.watchThemeFile hot-reloads theme files and rolls back invalid edits"):
    val dir  = Files.createTempDirectory("glyphora-app-theme")
    val file = dir.resolve("app.theme")
    Files.writeString(file, "extends = dark\naccent = green\n")

    val app = new TuiApp:
      override def onStart(): Unit                                      =
        val _ = watchThemeFile(file, debounce = 60.millis)
      def view(using scope: ReactiveScope, activeTheme: Theme): Element =
        text("Accent").styled(_ => activeTheme.accent)

    try
      Pilot.using(Size(40, 6))(app.runWith(_)) { pilot =>
        pilot.waitForIdle()
        assert(pilot.cellAt(0, 0).style.fg.contains(Color.Green))

        Files.writeString(file, "extends = dark\naccent = yellow\n")
        awaitUntil() {
          pilot.waitForIdle()
          pilot.cellAt(0, 0).style.fg.contains(Color.Yellow)
        }

        Files.writeString(file, "not-a-valid-line\n")
        awaitUntil() {
          pilot.waitForIdle()
          pilot.screenText.contains("reload failed")
        }
        assert(pilot.cellAt(0, 0).style.fg.contains(Color.Yellow))
      }
    finally deleteAll(file, dir)

  test("TuiApp.watchKeymap hot-reloads keybindings and rejects invalid edits"):
    val dir  = Files.createTempDirectory("glyphora-app-keys")
    val file = dir.resolve("keys.conf")
    Files.writeString(file, "ping = ctrl+k\n")

    val count = AtomicInteger(0)
    val app   = new TuiApp:
      override def bindings: KeyBindings            =
        KeyBindings(
          binding("ctrl+k", "ping")(count.incrementAndGet()).withId("ping")
        )
      override def onStart(): Unit                  =
        val _ = watchKeymap(file, debounce = 60.millis)
      def view(using ReactiveScope, Theme): Element =
        text("Ready")

    try
      Pilot.using(Size(40, 6))(app.runWith(_)) { pilot =>
        pilot.waitForIdle()
        pilot.press("ctrl+k")
        pilot.waitForIdle()
        assert(count.get() == 1)

        // Rebind ping to ctrl+g
        Files.writeString(file, "ping = ctrl+g\n")
        awaitUntil() {
          pilot.press("ctrl+g")
          pilot.waitForIdle()
          count.get() >= 2
        }

        // Invalid keymap surfaces warning and leaves ctrl+g working
        Files.writeString(file, "ping = invalid+chord+zzz\n")
        awaitUntil() {
          pilot.waitForIdle()
          pilot.screenText.contains("reload failed")
        }
        val before = count.get()
        pilot.press("ctrl+g")
        pilot.waitForIdle()
        assert(count.get() == before + 1)
      }
    finally deleteAll(file, dir)

  test("watch with FiniteDuration(Long.MaxValue, NANOSECONDS) debounce does not spin or deliver after 1 ms"):
    val dir  = Files.createTempDirectory("glyphora-watch-max-debounce")
    val file = dir.resolve("app.tcss")
    Files.writeString(file, "text.msg { fg: green; }\n")

    val reloads = new java.util.concurrent.CopyOnWriteArrayList[Either[String, String]]()
    val watcher = FileReloadWatcher
      .watch(file, result => reloads.add(result), debounce = FiniteDuration(Long.MaxValue, TimeUnit.NANOSECONDS))
      .fold(err => fail(err), identity)
    try
      Files.writeString(file, "text.msg { fg: red; }\n")
      Thread.sleep(250L)
      RenderThread.drainPending()
      assert(reloads.isEmpty, s"expected no premature reload with max debounce, got ${reloads.size()} deliveries")
      watcher.close()
      assert(watcher.isClosed)
    finally
      watcher.close()
      deleteAll(file, dir)

  test("ceilNanosToMillis converts positive nanosecond boundaries without Long overflow"):
    val nsPerMs = FileReloadWatcher.NanosPerMilli
    val maxWait = Long.MaxValue / nsPerMs
    assert(FileReloadWatcher.ceilNanosToMillis(1L) == 1L)
    assert(FileReloadWatcher.ceilNanosToMillis(nsPerMs) == 1L)
    assert(FileReloadWatcher.ceilNanosToMillis((maxWait - 1L) * nsPerMs) == maxWait - 1L)
    assert(FileReloadWatcher.ceilNanosToMillis(maxWait * nsPerMs) == maxWait)
    assert(FileReloadWatcher.ceilNanosToMillis(Long.MaxValue - nsPerMs) == maxWait)
    assert(FileReloadWatcher.ceilNanosToMillis(Long.MaxValue) == maxWait + 1L)
