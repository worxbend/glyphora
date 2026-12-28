package io.worxbend.tui.zio

import io.worxbend.tui.runtime.Signal
import zio.{Cause, Duration, Schedule, Scope, UIO, URIO, ZIO}
import zio.stream.{SubscriptionRef, ZStream}

import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

/** Render-thread-safe ZIO adapters for [[Signal]], [[ZStream]], and [[SubscriptionRef]]. */
object ZioSignals:

  extension [A](signal: Signal[A])
    /** Reads the signal's current value on the bridge's render thread. */
    def getZio(using bridge: ZioBridge[Any]): UIO[A] =
      bridge.onRenderThread(signal.peek)

    /** Sets the signal's value on the bridge's render thread, scheduling a redraw when changed. */
    def setZio(value: A)(using bridge: ZioBridge[Any]): UIO[Unit] =
      bridge.onRenderThread(signal.set(value))

    /** Atomically updates the signal's value on the bridge's render thread. */
    def updateZio(f: A => A)(using bridge: ZioBridge[Any]): UIO[Unit] =
      bridge.onRenderThread(signal.update(f))

  /** Drains `stream`, writing each emitted element into `target` on the render thread. */
  def pipeStreamToSignal[R, A](stream: ZStream[R, Throwable, A], target: Signal[A])(using
      bridge: ZioBridge[R]
  ): ZIO[R, Throwable, Unit] =
    stream.runForeach(value => target.setZio(value))

  /** Drains `stream`, writing each emitted element into `target` on the render thread and forwarding any typed stream
    * failure to `onError` on the render thread.
    */
  def pipeStreamToSignal[R, A](
      stream: ZStream[R, Throwable, A],
      target: Signal[A],
      onError: Throwable => Unit,
  )(using bridge: ZioBridge[R]): URIO[R, Unit] =
    stream
      .runForeach(value => target.setZio(value))
      .catchAll(error => bridge.onRenderThread(onError(error)))

  /** Drains `stream` after debouncing emissions by `window`, writing each settled value into `target` on the render
    * thread.
    */
  def pipeStreamDebounced[R, A](
      stream: ZStream[R, Throwable, A],
      target: Signal[A],
      window: Duration,
  )(using bridge: ZioBridge[R]): ZIO[R, Throwable, Unit] =
    require(!window.isZero && !window.isNegative, s"debounce window must be positive, got $window")
    stream.debounce(window).runForeach(value => target.setZio(value))

  /** Drains `stream` after debouncing emissions by `window`, writing each settled value into `target` on the render
    * thread. Every typed `Throwable` failure is passed to `onError` on the ZIO fiber thread (call
    * `bridge.onRenderThread` or `signal.*Zio` before mutating UI state; defects still escape to [[ZioBridge]]'s
    * `onCause` handler) and retried according to `retry`; once retries are exhausted the effect completes cleanly.
    */
  def pipeStreamDebounced[R, A](
      stream: ZStream[R, Throwable, A],
      target: Signal[A],
      window: Duration,
      retry: Schedule[R, Throwable, Any],
      onError: Throwable => UIO[Unit],
  )(using bridge: ZioBridge[R]): URIO[R, Unit] =
    runWithRetry(pipeStreamDebounced(stream, target, window), retry, onError)

  /** Drains `stream` with conflated latest-value sampling, writing at most one value per `interval` onto `target` on
    * the render thread and flushing the final element when `stream` completes. If the sampling ticker stops due to
    * bridge shutdown/loop retirement or a render-queue defect, the stream fiber stops too rather than draining
    * indefinitely; on a typed stream failure, the latest unsent value is flushed on a best-effort basis.
    *
    * Because at most one render-thread write is ever in flight and intermediate values overwrite a single atomic slot,
    * high-frequency streams cannot saturate the render loop queue.
    */
  def pipeStreamSampled[R, A](
      stream: ZStream[R, Throwable, A],
      target: Signal[A],
      interval: Duration,
  )(using bridge: ZioBridge[R]): ZIO[R, Throwable, Unit] =
    pipeStreamSampledTyped(stream, target, interval)

  /** Drains `stream` with conflated latest-value sampling over `interval`, writing at most one value per `interval`
    * onto `target` on the render thread and flushing the final element when `stream` completes. Every typed `Throwable`
    * failure flushes the latest unsent value on a best-effort basis, passes the error to `onError` on the ZIO fiber
    * thread (call `bridge.onRenderThread` or `signal.*Zio` before mutating UI state; defects still escape to
    * [[ZioBridge]]'s `onCause` handler), and retries according to `retry`; once retries are exhausted the effect
    * completes cleanly.
    */
  def pipeStreamSampled[R, A](
      stream: ZStream[R, Throwable, A],
      target: Signal[A],
      interval: Duration,
      retry: Schedule[R, Throwable, Any],
      onError: Throwable => UIO[Unit],
  )(using bridge: ZioBridge[R]): URIO[R, Unit] =
    runWithRetry(pipeStreamSampled(stream, target, interval), retry, onError)

  private def runWithRetry[R](
      effect: ZIO[R, Throwable, Unit],
      retry: Schedule[R, Throwable, Any],
      onError: Throwable => UIO[Unit],
  ): URIO[R, Unit] =
    effect.tapError(onError).retry(retry).ignore

  /** Mirrors a [[SubscriptionRef]] into a [[Signal]]: pushes the initial value immediately on the render thread and
    * forks a scoped fiber that forwards every subsequent change until the enclosing `Scope` closes.
    */
  def syncSubscriptionRef[A](ref: SubscriptionRef[A], target: Signal[A])(using
      bridge: ZioBridge[Any]
  ): ZIO[Scope, Nothing, Unit] =
    ref.get.flatMap(initial => target.setZio(initial)) *>
      ref.changes.runForeach(value => target.setZio(value)).forkScoped.unit

  /** Mirrors a [[SubscriptionRef]] into a [[Signal]] with conflated sampling: pushes the initial value immediately on
    * the render thread and forks a scoped fiber that forwards the latest change at most once per `interval` until the
    * enclosing `Scope` closes.
    */
  def syncSubscriptionRefSampled[A](ref: SubscriptionRef[A], target: Signal[A], interval: Duration)(using
      bridge: ZioBridge[Any]
  ): ZIO[Scope, Nothing, Unit] =
    require(!interval.isZero && !interval.isNegative, s"sampling interval must be positive, got $interval")
    ref.get.flatMap(initial => target.setZio(initial)) *>
      pipeStreamSampledTyped(ref.changes, target, interval).forkScoped.unit

  private def pipeStreamSampledTyped[R, E, A](
      stream: ZStream[R, E, A],
      target: Signal[A],
      interval: Duration,
  )(using bridge: ZioBridge[R]): ZIO[R, E, Unit] =
    require(!interval.isZero && !interval.isNegative, s"sampling interval must be positive, got $interval")
    ZIO.suspendSucceed {
      val latest = AtomicReference[Option[(Long, A)]](None)
      val seq    = AtomicLong(0L)
      val sent   = AtomicLong(0L)

      val flushOnce: UIO[Unit] = ZIO.suspendSucceed {
        latest.get() match
          case Some((version, value)) if version > sent.get() =>
            bridge.onRenderThread {
              if version > sent.get() then
                target.set(value)
                val _ = sent.accumulateAndGet(version, math.max)
            }
          case _                                              =>
            ZIO.unit
      }

      val ticker = (ZIO.sleep(interval) *> flushOnce).forever
      val drain  = stream.runForeach(value => ZIO.succeed(latest.set(Some((seq.incrementAndGet(), value)))))

      val flushOnStreamError: Cause[E] => UIO[Unit] = cause =>
        // Best-effort pre-failure flush: must not mask the stream failure or re-submit onto a saturated queue.
        if !cause.isInterruptedOnly && cause.dieOption.isEmpty then flushOnce.exit.unit
        else ZIO.unit

      // `raceFirst` links ticker termination/defects (e.g. bridge stopping or RejectedExecutionException) back to
      // `drain` so callers never silently keep consuming the stream after the ticker stops.
      drain
        .raceFirst(ticker)
        .onError(flushOnStreamError)
        .flatMap(_ => flushOnce)
    }
