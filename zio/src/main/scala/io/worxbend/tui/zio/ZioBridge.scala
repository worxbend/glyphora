package io.worxbend.tui.zio

import io.worxbend.tui.runtime.{Cancelable, RenderThread}
import zio.{Cause, Duration, Exit, Fiber, Runtime, Scope, UIO, URIO, Unsafe, ZEnvironment, ZIO}

import java.util.concurrent.{ConcurrentHashMap, RejectedExecutionException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.jdk.CollectionConverters.*

/** Connects ZIO 2 fibers and scopes to a single glyphora [[RenderThread.RenderLoop]].
  *
  * Covariant in `R` because the bridge *supplies* the captured `ZEnvironment[R]` (matching `ZEnvironment[+R]` and
  * `zio.Runtime[+R]`): a `ZioBridge[MyService]` therefore satisfies `(using ZioBridge[Any])` automatically for signal
  * helpers and `SubscriptionRef` synchronization.
  *
  * Every operation respects the render-thread contract:
  *   - [[onRenderThread]] executes inline when already on the captured loop, or queues onto it and interrupts cleanly
  *     if the loop has already retired (never hanging the calling fiber).
  *   - [[forkScoped]] and [[forkLatest]] attach a child `Scope.Closeable` to the runner's lifetime scope, and their
  *     `Cancelable.cancel()` always interrupts and closes asynchronously via `runtime.unsafe.fork` — never blocking the
  *     render thread.
  *   - [[close]] is idempotent and non-blocking: it marks the bridge closed, interrupts all active fibers, and closes
  *     the runner scope asynchronously.
  */
final class ZioBridge[+R](
    private val loop: RenderThread.RenderLoop,
    private val runtime: Runtime[Any],
    private val env: ZEnvironment[R],
    private val rootScope: Scope.Closeable,
    private val onCause: Cause[Throwable] => Unit,
    private val redrawCallback: () => Unit = () => (),
):

  private val closed       = AtomicBoolean(false)
  private val activeFibers = ConcurrentHashMap.newKeySet[Fiber.Runtime[?, ?]]()
  private val latestTokens = ConcurrentHashMap[Any, LatestToken]()

  /** Triggers a redraw on the owning app/runner. Safe to call from the render thread. */
  private[zio] def requestRedraw(): Unit = redrawCallback()

  /** Runs `thunk` on the captured render loop and returns its value.
    *
    * Executes inline if already on that loop. If the loop is already closed (retired), the fiber is interrupted instead
    * of hanging. If the loop rejects the callback due to queue saturation (`RejectedExecutionException`), the fiber
    * fails with that defect.
    */
  def onRenderThread[A](thunk: => A): UIO[A] =
    ZIO.asyncInterrupt[Any, Nothing, A] { resume =>
      val cancelled = AtomicBoolean(false)
      val completed = AtomicBoolean(false)
      val accepted  =
        try
          loop.execute {
            if !cancelled.get() && completed.compareAndSet(false, true) then
              val outcome =
                try Exit.succeed(thunk)
                catch case error: Throwable => Exit.die(error)
              resume(outcome)
          }
        catch
          case rejected: RejectedExecutionException =>
            if completed.compareAndSet(false, true) then resume(ZIO.die(rejected))
            true
      if !accepted && completed.compareAndSet(false, true) then resume(ZIO.interrupt)
      Left(ZIO.succeed { val _ = cancelled.set(true) })
    }

  /** Forks `effect` with its `Scope` bound directly to this bridge's runner-lifetime `rootScope`.
    *
    * Used by `ZioTuiApp.onStartZio` so fibers started via `.forkScoped` (such as `syncSubscriptionRef`) and resources
    * acquired with `ZIO.acquireRelease` live for the entire app run and are released on shutdown, rather than closing
    * the moment `onStartZio` returns.
    */
  private[zio] def forkInRootScope(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    if closed.get() then ZioBridge.NoOpCancelable
    else
      val cancelled   = AtomicBoolean(false)
      val fiberHolder = AtomicReference[Option[Fiber.Runtime[Nothing, Unit]]](None)
      val guarded     =
        effect
          .provideEnvironment(env.add[Scope](rootScope))
          .ensuring(ZIO.succeed {
            fiberHolder.get().foreach { fiber =>
              val _ = activeFibers.remove(fiber)
            }
          })
          .sandbox
          .catchAll { cause =>
            if cause.isInterruptedOnly then ZIO.unit
            else onRenderThread(onCause(cause)).catchAllDefect(_ => ZIO.unit)
          }
          .unit

      val fiber = Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.fork(guarded)
      }
      fiberHolder.set(Some(fiber))
      val _     = activeFibers.add(fiber)
      if closed.get() || cancelled.get() then
        val _ = activeFibers.remove(fiber)
        Unsafe.unsafe { implicit unsafe =>
          val _ = runtime.unsafe.fork(fiber.interrupt.unit)
        }
      () =>
        if cancelled.compareAndSet(false, true) then
          Unsafe.unsafe { implicit unsafe =>
            val _ = runtime.unsafe.fork(fiber.interrupt.unit)
          }

  /** Forks `effect` with a child `Scope.Closeable` attached to this bridge's runner scope.
    *
    * Failures and defects (other than pure interruption) are forwarded to `onCause` on the render thread. Calling
    * `cancel()` on the returned [[Cancelable]] is idempotent and non-blocking: it interrupts the fiber and closes the
    * child scope asynchronously on the ZIO runtime.
    */
  def forkScoped(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    if closed.get() then ZioBridge.NoOpCancelable
    else
      val cancelled  = AtomicBoolean(false)
      val fiberRef   = AtomicReference[Option[Fiber.Runtime[Nothing, Unit]]](None)
      val childScope = Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.run(rootScope.fork).getOrThrowFiberFailure()
      }

      def stopAsync(): Unit =
        Unsafe.unsafe { implicit unsafe =>
          val _ = runtime.unsafe.fork(
            fiberRef.get() match
              case Some(fiber) => fiber.interrupt.ensuring(childScope.close(Exit.unit)).unit
              case None        => childScope.close(Exit.unit)
          )
        }

      val fiberHolder = AtomicReference[Option[Fiber.Runtime[Nothing, Unit]]](None)
      val guarded     =
        effect
          .provideEnvironment(env.add[Scope](childScope))
          .ensuring(
            childScope.close(Exit.unit) *> ZIO.succeed {
              fiberHolder.get().foreach { fiber =>
                val _ = activeFibers.remove(fiber)
              }
            }
          )
          .sandbox
          .catchAll { cause =>
            if cause.isInterruptedOnly then ZIO.unit
            else onRenderThread(onCause(cause)).catchAllDefect(_ => ZIO.unit)
          }
          .unit

      val fiber = Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.fork(guarded)
      }
      fiberHolder.set(Some(fiber))
      fiberRef.set(Some(fiber))
      val _     = activeFibers.add(fiber)
      if closed.get() || cancelled.get() then
        val _ = activeFibers.remove(fiber)
        stopAsync()
      () => if cancelled.compareAndSet(false, true) then stopAsync()

  /** Forks `effect` under `key`, interrupting and closing the previous fiber registered under that key first.
    *
    * Uses a unique token per invocation so a superseded fiber finishing late never removes the newer entry.
    */
  def forkLatest(key: Any)(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    if closed.get() then ZioBridge.NoOpCancelable
    else
      val token = new LatestToken
      Option(latestTokens.put(key, token)).foreach(_.cancel())
      if !token.cancelled.get() then
        val handle = forkScoped(
          effect.ensuring(ZIO.succeed { val _ = latestTokens.remove(key, token) })
        )
        token.install(handle)
      () =>
        token.cancel()
        val _ = latestTokens.remove(key, token)

  /** Runs a shutdown hook against the captured environment before asynchronously closing the bridge. */
  private[zio] def closeWith(onStop: URIO[R, Unit], timeout: Duration): Unit =
    if !closed.get() then
      try
        val _ = Unsafe.unsafe { implicit unsafe =>
          runtime.unsafe.run(
            onStop.provideEnvironment(env).timeout(timeout).unit
          )
        }
      finally close()

  /** Best-effort, non-blocking close of the bridge: interrupts all active fibers and closes the runner scope
    * asynchronously on the ZIO runtime. Safe to call multiple times or from the render thread.
    */
  def close(): Unit =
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
