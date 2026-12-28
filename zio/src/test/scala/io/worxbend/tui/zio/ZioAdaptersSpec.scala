package io.worxbend.tui.zio

import io.worxbend.tui.dsl.*
import io.worxbend.tui.testsupport.Pilot
import org.scalatest.funsuite.AnyFunSuite
import zio.{Promise, Runtime, Scope, Unsafe, ZIO, durationInt}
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

  test("useZStreamStatus transitions Loading -> Ready -> Failed and interrupts stale fibers"):
    val started      = AtomicInteger(0)
    val finalizedIds = java.util.concurrent.ConcurrentLinkedQueue[Int]()
    val gate1        = runZio(Promise.make[Nothing, Unit])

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
                ZStream("first", "second")
              case 3 =>
                ZStream.fail(IllegalStateException("status-boom"))
              case _ =>
                ZStream.acquireReleaseWith(ZIO.unit)(_ => ZIO.succeed { val _ = finalizedIds.add(current) }).flatMap {
                  _ => ZStream.never
                }
          } match
            case Loadable.Loading       => text("status:loading")
            case Loadable.Ready(value)  => text(s"status:ready:$value")
            case Loadable.Failed(error) => text(s"status:failed:${error.getMessage}")

    val app = new StatusApp
    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle()
      assert(pilot.screenText.contains("status:loading"))
      waitUntil(started.get() == 1)

      pilot.readOnRenderThread(app.mode.set(2))
      waitUntil(finalizedIds.contains(1))
      waitUntil(pilot.screenText.contains("status:ready:second"))

      pilot.readOnRenderThread(app.mode.set(3))
      waitUntil(pilot.screenText.contains("status:failed:status-boom"))

      pilot.readOnRenderThread(app.mode.set(4))
      waitUntil(started.get() == 4)
      pilot.readOnRenderThread(app.mounted.set(false))
      waitUntil(finalizedIds.contains(4))
      waitUntil(pilot.screenText.contains("unmounted"))
    }
