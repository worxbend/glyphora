package io.worxbend.tui.zio

import io.worxbend.tui.dsl.*
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.testsupport.Pilot
import org.scalatest.funsuite.AnyFunSuite
import zio.{Cause, Promise, Runtime, Scope, UIO, Unsafe, ZIO, ZLayer, durationInt}
import zio.stream.{SubscriptionRef, ZStream}

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

final class ZioTuiSpec extends AnyFunSuite:

  private def runZio[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }

  private def waitUntil(condition: => Boolean, timeoutMs: Long = 3000L, stepMs: Long = 10L): Unit =
    val deadline = System.currentTimeMillis() + timeoutMs
    while !condition && System.currentTimeMillis() < deadline do Thread.sleep(stepMs)
    assert(condition, s"condition was not met within ${timeoutMs}ms")

  test("SimpleZioTuiApp updates signals safely via setZio, updateZio, and getZio"):
    val seen = AtomicInteger(-1)
    val app  = new SimpleZioTuiApp:
      private val count = Signal(0)

      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        for
          _   <- count.setZio(10)
          _   <- count.updateZio(_ + 5)
          cur <- count.getZio
          _   <- ZIO.succeed(seen.set(cur))
        yield ()

      override def bindings: KeyBindings = KeyBindings(
        bindingZio("+", "inc")(count.updateZio(_ + 1)),
        binding("q", "quit")(quit()),
      )

      def view(using ReactiveScope, Theme): Element =
        column(
          text(s"count=${count.get}"),
          buttonZio("bump")(count.updateZio(_ + 10)).key("bump"),
        )

    Pilot.using(Size(40, 6))(backend => app.runWith(backend)) { pilot =>
      waitUntil(seen.get() == 15)
      pilot.waitForIdle()
      assert(pilot.screenText.contains("count=15"))
      pilot.press("+")
      waitUntil(pilot.screenText.contains("count=16"))
      pilot.press("enter") // focused button "bump"
      waitUntil(pilot.screenText.contains("count=26"))
    }

  test("ZioTuiApp[R] injects a custom ZLayer service and runs onStopZio before closing layer scope"):
    trait GreetingService:
      def greet(name: String): UIO[String]

    val layerReleased = AtomicBoolean(false)
    val stoppedWith   = AtomicReference("")

    final class GreetingApp extends ZioTuiApp[GreetingService]:
      private val greeting = Signal("...")

      override def layer: ZLayer[Any, Throwable, GreetingService] =
        ZLayer.scoped {
          ZIO.addFinalizer(ZIO.succeed(layerReleased.set(true))) *>
            ZIO.succeed(new GreetingService:
              def greet(name: String): UIO[String] = ZIO.succeed(s"Hello, $name!"))
        }

      override def onStartZio: ZIO[GreetingService & Scope, Throwable, Unit] =
        for
          msg <- ZIO.serviceWithZIO[GreetingService](_.greet("glyphora"))
          _   <- greeting.setZio(msg)
        yield ()

      override def onStopZio: ZIO[GreetingService, Nothing, Unit] =
        ZIO.serviceWithZIO[GreetingService](_.greet("bye")).tap(m => ZIO.succeed(stoppedWith.set(m))).unit

      def view(using ReactiveScope, Theme): Element =
        text(greeting.get)

    Pilot.using(Size(40, 4))(backend => GreetingApp().runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains("Hello, glyphora!"))
    }

    assert(stoppedWith.get() == "Hello, bye!")
    waitUntil(layerReleased.get())

  test("ZioTuiApp handles layer build failure via onUnhandledCause and exits cleanly"):
    val captured = AtomicReference(Option.empty[Cause[Throwable]])
    val app      = new ZioTuiApp[String]:
      override def layer: ZLayer[Any, Throwable, String] =
        ZLayer.fail(IllegalStateException("boom layer"))

      override def onUnhandledCause(cause: Cause[Throwable]): Unit =
        captured.set(Some(cause))

      def view(using ReactiveScope, Theme): Element =
        text("should never render")

    val backend = HeadlessBackend(Size(30, 4))
    val result  = app.runWith(backend)
    assert(result.isRight)
    assert(captured.get().exists(_.squash.getMessage == "boom layer"))

  test("useZioTask transitions Loading -> Ready/Failed and interrupts stale fibers on deps change and unmount"):
    val started      = AtomicInteger(0)
    val finalizedIds = java.util.concurrent.ConcurrentLinkedQueue[Int]()
    val gate1        = runZio(Promise.make[Nothing, Unit])

    final class ZioTaskTestApp extends SimpleZioTuiApp:
      val id      = Signal(1)
      val mounted = Signal(true)

      def view(using ReactiveScope, Theme): Element =
        if !mounted.get then text("unmounted")
        else
          useZioTask(id.get) {
            val current = id.peek
            started.incrementAndGet()
            current match
              case 1 =>
                ZIO.scoped {
                  ZIO.addFinalizer(ZIO.succeed { val _ = finalizedIds.add(1) }) *>
                    gate1.await *>
                    ZIO.succeed("one")
                }
              case 2 =>
                ZIO.succeed("two-ok")
              case 3 =>
                ZIO.fail(IllegalStateException("task-3-boom"))
              case _ =>
                ZIO.scoped {
                  ZIO.addFinalizer(ZIO.succeed { val _ = finalizedIds.add(current) }) *>
                    ZIO.never
                }
          } match
            case Loadable.Loading       => text("state:loading")
            case Loadable.Ready(value)  => text(s"state:ready:$value")
            case Loadable.Failed(error) => text(s"state:failed:${error.getMessage}")

    val app = new ZioTaskTestApp
    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle()
      assert(pilot.screenText.contains("state:loading"))
      waitUntil(started.get() == 1)

      // Change deps while id=1 is suspended — should interrupt fiber 1 and show Ready("two-ok")
      pilot.readOnRenderThread(app.id.set(2))
      waitUntil(finalizedIds.contains(1))
      waitUntil(pilot.screenText.contains("state:ready:two-ok"))

      // Switch to failing task
      pilot.readOnRenderThread(app.id.set(3))
      waitUntil(pilot.screenText.contains("state:failed:task-3-boom"))

      // Switch to hanging task, then unmount — finalizer must run
      pilot.readOnRenderThread(app.id.set(4))
      waitUntil(started.get() == 4)
      pilot.readOnRenderThread(app.mounted.set(false))
      waitUntil(finalizedIds.contains(4))
      waitUntil(pilot.screenText.contains("unmounted"))
    }

  test("useZStream updates view reactively from a ZStream"):
    val app = new SimpleZioTuiApp:
      def view(using ReactiveScope, Theme): Element =
        val value = useZStream("init", "v1")(
          ZStream.fromIterable(Seq("alpha", "beta", "gamma"))
        )
        text(s"stream:$value")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains("stream:gamma"))
    }

  test("syncSubscriptionRef mirrors initial and subsequent SubscriptionRef changes to a Signal"):
    val ref = runZio(SubscriptionRef.make("first"))
    val app = new SimpleZioTuiApp:
      private val state = Signal("none")

      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        syncSubscriptionRef(ref, state)

      def view(using ReactiveScope, Theme): Element =
        text(s"ref:${state.get}")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      waitUntil(pilot.screenText.contains("ref:first"))
      runZio(ref.set("second"))
      waitUntil(pilot.screenText.contains("ref:second"))
      runZio(ref.update(_.toUpperCase))
      waitUntil(pilot.screenText.contains("ref:SECOND"))
    }

  test("forkLatestZio cancels superseded fiber and runs its finalizer"):
    val firstStarted   = CountDownLatch(1)
    val firstCancelled = AtomicBoolean(false)
    val winner         = Signal("none")

    val app = new SimpleZioTuiApp:
      override def bindings: KeyBindings = KeyBindings(
        bindingZio("1", "start-1")(
          ZIO.addFinalizer(ZIO.succeed(firstCancelled.set(true))) *>
            ZIO.succeed(firstStarted.countDown()) *>
            ZIO.never
        ),
        binding("2", "start-latest-1") {
          val _ = forkLatestZio("job")(
            ZIO.addFinalizer(ZIO.succeed(firstCancelled.set(true))) *>
              ZIO.succeed(firstStarted.countDown()) *>
              ZIO.never
          )
        },
        binding("3", "start-latest-2") {
          val _ = forkLatestZio("job")(winner.setZio("job-2"))
        },
      )

      def view(using ReactiveScope, Theme): Element =
        text(s"winner:${winner.get}")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle()
      pilot.press("2")
      assert(firstStarted.await(2, TimeUnit.SECONDS))
      pilot.press("3")
      waitUntil(firstCancelled.get())
      waitUntil(pilot.screenText.contains("winner:job-2"))
    }

  test("onUnhandledCause captures failures without killing the UI and ignores plain interrupts"):
    val seen   = java.util.concurrent.ConcurrentLinkedQueue[String]()
    val status = Signal("alive")

    val app = new SimpleZioTuiApp:
      override def onUnhandledCause(cause: Cause[Throwable]): Unit =
        val _ = seen.add(Option(cause.squash.getMessage).getOrElse("none"))

      override def bindings: KeyBindings = KeyBindings(
        bindingZio("f", "fail")(ZIO.fail(RuntimeException("bg-failure"))),
        bindingZio("i", "interrupt")(ZIO.interrupt),
        bindingZio("o", "ok")(status.setZio("still-alive")),
      )

      def view(using ReactiveScope, Theme): Element =
        text(s"status:${status.get}")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      pilot.waitForIdle()
      pilot.press("f")
      waitUntil(seen.contains("bg-failure"))
      pilot.press("i")
      pilot.press("o")
      waitUntil(pilot.screenText.contains("status:still-alive"))
      assert(seen.size() == 1)
    }

  test("ZioTui.runWith executes headlessly and exits cleanly on fiber interruption"):
    val stopped = AtomicBoolean(false)
    val started = CountDownLatch(1)
    val app     = new SimpleZioTuiApp:
      override def onStartZio: ZIO[Scope, Throwable, Unit] =
        ZIO.succeed(started.countDown())
      override def onStopZio: ZIO[Any, Nothing, Unit]      =
        ZIO.succeed(stopped.set(true))
      def view(using ReactiveScope, Theme): Element        =
        text("running under ZioTui")

    val backend = HeadlessBackend(Size(40, 4))
    val exit    = runZio {
      for
        fiber <- ZioTui.runWith(app, backend).fork
        _     <- ZIO.attemptBlocking(assert(started.await(3, TimeUnit.SECONDS)))
        _     <- ZIO.sleep(50.millis)
        exit  <- fiber.interrupt
      yield exit
    }
    assert(exit.isInterrupted)
    assert(stopped.get())

  test("ZioBridge.onRenderThread interrupts cleanly when the loop is already retired"):
    val scope   = runZio(Scope.make)
    val loop    = RenderThread.register(Thread.currentThread())
    val bridge  = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    RenderThread.unregister()
    val outcome = runZio(bridge.onRenderThread(42).exit)
    assert(outcome.isInterrupted)
    bridge.close()

  test("useZioEffect starts a scoped fiber after paint and cancels it when unmounted"):
    val started   = CountDownLatch(1)
    val cancelled = AtomicBoolean(false)
    val show      = Signal(true)

    val app = new SimpleZioTuiApp:
      def view(using ReactiveScope, Theme): Element =
        if show.get then
          useZioEffect("effect-key") {
            ZIO.addFinalizer(ZIO.succeed(cancelled.set(true))) *>
              ZIO.succeed(started.countDown()) *>
              ZIO.never
          }
          text("mounted")
        else text("gone")

    Pilot.using(Size(40, 4))(backend => app.runWith(backend)) { pilot =>
      assert(started.await(3, TimeUnit.SECONDS))
      pilot.readOnRenderThread(show.set(false))
      waitUntil(cancelled.get())
      waitUntil(pilot.screenText.contains("gone"))
    }

  test("fast-completing fibers in forkScoped and forkInRootScope do not leak in activeFibers"):
    val scope  = runZio(Scope.make)
    val loop   = RenderThread.register(Thread.currentThread())
    val bridge = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    try
      val iterations = 500
      val done       = CountDownLatch(iterations * 2)
      (0 until iterations).foreach { _ =>
        val _ = bridge.forkScoped(ZIO.succeed(done.countDown()))
        val _ = bridge.forkInRootScope(ZIO.succeed(done.countDown()))
      }
      assert(done.await(5, TimeUnit.SECONDS))
      waitUntil(bridge.activeFiberCount == 0)
    finally
      bridge.close()
      RenderThread.unregister()

  test("interrupting a queued onRenderThread callback immediately removes it from RenderLoop"):
    val scope  = runZio(Scope.make)
    val loop   = RenderThread.register(Thread.currentThread())
    val bridge = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    try
      val queued = runZio {
        for
          fiber      <- bridge.onRenderThread(42).forkDaemon
          _          <- ZIO.yieldNow
          _          <- ZIO.attemptBlocking {
            val deadline = System.currentTimeMillis() + 2000L
            while loop.isIdle && System.currentTimeMillis() < deadline do Thread.sleep(5)
          }
          idleBefore <- ZIO.succeed(loop.isIdle)
          _          <- fiber.interrupt
        yield idleBefore
      }
      assert(!queued)
      assert(loop.isIdle)
    finally
      bridge.close()
      RenderThread.unregister()

  test("closeWith bounds uninterruptible onStopZio by wall-clock timeout and interrupts onRenderThread"):
    val scope              = runZio(Scope.make)
    val loop               = RenderThread.register(Thread.currentThread())
    val bridge             = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    val renderThreadResult = AtomicReference(Option.empty[Boolean])
    try
      val start     = System.nanoTime()
      bridge.closeWith(
        bridge.onRenderThread(1).exit.flatMap(exit => ZIO.succeed(renderThreadResult.set(Some(exit.isInterrupted)))) *>
          ZIO.uninterruptible(ZIO.sleep(5.seconds)),
        timeout = 100.millis,
      )
      val elapsedMs = (System.nanoTime() - start) / 1_000_000L
      assert(elapsedMs < 2000L, s"closeWith blocked for ${elapsedMs}ms instead of timing out near 100ms")
      waitUntil(renderThreadResult.get().contains(true))
    finally RenderThread.unregister()

  test("forkLatest does not leak tokens after bridge close"):
    val scope  = runZio(Scope.make)
    val loop   = RenderThread.register(Thread.currentThread())
    val bridge = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    try
      bridge.close()
      val _ = bridge.forkLatest("k")(ZIO.unit)
      assert(bridge.latestTokenCount == 0)
    finally RenderThread.unregister()

  test("pipeStreamToSignal does not require Scope"):
    val scope                    = runZio(Scope.make)
    val loop                     = RenderThread.register(Thread.currentThread())
    given bridge: ZioBridge[Any] = new ZioBridge[Any](loop, Runtime.default, zio.ZEnvironment.empty, scope, _ => ())
    try
      val target                            = Signal(0)
      val effect: ZIO[Any, Throwable, Unit] = pipeStreamToSignal(ZStream(1, 2, 3), target)
      val fiber                             = runZio(effect.forkDaemon)
      waitUntil {
        RenderThread.drainPending(loop)
        target.peek == 3
      }
      runZio(fiber.join)
    finally
      bridge.close()
      RenderThread.unregister()
