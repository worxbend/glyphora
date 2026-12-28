package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Event, KeyCode, KeyEvent, KeyModifiers, Size}
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

import java.net.{StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import scala.concurrent.duration.DurationInt

final class DevToolsSinkSpec extends AnyFunSuite:

  private def withTempDir(body: Path => Unit): Unit =
    val dir = Files.createTempDirectory("glyphora-devtools-test-")
    try body(dir)
    finally
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach { p =>
        val _ = Files.deleteIfExists(p)
      }

  test("streams NDJSON telemetry to a real Unix domain socket client and escapes control chars"):
    withTempDir { dir =>
      val sockDir = dir.resolve("private")
      val sock    = sockDir.resolve("dt.sock")
      val opened  = DevToolsSink.open(sock, () => 42L)
      assert(opened.isRight, opened.toString)
      val sink    = opened.toOption.get
      try
        // Verify private POSIX permissions when supported.
        try
          val dirPerms  = PosixFilePermissions.toString(Files.getPosixFilePermissions(sockDir))
          val sockPerms = PosixFilePermissions.toString(Files.getPosixFilePermissions(sock))
          assert(dirPerms == "rwx------")
          assert(sockPerms == "rw-------")
        catch case _: UnsupportedOperationException => ()

        val client = SocketChannel.open(StandardProtocolFamily.UNIX)
        try
          assert(client.connect(UnixDomainSocketAddress.of(sock)))
          client.configureBlocking(false)
          Thread.sleep(40)

          sink.emitFrameTiming(FrameTiming(7L, 100L, 200L, 50L))
          sink.emitEvent(Event.Key(KeyEvent(KeyCode.Char('q'), KeyModifiers.None)))
          sink.emitFocus(Some("search\n\"field\"\u001b[2J"))
          sink.emitLog(LogLevel.Warning, "app\\ui", "line1\nline2\u0000\t\"ok\"")

          val collected = StringBuilder()
          val buf       = ByteBuffer.allocate(4096)
          val deadline  = System.nanoTime() + 2.seconds.toNanos
          while collected.count(_ == '\n') < 4 && System.nanoTime() < deadline do
            buf.clear()
            val n = client.read(buf)
            if n > 0 then
              buf.flip()
              collected.append(UTF_8.decode(buf).toString)
            else Thread.sleep(10)

          val lines = collected.result().split('\n').toSeq.filter(_.nonEmpty)
          assert(lines.size == 4, s"got lines: $lines")
          assert(lines(0).contains(""""type":"frame_timing"""") && lines(0).contains(""""frame":7"""))
          assert(lines(1).contains(""""type":"event"""") && lines(1).contains(""""kind":"key""""))
          assert(
            lines(2).contains(""""type":"focus"""") && lines(2).contains("""\u001b[2J""") && !lines(2).contains(
              "\u001b"
            )
          )
          assert(
            lines(3).contains(""""type":"log"""") && lines(3).contains("""app\\ui""") &&
              lines(3).contains("""line1\nline2\u0000\t\"ok\"""")
          )
        finally client.close()
      finally sink.close()
      assert(!Files.exists(sock))
    }

  test("drops oldest entries without blocking when no consumer is connected"):
    withTempDir { dir =>
      val sock = dir.resolve("unwatched.sock")
      val sink = DevToolsSink.open(sock).toOption.get
      try
        val total = DevToolsSink.MaxPending + 250
        var i     = 0
        while i < total do
          sink.emitFrameTiming(FrameTiming(i.toLong, 1L, 2L, 0L))
          i += 1
        assert(sink.droppedCount > 0L)
      finally sink.close()
    }

  test("rejects oversized messages without corrupting queue"):
    withTempDir { dir =>
      val sock = dir.resolve("oversize.sock")
      val sink = DevToolsSink.open(sock).toOption.get
      try
        sink.emitLog(LogLevel.Info, "src", "x".repeat(DevToolsSink.MaxMessageBytes + 100))
        assert(sink.droppedCount == 1L)
      finally sink.close()
    }

  test("refuses symlink socket paths and regular files"):
    withTempDir { dir =>
      val target = dir.resolve("target")
      Files.writeString(target, "keep")
      val link   = dir.resolve("link.sock")
      try
        val _ = Files.createSymbolicLink(link, target)
        assert(DevToolsSink.open(link).isLeft)
      catch case _: UnsupportedOperationException => ()
      assert(DevToolsSink.open(target).isLeft)
      assert(Files.readString(target) == "keep")
    }

  test("TerminalRunner wires RunnerConfig.devToolsSocket end-to-end"):
    withTempDir { dir =>
      val sock    = dir.resolve("runner.sock")
      val backend = HeadlessBackend(Size(20, 4))
      backend.postEvent(Event.Key(KeyEvent(KeyCode.Char('q'), KeyModifiers.None)))
      val runner  = TerminalRunner(backend, RunnerConfig.Default.withDevToolsSocket(sock))
      val result  = runner.run(
        _ => (),
        (ev, handle) =>
          ev match
            case Event.Key(KeyEvent(KeyCode.Char('q'), _)) =>
              handle.quit()
              EventOutcome.Ignored
            case _                                         => EventOutcome.Ignored,
        frame => frame.buffer.setString(0, 0, "ok", io.worxbend.tui.core.Style.Default),
      )
      assert(result == Right(()))
      assert(!Files.exists(sock))
    }
