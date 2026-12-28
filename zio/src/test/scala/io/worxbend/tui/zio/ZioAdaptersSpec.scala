package io.worxbend.tui.zio

import io.worxbend.tui.dsl.*
import io.worxbend.tui.testsupport.Pilot
import org.scalatest.funsuite.AnyFunSuite
import zio.{Promise, Runtime, Schedule, Scope, Unsafe, ZIO, durationInt}
import zio.stream.{SubscriptionRef, ZStream}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

final class ZioAdaptersSpec extends AnyFunSuite:

  private def runZio[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }

  private def waitUntil(condition: => Boolean, timeoutMs: Long = 3000L, stepMs: Long = 10L): Unit =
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

  test("3-arg pipeStreamToSignal forwards typed failures to onError on the render thread"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal("init")
      val seenError        = AtomicReference(Option.empty[Throwable])
      val onRenderThread   = AtomicBoolean(false)
      val boom             = IllegalStateException("stream-boom")

      val stream = ZStream("one", "two") ++ ZStream.fail(boom)
      val fiber  = runZio(
        pipeStreamToSignal(
          stream,
          target,
          err => {
            onRenderThread.set(RenderThread.isRenderThread)
            seenError.set(Some(err))
          },
        ).forkDaemon
      )

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(target.peek == "two")
      assert(onRenderThread.get())
      assert(seenError.get().exists(_ eq boom))
    }

  test("pipeStreamSampled coalesces a high-frequency burst and flushes the final element on completion"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val count            = 50_000
      val stream           = ZStream.fromIterable(1 to count)

      val effect = pipeStreamSampled(stream, target, 25.millis)
      val fiber  = runZio(effect.forkDaemon)

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(target.peek == count)
    }

  test("pipeStreamSampled delivers far fewer updates than emitted elements under burst"):
    val rendered = AtomicInteger(0)
    val lastSeen = Signal(0)
    val total    = 50_000

    val app = new SimpleZioTuiApp:
      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        val burst = ZStream.fromIterable(1 to total)
        pipeStreamSampled[Any, Int](burst, lastSeen, 50.millis)

      def view(using ReactiveScope, Theme): Element =
        val current = lastSeen.get
        val _       = rendered.incrementAndGet()
        text(s"last:$current")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains(s"last:$total"))
      assert(rendered.get() < 50, s"expected heavy coalescing, but rendered ${rendered.get()} times for $total items")
    }

  test("pipeStreamSampled leaves target untouched for an empty stream"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal("keep")
      val fiber            = runZio(pipeStreamSampled(ZStream.empty, target, 20.millis).forkDaemon)
      runZio(fiber.join)
      RenderThread.drainPending(loop)
      assert(target.peek == "keep")
    }

  test("pipeStreamSampled rejects non-positive intervals"):
    withBridge { bridge => _ =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      assertThrows[IllegalArgumentException] {
        val _ = pipeStreamSampled(ZStream(1), target, 0.millis)
      }
      assertThrows[IllegalArgumentException] {
        val _ = pipeStreamSampled(ZStream(1), target, (-5).millis)
      }
    }

  test("pipeStreamDebounced coalesces rapid emissions and writes settled value"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val stream           = ZStream(1, 2, 3) ++ ZStream.fromZIO(ZIO.sleep(80.millis) *> ZIO.succeed(10))
      val fiber            = runZio(pipeStreamDebounced(stream, target, 30.millis).forkDaemon)
      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(target.peek == 10)
    }

  test("syncSubscriptionRefSampled pushes initial value and coalesces subsequent changes"):
    val ref = runZio(SubscriptionRef.make(0))
    val app = new SimpleZioTuiApp:
      val state = Signal(-1)

      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        syncSubscriptionRefSampled(ref, state, 30.millis)

      def view(using ReactiveScope, Theme): Element =
        text(s"ref:${state.get}")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains("ref:0"))
      runZio(ZIO.foreachDiscard(1 to 500)(n => ref.set(n)))
      waitUntil(pilot.screenText.contains("ref:500"))
    }

  test("useZStreamSampled updates view from a burst stream and flushes the final value"):
    val total = 10_000
    val app   = new SimpleZioTuiApp:
      def view(using ReactiveScope, Theme): Element =
        val value = useZStreamSampled(0, 20.millis, "burst")(
          ZStream.fromIterable(1 to total)
        )
        text(s"sampled:$value")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains(s"sampled:$total"))
    }

  test("StreamStatus helper methods report latestOption, isRunning, and errorOption"):
    val boom = IllegalStateException("boom")
    assert(StreamStatus.Idle.latestOption.isEmpty)
    assert(!StreamStatus.Idle.isRunning)
    assert(StreamStatus.Idle.errorOption.isEmpty)

    assert(StreamStatus.Running(None).isRunning)
    assert(StreamStatus.Running(None).latestOption.isEmpty)
    assert(StreamStatus.Running(Some(42)).latestOption.contains(42))
    assert(StreamStatus.Running(Some(42)).errorOption.isEmpty)

    assert(!StreamStatus.Completed(Some("done")).isRunning)
    assert(StreamStatus.Completed(Some("done")).latestOption.contains("done"))
    assert(StreamStatus.Completed(None).latestOption.isEmpty)
    assert(StreamStatus.Completed(Some("done")).errorOption.isEmpty)

    val failed = StreamStatus.Failed(boom, Some("last"))
    assert(!failed.isRunning)
    assert(failed.latestOption.contains("last"))
    assert(failed.errorOption.exists(_ eq boom))
    assert(StreamStatus.Failed(boom, None).latestOption.isEmpty)

  test("pipeStreamSampled retry overload retries transient failures and calls onError per failure"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val attempts         = AtomicInteger(0)
      val errors           = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
      val boom             = IllegalStateException("transient-sampled")

      val stream = ZStream.suspend {
        val n = attempts.incrementAndGet()
        if n < 3 then ZStream(n) ++ ZStream.fail(boom)
        else ZStream.fromIterable(1 to 200)
      }

      val fiber = runZio(
        pipeStreamSampled(
          stream,
          target,
          15.millis,
          Schedule.recurs(4),
          err => ZIO.succeed { val _ = errors.add(err) },
        ).forkDaemon
      )

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(attempts.get() == 3)
      assert(errors.size() == 2)
      assert(target.peek == 200)
    }

  test("pipeStreamSampled retry overload reports final error and completes when retries are exhausted"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val attempts         = AtomicInteger(0)
      val errors           = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
      val boom             = IllegalStateException("persistent-sampled")

      val stream = ZStream.suspend {
        val _ = attempts.incrementAndGet()
        ZStream.fail(boom)
      }

      val fiber = runZio(
        pipeStreamSampled(
          stream,
          target,
          15.millis,
          Schedule.recurs(2),
          err => ZIO.succeed { val _ = errors.add(err) },
        ).forkDaemon
      )

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(attempts.get() == 3)
      assert(errors.size() == 3)
      assert(target.peek == 0)
    }

  test("pipeStreamDebounced retry overload retries transient failures and delivers settled value"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val attempts         = AtomicInteger(0)
      val errors           = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
      val boom             = IllegalStateException("transient-debounced")

      val stream = ZStream.suspend {
        val n = attempts.incrementAndGet()
        if n == 1 then ZStream.fail(boom)
        else ZStream(1, 2) ++ ZStream.fromZIO(ZIO.sleep(60.millis) *> ZIO.succeed(99))
      }

      val fiber = runZio(
        pipeStreamDebounced(
          stream,
          target,
          20.millis,
          Schedule.recurs(2),
          err => ZIO.succeed { val _ = errors.add(err) },
        ).forkDaemon
      )

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(attempts.get() == 2)
      assert(errors.size() == 1)
      assert(target.peek == 99)
    }

  test("pipeStreamDebounced retry overload completes cleanly when retries are exhausted"):
    withBridge { bridge => loop =>
      given ZioBridge[Any] = bridge
      val target           = Signal(0)
      val attempts         = AtomicInteger(0)
      val errors           = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
      val boom             = IllegalStateException("persistent-debounced")

      val stream = ZStream.suspend {
        val _ = attempts.incrementAndGet()
        ZStream.fail(boom)
      }

      val fiber = runZio(
        pipeStreamDebounced(
          stream,
          target,
          15.millis,
          Schedule.recurs(1),
          err => ZIO.succeed { val _ = errors.add(err) },
        ).forkDaemon
      )

      waitUntil {
        RenderThread.drainPending(loop)
        runZio(fiber.poll).isDefined
      }
      runZio(fiber.join)
      assert(attempts.get() == 2)
      assert(errors.size() == 2)
      assert(target.peek == 0)
    }

  test("useZStreamStatus tracks Running -> Completed / Failed with latest value and interrupts stale fibers"):
    val started      = AtomicInteger(0)
    val finalizedIds = java.util.concurrent.ConcurrentLinkedQueue[Int]()
    val gate1        = runZio(Promise.make[Nothing, Unit])
    val gate2        = runZio(Promise.make[Nothing, Unit])
    val gate3        = runZio(Promise.make[Nothing, Unit])

    final class StatusApp extends SimpleZioTuiApp:
      val mode    = Signal(1)
      val mounted = Signal(true)

      def view(using ReactiveScope, Theme): Element =
        if !mounted.get then text("unmounted")
        else
          useZStreamStatus(mode.get) {
            val current = mode.peek
            started.incrementAndGet()
            current match
              case 1 =>
                ZStream.acquireReleaseWith(ZIO.unit)(_ => ZIO.succeed { val _ = finalizedIds.add(1) }).flatMap { _ =>
                  ZStream.fromZIO(gate1.await *> ZIO.succeed("late"))
                }
              case 2 =>
                ZStream("first") ++ ZStream.fromZIO(gate2.await *> ZIO.succeed("second"))
              case 3 =>
                ZStream("before-boom") ++ ZStream.fromZIO(gate3.await *> ZIO.fail(IllegalStateException("status-boom")))
              case 4 =>
                ZStream.empty
              case _ =>
                ZStream.acquireReleaseWith(ZIO.unit)(_ => ZIO.succeed { val _ = finalizedIds.add(current) }).flatMap {
                  _ => ZStream.never
                }
          } match
            case StreamStatus.Idle                   => text("status:idle")
            case StreamStatus.Running(None)          => text("status:running:none")
            case StreamStatus.Running(Some(value))   => text(s"status:running:$value")
            case StreamStatus.Completed(None)        => text("status:completed:none")
            case StreamStatus.Completed(Some(value)) => text(s"status:completed:$value")
            case StreamStatus.Failed(err, None)      => text(s"status:failed:${err.getMessage}:none")
            case StreamStatus.Failed(err, Some(v))   => text(s"status:failed:${err.getMessage}:$v")

    val app = new StatusApp
    Pilot.using(Size(60, 4))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle()
      assert(pilot.screenText.contains("status:running:none"))
      waitUntil(started.get() == 1)

      // deps change interrupts mode 1, resets to Running(None), emits Running("first"), then Completed("second")
      pilot.readOnRenderThread(app.mode.set(2))
      waitUntil(finalizedIds.contains(1))
      waitUntil(pilot.screenText.contains("status:running:first"))
      val _ = runZio(gate2.succeed(()))
      waitUntil(pilot.screenText.contains("status:completed:second"))

      // failure preserves last emitted value
      pilot.readOnRenderThread(app.mode.set(3))
      waitUntil(pilot.screenText.contains("status:running:before-boom"))
      val _ = runZio(gate3.succeed(()))
      waitUntil(pilot.screenText.contains("status:failed:status-boom:before-boom"))

      // empty stream completes with None
      pilot.readOnRenderThread(app.mode.set(4))
      waitUntil(pilot.screenText.contains("status:completed:none"))

      // unmount interrupts active fiber cleanly
      pilot.readOnRenderThread(app.mode.set(5))
      waitUntil(started.get() == 5)
      pilot.readOnRenderThread(app.mounted.set(false))
      waitUntil(finalizedIds.contains(5))
      waitUntil(pilot.screenText.contains("unmounted"))
    }
