package io.worxbend.tui.zio

import io.worxbend.tui.runtime.{Cancelable, RenderThread}
import zio.{Cause, Duration, Exit, Fiber, Runtime, Scope, UIO, URIO, Unsafe, ZEnvironment, ZIO}

import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, RejectedExecutionException, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.jdk.CollectionConverters.*

/** Connects ZIO 2 fibers and scopes to a single glyphora [[RenderThread.RenderLoop]].
  *
  * Covariant in `R` because the bridge *supplies* the captured `ZEnvironment[R]` (matching `ZEnvironment[+R]` and
  * `zio.Runtime[+R]`): a `ZioBridge[MyService]` therefore satisfies `(using ZioBridge[Any])` automatically for signal
  * helpers and `SubscriptionRef` synchronization.
  *
  * Every operation respects the render-thread contract:
  *   - [[onRenderThread]] executes inline when already on the captured loop, or queues onto it with a cancellable
  *     delivery handle that immediately frees its queue slot on fiber interruption. If the loop has already retired or
  *     the bridge is stopping/closed, the fiber is interrupted instead of hanging.
  *   - [[forkScoped]] and [[forkLatest]] attach a child `Scope.Closeable` to the runner's lifetime scope, and their
  *     `Cancelable.cancel()` always interrupts and closes asynchronously via `runtime.unsafe.fork` — never blocking the
  *     render thread.
  *   - [[close]] is idempotent and non-blocking: it marks the bridge stopping and closed, interrupts all active fibers,
  *     and closes the runner scope asynchronously.
  */
final class ZioBridge[+R](
    private val loop: RenderThread.RenderLoop,
    private val runtime: Runtime[Any],
    private val env: ZEnvironment[R],
    private val rootScope: Scope.Closeable,
    private val onCause: Cause[Throwable] => Unit,
    private val redrawCallback: () => Unit = () => (),
):

  private val stopping     = AtomicBoolean(false)
  private val closed       = AtomicBoolean(false)
  private val activeFibers = ConcurrentHashMap.newKeySet[Fiber.Runtime[?, ?]]()
  private val latestTokens = ConcurrentHashMap[Any, LatestToken]()

  /** Triggers a redraw on the owning app/runner. Safe to call from the render thread. */
  private[zio] def requestRedraw(): Unit = redrawCallback()

  /** `true` while this bridge has not begun stopping or closing. */
  private[zio] def isActive: Boolean = !stopping.get() && !closed.get()

  /** Number of currently tracked active fibers (for regression testing). */
  private[zio] def activeFiberCount: Int = activeFibers.size()

  /** Number of currently tracked `forkLatest` tokens (for regression testing). */
  private[zio] def latestTokenCount: Int = latestTokens.size()

  /** Runs `thunk` on the captured render loop and returns its value.
    *
    * Executes inline if already on that loop. If the bridge is stopping/closed or the loop is already retired, the
    * fiber is interrupted instead of hanging. Interrupting a queued fiber removes its callback and frees its queue slot
    * immediately. If the loop rejects the callback due to queue saturation (`RejectedExecutionException`), the fiber
    * fails with that defect.
    */
  def onRenderThread[A](thunk: => A): UIO[A] =
    ZIO.suspendSucceed {
      if stopping.get() || closed.get() then ZIO.interrupt
      else
        ZIO.asyncInterrupt[Any, Nothing, A] { resume =>
          val cancelled = AtomicBoolean(false)
          val completed = AtomicBoolean(false)
          val handle    =
            try
              loop.executeCancellable {
                if !cancelled.get() && completed.compareAndSet(false, true) then
                  val outcome =
                    try Exit.succeed(thunk)
                    catch case error: Throwable => Exit.die(error)
                  resume(outcome)
              }
            catch
              case rejected: RejectedExecutionException =>
                if completed.compareAndSet(false, true) then resume(ZIO.die(rejected))
                Some(ZioBridge.NoOpCancelable)
          handle match
            case None           =>
              if completed.compareAndSet(false, true) then resume(ZIO.interrupt)
              Left(ZIO.unit)
            case Some(delivery) =>
              Left(ZIO.succeed {
                val _ = cancelled.set(true)
                delivery.cancel()
              })
        }
    }

  /** Forwards a non-interruption cause to the bridge's `onCause` callback on the render thread (best-effort). */
  private[zio] def reportCause(cause: Cause[Throwable]): UIO[Unit] =
    if cause.isInterruptedOnly then ZIO.unit
    else onRenderThread(onCause(cause)).catchAllDefect(_ => ZIO.unit)

  /** Shared fork/track/cleanup helper ensuring fast-completing fibers are never leaked in `activeFibers`. */
  private def forkTracked(
      scope: Scope,
      onCancel: Option[Fiber.Runtime[Nothing, Unit]] => Unit,
      onExit: => UIO[Unit],
      effect: ZIO[R & Scope, Throwable, Any],
  ): Cancelable =
    if stopping.get() || closed.get() then ZioBridge.NoOpCancelable
    else
      val cancelled   = AtomicBoolean(false)
      val done        = AtomicBoolean(false)
      val fiberHolder = AtomicReference[Option[Fiber.Runtime[Nothing, Unit]]](None)

      def cancelOnce(): Unit =
        if cancelled.compareAndSet(false, true) then onCancel(fiberHolder.get())

      val guarded =
        effect
          .provideEnvironment(env.add[Scope](scope))
          .ensuring(
            onExit *> ZIO.succeed {
              done.set(true)
              fiberHolder.get().foreach { fiber =>
                val _ = activeFibers.remove(fiber)
              }
            }
          )
          .sandbox
          .catchAll(reportCause)
          .unit

      val fiber = Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.fork(guarded)
      }
      fiberHolder.set(Some(fiber))
      if !done.get() then
        val _ = activeFibers.add(fiber)
      if done.get() then
        val _ = activeFibers.remove(fiber)
      else if stopping.get() || closed.get() || cancelled.get() then
        val _ = activeFibers.remove(fiber)
        cancelOnce()
      () => cancelOnce()

  /** Forks `effect` with its `Scope` bound directly to this bridge's runner-lifetime `rootScope`.
    *
    * Used by `ZioTuiApp.onStartZio` so fibers started via `.forkScoped` (such as `syncSubscriptionRef`) and resources
    * acquired with `ZIO.acquireRelease` live for the entire app run and are released on shutdown, rather than closing
    * the moment `onStartZio` returns.
    */
  private[zio] def forkInRootScope(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    forkTracked(
      scope = rootScope,
      onCancel = maybeFiber =>
        maybeFiber.foreach { fiber =>
          Unsafe.unsafe { implicit unsafe =>
            val _ = runtime.unsafe.fork(fiber.interrupt.unit)
          }
        },
      onExit = ZIO.unit,
      effect = effect,
    )

  /** Forks `effect` with a child `Scope.Closeable` attached to this bridge's runner scope.
    *
    * Failures and defects (other than pure interruption) are forwarded to `onCause` on the render thread. Calling
    * `cancel()` on the returned [[Cancelable]] is idempotent and non-blocking: it interrupts the fiber and closes the
    * child scope asynchronously on the ZIO runtime.
    */
  def forkScoped(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    if stopping.get() || closed.get() then ZioBridge.NoOpCancelable
    else
      val childScope = Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.run(rootScope.fork).getOrThrowFiberFailure()
      }

      def stopAsync(maybeFiber: Option[Fiber.Runtime[Nothing, Unit]]): Unit =
        Unsafe.unsafe { implicit unsafe =>
          val _ = runtime.unsafe.fork(
            maybeFiber match
              case Some(fiber) => fiber.interrupt.ensuring(childScope.close(Exit.unit)).unit
              case None        => childScope.close(Exit.unit)
          )
        }

      if stopping.get() || closed.get() then
        stopAsync(None)
        ZioBridge.NoOpCancelable
      else
        forkTracked(
          scope = childScope,
          onCancel = stopAsync,
          onExit = childScope.close(Exit.unit),
          effect = effect,
        )

  /** Forks `effect` under `key`, interrupting and closing the previous fiber registered under that key first.
    *
    * Uses a unique token per invocation so a superseded fiber finishing late never removes the newer entry.
    */
  def forkLatest(key: Any)(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    if stopping.get() || closed.get() then ZioBridge.NoOpCancelable
    else
      val token = new LatestToken
      Option(latestTokens.put(key, token)).foreach(_.cancel())
      if stopping.get() || closed.get() then
        token.cancel()
        val _ = latestTokens.remove(key, token)
        ZioBridge.NoOpCancelable
      else
        if !token.cancelled.get() then
          val handle = forkScoped(
            effect.ensuring(ZIO.succeed { val _ = latestTokens.remove(key, token) })
          )
          token.install(handle)
        () =>
          token.cancel()
          val _ = latestTokens.remove(key, token)

  /** Transitions the bridge to a stopping state so [[onRenderThread]] cannot enqueue onto a loop that is no longer
    * draining, runs `onStop` on a ZIO worker thread bounded by a real wall-clock wait (`timeout`), and then
    * asynchronously closes the bridge even if `onStop` is uninterruptible or blocks.
    */
  private[zio] def closeWith(onStop: URIO[R, Unit], timeout: Duration): Unit =
    if stopping.compareAndSet(false, true) && !closed.get() then
      try
        val done     = CountDownLatch(1)
        val fiber    = Unsafe.unsafe { implicit unsafe =>
          runtime.unsafe.fork(
            onStop.provideEnvironment(env).ensuring(ZIO.succeed(done.countDown())).unit
          )
        }
        val nanos    = timeout.toNanos
        val finished =
          if nanos <= 0L then false
          else
            try done.await(nanos, TimeUnit.NANOSECONDS)
            catch
              case _: InterruptedException =>
                Thread.currentThread().interrupt()
                false
        if !finished then
          Unsafe.unsafe { implicit unsafe =>
            val _ = runtime.unsafe.fork(fiber.interrupt.unit)
          }
      finally close()

  /** Best-effort, non-blocking close of the bridge: marks stopping and closed, interrupts all active fibers, and closes
    * the runner scope asynchronously on the ZIO runtime. Safe to call multiple times or from the render thread.
    */
  def close(): Unit =
    stopping.set(true)
    if closed.compareAndSet(false, true) then
      val tokens = latestTokens.values().asScala.toList
      latestTokens.clear()
      tokens.foreach(_.cancel())
      val fibers = activeFibers.asScala.toList
      activeFibers.clear()
      Unsafe.unsafe { implicit unsafe =>
        val _ = runtime.unsafe.fork(
          Fiber.interruptAll(fibers).ensuring(rootScope.close(Exit.unit))
        )
      }

private final class LatestToken:
  val cancelled      = AtomicBoolean(false)
  private val handle = AtomicReference[Option[Cancelable]](None)

  def install(cancelable: Cancelable): Unit =
    handle.set(Some(cancelable))
    if cancelled.get() then cancelable.cancel()

  def cancel(): Unit =
    if cancelled.compareAndSet(false, true) then handle.getAndSet(None).foreach(_.cancel())

object ZioBridge:
  private val NoOpCancelable: Cancelable = () => ()
