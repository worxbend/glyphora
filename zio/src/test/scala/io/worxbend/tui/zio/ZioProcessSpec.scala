package io.worxbend.tui.zio

import io.worxbend.tui.dsl.*
import io.worxbend.tui.testsupport.Pilot
import org.scalatest.funsuite.AnyFunSuite
import zio.{Duration, Runtime, Scope, Semaphore, Unsafe, ZIO, durationInt}

import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.jdk.OptionConverters.*

final class ZioProcessSpec extends AnyFunSuite:

  private def runZio[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }

  private def waitUntil(condition: => Boolean, timeoutMs: Long = 5000L, stepMs: Long = 10L): Unit =
    val deadline = System.currentTimeMillis() + timeoutMs
    while !condition && System.currentTimeMillis() < deadline do Thread.sleep(stepMs)
    assert(condition, s"condition was not met within ${timeoutMs}ms")

  private def withBridge[A](body: ZioBridge[Any] => RenderThread.RenderLoop => A): A =
    val scope  = runZio(Scope.make)
    val loop   = RenderThread.register(Thread.currentThread())
    val bridge = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    try body(bridge)(loop)
    finally
      bridge.close()
      RenderThread.unregister()

  private def drainUntil(loop: RenderThread.RenderLoop, timeoutMs: Long)(condition: => Boolean): Unit =
    val deadline = System.currentTimeMillis() + timeoutMs
    while !condition && System.currentTimeMillis() < deadline do
      RenderThread.drainPending(loop)
      if !condition then Thread.sleep(5L)
    RenderThread.drainPending(loop)
    assert(condition, s"condition was not met within ${timeoutMs}ms")

  private def emulatorRow(emu: TerminalEmulator, row: Int): String =
    (0 until emu.width).map(col => emu.cellAt(col, row).symbol).mkString.trim

  private def runScopedAndDrain(
      loop: RenderThread.RenderLoop,
      effect: ZIO[Scope, Throwable, Unit],
      timeoutMs: Long = 5000L,
  ): Unit =
    val fiber = runZio(ZIO.scoped(effect).forkDaemon)
    drainUntil(loop, timeoutMs)(runZio(fiber.poll).isDefined)
    runZio(fiber.join)

  test("validates config boundaries before spawning any process"):
    withBridge { bridge => _ =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 6)
      val invalidConfigs   = Seq(
        ZioProcessConfig(command = Seq.empty),
        ZioProcessConfig(command = Seq("")),
        ZioProcessConfig(command = Seq("echo", "bad\u0000arg")),
        ZioProcessConfig(command = Seq("echo", "ok"), chunkSize = 0),
        ZioProcessConfig(command = Seq("echo", "ok"), chunkSize = -16),
        ZioProcessConfig(command = Seq("echo", "ok"), chunkSize = 1024 * 1024 + 1),
        ZioProcessConfig(command = Seq("echo", "ok"), flushInterval = 0.millis),
        ZioProcessConfig(command = Seq("echo", "ok"), flushInterval = (-10).millis),
        ZioProcessConfig(command = Seq("echo", "ok"), flushInterval = Duration.Infinity),
        ZioProcessConfig(command = Seq("echo", "ok"), flushInterval = 61.seconds),
        ZioProcessConfig(command = Seq("echo", "ok"), shutdownGrace = (-1).millis),
        ZioProcessConfig(command = Seq("echo", "ok"), shutdownGrace = Duration.Infinity),
        ZioProcessConfig(command = Seq("echo", "ok"), shutdownGrace = 6.minutes),
        ZioProcessConfig(command = Seq("echo", "ok"), inputQueueCapacity = 0),
        ZioProcessConfig(command = Seq("echo", "ok"), inputQueueCapacity = 65_537),
        ZioProcessConfig(command = Seq("echo", "ok"), maxPendingChars = 0),
        ZioProcessConfig(command = Seq("echo", "ok"), maxPendingChars = 16 * 1024 * 1024 + 1),
      )
      invalidConfigs.foreach { cfg =>
        val exit = runZio(ZIO.scoped(spawn(cfg, emu)).exit)
        assert(exit.isFailure, s"expected failure for $cfg")
        val err  = exit.causeOption.flatMap(_.failureOption)
        assert(
          err.exists {
            case _: IllegalArgumentException => true
            case _                           => false
          },
          s"expected IllegalArgumentException for $cfg, got $exit",
        )
      }
    }

  test("passes explicit argv without shell interpolation"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(60, 4)
      val literal          = "$(echo PWNED); touch /tmp/should-not-exist"
      val config           = ZioProcessConfig(command = Seq("/usr/bin/env", "printf", "%s", literal))
      val exitCode         = AtomicInteger(-1)

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, emu)
          code <- proc.awaitExit
          _    <- ZIO.succeed(exitCode.set(code))
        yield (),
      )

      assert(exitCode.get() == 0)
      assert(emulatorRow(emu, 0) == literal)
    }

  test("preserves ANSI SGR styling and decodes split multi-byte UTF-8 and malformed bytes cleanly"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 6)
      // chunkSize = 1 forces every byte of 3-byte '€', 4-byte '😀', and invalid 0xFF through separate read calls.
      val script           = """printf '\033[31;1mhi\033[0m \342\202\254 \360\237\230\200 \377!'"""
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", script),
        chunkSize = 1,
        flushInterval = 15.millis,
      )
      val statusSeen       = AtomicReference[ProcessStatus](ProcessStatus.Running)

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, emu)
          code <- proc.awaitExit
          st   <- proc.status
          _    <- ZIO.succeed(statusSeen.set(st))
          _    <- ZIO.succeed(assert(code == 0))
        yield (),
      )

      assert(statusSeen.get() == ProcessStatus.Exited(0))
      val cellH = emu.cellAt(0, 0)
      assert(cellH.symbol == "h")
      assert(cellH.style.fg.contains(Color.Red))
      assert(cellH.style.modifiers.hasAny(Modifiers.Bold))
      val line  = emulatorRow(emu, 0)
      // '😀' occupies 2 terminal columns, so its trailing continuation cell renders as a space in emulatorRow.
      assert(line == "hi € 😀  \uFFFD!", s"unexpected decoded line: $line")
    }

  test("supports interactive stdin round-trip via bounded send and sendInput"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 6)
      val config           = ZioProcessConfig(
        command =
          Seq("/bin/sh", "-c", "IFS= read -r a; printf 'A:%s\\n' \"$a\"; IFS= read -r b; printf 'B:%s\\n' \"$b\""),
        flushInterval = 10.millis,
      )

      runScopedAndDrain(
        loop,
        for
          proc  <- ZioProcess.spawn(config, emu)
          sent1 <- proc.send("hello €\n")
          _     <- ZIO.succeed(assert(sent1))
          sent2 <- proc.sendInput("raw-bytes\n".getBytes(StandardCharsets.UTF_8))
          _     <- ZIO.succeed(assert(sent2))
          code  <- proc.awaitExit
          _     <- ZIO.succeed(assert(code == 0))
        yield (),
      )

      assert(emulatorRow(emu, 0) == "A:hello €")
      assert(emulatorRow(emu, 1) == "B:raw-bytes")
    }

  test("drains large stderr output without deadlock when redirectErrorStream is false"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(100, 10, maxScrollback = 5000)
      // Emit >128KB to stderr (larger than the default 64KB Linux pipe buffer) plus a stdout marker.
      val script           =
        """i=0; while [ "$i" -lt 2000 ]; do printf 'err-line-%04d-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\n' "$i" >&2; i=$((i+1)); done; printf 'STDOUT_OK\n'"""
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", script),
        redirectErrorStream = false,
        chunkSize = 1024,
        flushInterval = 15.millis,
      )

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, emu)
          code <- proc.awaitExit
          _    <- ZIO.succeed(assert(code == 0))
        yield (),
        timeoutMs = 10000L,
      )

      val area    = Rect(0, 0, emu.width, emu.height)
      val buf     = Buffer(area)
      val offsets = (0 to emu.scrollbackSize by emu.height).toSeq :+ emu.scrollbackSize
      val fullLog = offsets
        .map { off =>
          buf.reset()
          emu.renderTo(area, buf, scrollOffset = off, showCursor = false)
          (0 until emu.height).map(r => (0 until emu.width).map(c => buf.get(c, r).symbol).mkString.trim).mkString("\n")
        }
        .mkString("\n")
      assert(fullLog.contains("STDOUT_OK"), "expected STDOUT_OK in drained output")
      assert(fullLog.contains("err-line-0000"), "expected start of stderr stream in drained output")
      assert(fullLog.contains("err-line-1999"), "expected end of stderr stream in drained output")
    }

  test("coalesces burst output by flushInterval and performs final flush before awaitExit completes"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val feedCount        = AtomicInteger(0)
      val emu              = TerminalEmulator(80, 4)
      val state            = TerminalViewState(emu)
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", "i=0; while [ \"$i\" -lt 200 ]; do printf 'X'; i=$((i+1)); done; printf 'END'"),
        chunkSize = 4,
        flushInterval = 250.millis,
      )
      val seenOnExit       = AtomicReference("")

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, state)
          _    <- proc.awaitExit
          _    <- ZIO.succeed {
            val text = (0 until emu.height).map(row => emulatorRow(emu, row)).mkString
            seenOnExit.set(text)
          }
        yield (),
      )

      assert(seenOnExit.get().contains("X" * 80))
      assert(seenOnExit.get().contains("END"))
      // Also verify coalescing directly against feed count on a burst with a long flush interval.
      val burstEmu       = TerminalEmulator(120, 4)
      val burstConfig    = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", "i=0; while [ \"$i\" -lt 100 ]; do printf 'Z'; i=$((i+1)); done"),
        chunkSize = 2,
        flushInterval = 500.millis,
      )
      val versionsBefore = burstEmu.version
      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(burstConfig, burstEmu)
          _    <- proc.awaitExit
        yield (),
      )
      val feedCalls      = burstEmu.version - versionsBefore
      feedCount.set(feedCalls.toInt)
      assert(feedCount.get() <= 5, s"expected heavy coalescing for 50+ chunks, got ${feedCount.get()} feeds")
      assert(emulatorRow(burstEmu, 0) == "Z" * 100)
    }

  test("Scope teardown kills sleeping child process with no leak and terminate is idempotent"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val capturedPid      = AtomicInteger(-1)
      val statusAfter      = AtomicReference[ProcessStatus](ProcessStatus.Running)
      val exitCodes        = AtomicReference((0, 0))
      val config           = ZioProcessConfig(
        command = Seq("/bin/sleep", "60"),
        shutdownGrace = 200.millis,
      )

      runScopedAndDrain(
        loop,
        for
          proc  <- ZioProcess.spawn(config, emu)
          _     <- ZIO.succeed(capturedPid.set(proc.pid.toInt))
          st0   <- proc.status
          _     <- ZIO.succeed(assert(st0 == ProcessStatus.Running))
          code1 <- proc.terminate
          code2 <- proc.terminate
          st1   <- proc.status
          _     <- ZIO.succeed {
            exitCodes.set((code1, code2))
            statusAfter.set(st1)
          }
        yield (),
      )

      assert(exitCodes.get()._1 == exitCodes.get()._2)
      statusAfter.get() match
        case ProcessStatus.Terminated(_) => ()
        case other                       => fail(s"expected Terminated status, got $other")
      val alive = ProcessHandle.of(capturedPid.get().toLong).toScala.exists(_.isAlive)
      assert(!alive, s"process ${capturedPid.get()} is still alive after Scope exit")
    }

  test("Scope teardown kills child even when exiting scope without calling terminate"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val pidRef           = AtomicReference(0L)
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", "trap '' TERM; sleep 5"),
        shutdownGrace = 100.millis,
      )

      runScopedAndDrain(
        loop,
        ZioProcess.spawn(config, emu).flatMap { proc =>
          ZIO.succeed(pidRef.set(proc.pid)) *> ZIO.sleep(30.millis)
        },
        timeoutMs = 5000L,
      )

      val alive = ProcessHandle.of(pidRef.get()).toScala.exists(_.isAlive)
      assert(!alive, s"SIGTERM-trapping process ${pidRef.get()} survived Scope teardown")
    }

  test("send and sendInput are bounded and non-blocking when queue fills or stdin closes"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val config           = ZioProcessConfig(
        command = Seq("/bin/sleep", "60"),
        inputQueueCapacity = 2,
        shutdownGrace = 100.millis,
      )
      val payload          = Array.fill[Byte](64 * 1024)('a'.toByte)
      val rejectedWhenFull = AtomicReference(false)
      val rejectedClosed   = AtomicReference(false)

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, emu)
          // Fill OS pipe buffer + bounded queue without ever blocking the caller fiber.
          _    <- ZIO.iterate(0)(_ < 64) { i =>
            proc.sendInput(payload).map { accepted =>
              if !accepted then rejectedWhenFull.set(true)
              if !accepted then 64 else i + 1
            }
          }
          _    <- proc.terminate
          sent <- proc.send("after-terminate")
          _    <- ZIO.succeed(rejectedClosed.set(!sent))
        yield (),
      )

      assert(rejectedWhenFull.get(), "expected bounded sendInput to return false when queue saturated")
      assert(rejectedClosed.get(), "expected send to return false after terminate closed stdin")
    }

  test("terminate on an already exited process preserves Exited status"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val config           = ZioProcessConfig(command = Seq("/usr/bin/env", "true"))
      val statusRef        = AtomicReference[ProcessStatus](ProcessStatus.Running)

      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawn(config, emu)
          code <- proc.awaitExit
          t    <- proc.terminate
          st   <- proc.status
          _    <- ZIO.succeed {
            assert(code == 0 && t == 0)
            statusRef.set(st)
          }
        yield (),
      )

      assert(statusRef.get() == ProcessStatus.Exited(0))
    }

  test("integrates with Pilot, SimpleZioTuiApp, and terminalView end to end"):
    val emu        = TerminalEmulator(40, 6)
    val viewSt     = TerminalViewState(emu)
    val procRef    = AtomicReference(Option.empty[ZioProcess])
    val pidRef     = AtomicReference(0L)
    val procConfig = ZioProcessConfig(
      command =
        Seq("/bin/sh", "-c", "printf 'READY\\n'; while IFS= read -r line; do printf 'ECHO:%s\\n' \"$line\"; done"),
      flushInterval = 15.millis,
    )

    val app = new SimpleZioTuiApp:
      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        ZioProcess
          .spawn(procConfig, viewSt)
          .tap { proc =>
            ZIO.succeed {
              pidRef.set(proc.pid)
              procRef.set(Some(proc))
            }
          }
          .unit

      def view(using ReactiveScope, Theme): Element =
        terminalView(
          viewSt,
          onInput = text =>
            procRef.get().foreach { proc =>
              val _ = forkZio(proc.send(text.replace('\r', '\n')))
            },
        )

    Pilot.using(Size(40, 6))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains("READY"))
      pilot.press("h").press("i").pressKey(KeyCode.Enter)
      waitUntil(pilot.screenText.contains("ECHO:hi"))
    }

    waitUntil(!ProcessHandle.of(pidRef.get()).toScala.exists(_.isAlive))

  test("OutputCoalescer enforces backpressure bound, O(1) requeue ordering, exact-once ack, and close unblock"):
    val coalescer = new OutputCoalescer(maxPendingChars = 4)
    coalescer.append("😀") // 2 UTF-16 code units
    coalescer.append("ab")

    val appended = AtomicBoolean(false)
    val started  = CountDownLatch(1)
    val writer   = new Thread(() =>
      started.countDown()
      coalescer.append("cd")
      appended.set(true)
    )
    writer.setDaemon(true)
    writer.start()
    started.await()
    Thread.sleep(40L)
    assert(!appended.get(), "append should block when pendingChars reaches maxPendingChars")

    val batch1 = coalescer.drain().getOrElse(fail("expected first batch"))
    assert(batch1.text == "😀ab")
    // Still blocked while batch1 is in flight (pendingChars + inFlightChars == maxPendingChars).
    Thread.sleep(40L)
    assert(!appended.get(), "append should remain blocked while drained batch is in flight")

    // Requeue restores batch1 at the front without losing order; double-requeue / ack after requeue are no-ops.
    coalescer.requeueFront(batch1)
    coalescer.requeueFront(batch1)
    coalescer.ack(batch1)
    val batch2 = coalescer.drain().getOrElse(fail("expected requeued batch"))
    assert(batch2.text == "😀ab")
    coalescer.ack(batch2)
    waitUntil(appended.get(), timeoutMs = 2000L)
    writer.join(2000L)

    val batch3 = coalescer.drain().getOrElse(fail("expected unblocked batch"))
    assert(batch3.text == "cd")
    coalescer.ack(batch3)

    // Oversized chunk slices cleanly without splitting a surrogate pair.
    val small  = new OutputCoalescer(maxPendingChars = 3)
    val out    = new StringBuilder()
    val stop   = AtomicBoolean(false)
    val reader = new Thread(() =>
      while !stop.get() do
        small.drain().foreach { b =>
          out.synchronized { val _ = out.append(b.text) }
          assert(b.text.length <= 3, s"chunk exceeded bound: ${b.text.length}")
          if b.text.nonEmpty then assert(!Character.isHighSurrogate(b.text.last), s"split surrogate pair: ${b.text}")
          small.ack(b)
        }
        Thread.sleep(2L)
    )
    reader.setDaemon(true)
    reader.start()
    try
      small.append("a😀b😀c")
      waitUntil(out.synchronized(out.toString()) == "a😀b😀c", timeoutMs = 2000L)
    finally
      stop.set(true)
      small.close()
      reader.join(2000L)

    // close() unblocks a thread parked in append().
    val capped  = new OutputCoalescer(maxPendingChars = 2)
    capped.append("xy")
    val exited  = CountDownLatch(1)
    val blocked = new Thread(() =>
      capped.append("z")
      exited.countDown()
    )
    blocked.setDaemon(true)
    blocked.start()
    Thread.sleep(30L)
    assert(exited.getCount == 1L)
    capped.close()
    assert(exited.await(2L, java.util.concurrent.TimeUnit.SECONDS), "close() must unblock append()")

  test("OutputCoalescer.appendStream keeps lines atomic across streams and flushes on finish or idle"):
    val coalescer = new OutputCoalescer(maxPendingChars = 256, idleFlushNanos = 50_000_000L)
    coalescer.appendStream(OutputCoalescer.StreamKind.Stderr, "err-line-199")
    coalescer.appendStream(OutputCoalescer.StreamKind.Stdout, "STDOUT_OK\n")
    coalescer.appendStream(OutputCoalescer.StreamKind.Stderr, "9-xxxx\n")

    val batch1 = coalescer.drain(System.nanoTime()).getOrElse(fail("expected atomic lines"))
    assert(batch1.text == "STDOUT_OK\nerr-line-1999-xxxx\n")
    coalescer.ack(batch1)

    // Partial fragment stays buffered until idle deadline elapses.
    val t0        = System.nanoTime()
    coalescer.appendStream(OutputCoalescer.StreamKind.Stdout, "prompt> ")
    assert(coalescer.drain(t0 + 10_000_000L).isEmpty)
    val idleBatch = coalescer.drain(t0 + 100_000_000L).getOrElse(fail("expected idle partial flush"))
    assert(idleBatch.text == "prompt> ")
    coalescer.ack(idleBatch)

    // finishStream flushes trailing un-newlined data immediately without touching the other stream.
    coalescer.appendStream(OutputCoalescer.StreamKind.Stderr, "tail")
    coalescer.appendStream(OutputCoalescer.StreamKind.Stdout, "still-open")
    coalescer.finishStream(OutputCoalescer.StreamKind.Stderr)
    val finBatch = coalescer.drain(System.nanoTime()).getOrElse(fail("expected finishStream flush"))
    assert(finBatch.text == "tail")
    coalescer.ack(finBatch)
    coalescer.finishStream(OutputCoalescer.StreamKind.Stdout)
    val outFin   = coalescer.drain(System.nanoTime()).getOrElse(fail("expected stdout finishStream flush"))
    assert(outFin.text == "still-open")
    coalescer.ack(outFin)

    // Oversized un-newlined partial flushes into pending instead of deadlocking when maxPendingChars is reached.
    val tight      = new OutputCoalescer(maxPendingChars = 8, idleFlushNanos = Long.MaxValue / 2L)
    tight.appendStream(OutputCoalescer.StreamKind.Stderr, "12345678")
    val writerDone = CountDownLatch(1)
    val writer     = new Thread(() =>
      tight.appendStream(OutputCoalescer.StreamKind.Stdout, "AB")
      tight.appendStream(OutputCoalescer.StreamKind.Stderr, "90")
      tight.finishStream(OutputCoalescer.StreamKind.Stdout)
      tight.finishStream(OutputCoalescer.StreamKind.Stderr)
      writerDone.countDown()
    )
    writer.setDaemon(true)
    val collected  = new StringBuilder()
    val stop       = AtomicBoolean(false)
    val consumer   = new Thread(() =>
      while !stop.get() do
        tight.drain(0L).foreach { b =>
          collected.synchronized { val _ = collected.append(b.text) }
          tight.ack(b)
        }
        Thread.sleep(2L)
    )
    consumer.setDaemon(true)
    consumer.start()
    writer.start()
    try
      assert(writerDone.await(2L, java.util.concurrent.TimeUnit.SECONDS), "saturation must not deadlock")
      waitUntil(collected.synchronized(collected.toString()).length == 12, timeoutMs = 2000L)
    finally
      stop.set(true)
      tight.close()
      consumer.join(2000L)
      writer.join(2000L)

  test("makeFlushOnce never duplicates output when interrupted concurrently with render-thread delivery"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val coalescer        = new OutputCoalescer(maxPendingChars = 64)
      val flushLock        = runZio(Semaphore.make(1))
      val seen             = new StringBuilder()
      val flushOnce        =
        ZioProcess.makeFlushOnce(coalescer, flushLock, chunk => seen.synchronized { val _ = seen.append(chunk) })

      (0 until 40).foreach { i =>
        val token = s"M$i|"
        coalescer.append(token)
        val fiber = runZio(flushOnce.forkDaemon)
        RenderThread.drainPending(loop)
        runZio(fiber.interrupt)
        RenderThread.drainPending(loop)
        runZio(flushOnce)
        RenderThread.drainPending(loop)
      }

      val expected = (0 until 40).map(i => s"M$i|").mkString
      val actual   = seen.synchronized(seen.toString())
      assert(actual == expected, s"expected exact delivery without duplication or loss, got: $actual")
    }

  test("flushOnce defects from target or queue saturation do not deadlock awaitExit or kill tickerFiber"):
    val reported = AtomicInteger(0)
    val scope    = runZio(Scope.make)
    val loop     = RenderThread.register(Thread.currentThread())
    val bridge   = new ZioBridge[Any](
      loop,
      Runtime.default,
      zio.ZEnvironment.empty,
      scope,
      _ => { val _ = reported.incrementAndGet() },
    )
    try
      given ZioBridge[Any] = bridge
      val attempts         = AtomicInteger(0)
      val received         = new StringBuilder()
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", "printf 'FIRST\\n'; sleep 0.08; printf 'SECOND\\n'"),
        flushInterval = 15.millis,
      )

      val exitCode = AtomicInteger(-1)
      runScopedAndDrain(
        loop,
        for
          proc <- ZioProcess.spawnWith(
            config,
            batch =>
              if attempts.incrementAndGet() == 1 then throw new IllegalStateException("boom")
              else received.synchronized { val _ = received.append(batch) },
          )
          code <- proc.awaitExit
          _    <- ZIO.succeed(exitCode.set(code))
        yield (),
        timeoutMs = 5000L,
      )

      assert(exitCode.get() == 0)
      assert(reported.get() >= 1, "expected defect to be reported via bridge onCause")
      assert(
        received.synchronized(received.toString()).contains("SECOND"),
        "tickerFiber should stay alive after defect",
      )

      // Transient render-queue saturation (RejectedExecutionException) must requeue and recover without deadlock.
      val satReceived = new StringBuilder()
      val satConfig   = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", "printf 'RECOVER_OK\\n'"),
        flushInterval = 15.millis,
      )
      val satFiber    = runZio(
        ZIO.scoped {
          for
            proc <- ZioProcess.spawnWith(
              satConfig,
              chunk => satReceived.synchronized { val _ = satReceived.append(chunk) },
            )
            // Fill OwnedQueueLimit (1024) from a background thread while flush tries to enqueue.
            _    <- ZIO.attemptBlocking {
              try (0 until 1024).foreach(_ => { val _ = loop.execute(()) })
              catch case _: java.util.concurrent.RejectedExecutionException => ()
            }
            _    <- ZIO.sleep(40.millis)
            _    <- ZIO.succeed(RenderThread.drainPending(loop))
            code <- proc.awaitExit
          yield code
        }.forkDaemon
      )
      drainUntil(loop, 5000L)(runZio(satFiber.poll).isDefined)
      assert(runZio(satFiber.join) == 0)
      assert(satReceived.synchronized(satReceived.toString()).contains("RECOVER_OK"))
    finally
      bridge.close()
      RenderThread.unregister()

  test("orphaned grandchild holding stdin full or stdout open cannot hang awaitExit, terminate, or Scope exit"):
    // Case 1: grandchild inherits stdin, parent exits without reading, stdin pipe is full.
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val pidFile          = java.nio.file.Files.createTempFile("glyphora-stdin-gc", ".pid")
      val config           = ZioProcessConfig(
        command = Seq("/bin/sh", "-c", s"sleep 30 >/dev/null 2>&1 & echo $$! > '${pidFile.toAbsolutePath}'; exit 0"),
        inputQueueCapacity = 4,
        shutdownGrace = 100.millis,
      )
      val payload          = Array.fill[Byte](64 * 1024)('x'.toByte)

      try
        runScopedAndDrain(
          loop,
          for
            proc <- ZioProcess.spawn(config, emu)
            _    <- ZIO.iterate(0)(_ < 8)(i => proc.sendInput(payload).as(i + 1))
            code <- proc.awaitExit
            _    <- ZIO.succeed(assert(code == 0))
          yield (),
          timeoutMs = 5000L,
        )
      finally
        try
          val pidText = java.nio.file.Files.readString(pidFile).trim
          if pidText.nonEmpty then ProcessHandle.of(pidText.toLong).toScala.foreach(_.destroyForcibly())
        catch case _: Throwable => ()
        val _ = java.nio.file.Files.deleteIfExists(pidFile)
    }

    // Case 2: parent exits naturally while grandchild keeps stdout open; terminate / Scope exit must unblock.
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val emu              = TerminalEmulator(40, 4)
      val pidFile          = java.nio.file.Files.createTempFile("glyphora-stdout-gc", ".pid")
      val config           = ZioProcessConfig(
        command = Seq(
          "/bin/sh",
          "-c",
          s"printf 'PARENT_DONE\\n'; sleep 30 </dev/null & echo $$! > '${pidFile.toAbsolutePath}'; exit 0",
        ),
        shutdownGrace = 100.millis,
      )

      try
        runScopedAndDrain(
          loop,
          for
            proc <- ZioProcess.spawn(config, emu)
            _    <- ZIO.sleep(150.millis)
            code <- proc.terminate
            _    <- ZIO.succeed(assert(code == 0))
          yield (),
          timeoutMs = 5000L,
        )
      finally
        try
          val pidText = java.nio.file.Files.readString(pidFile).trim
          if pidText.nonEmpty then ProcessHandle.of(pidText.toLong).toScala.foreach(_.destroyForcibly())
        catch case _: Throwable => ()
        val _ = java.nio.file.Files.deleteIfExists(pidFile)
    }
