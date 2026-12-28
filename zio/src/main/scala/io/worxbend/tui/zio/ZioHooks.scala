package io.worxbend.tui.zio

import io.worxbend.tui.dsl.{Loadable, useEffect, useSignal, useState}
import io.worxbend.tui.runtime.ReactiveScope
import zio.{Duration, Exit, Scope, UIO, ZIO}
import zio.stream.ZStream

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

/** View-scoped ZIO hooks built on glyphora's `useEffect`, `useState`, and `useSignal`.
  *
  * Follow the same hook ordering rules as `io.worxbend.tui.dsl`: reach the same hooks in the same order on every frame
  * (or wrap loops in `each` / `keyed`).
  */
object ZioHooks:

  /** Forks `effect` after the frame is painted, interrupting and closing its scope whenever `deps` change or the call
    * site stops being reached.
    */
  def useZioEffect[R](deps: Any*)(effect: => ZIO[R & Scope, Throwable, Any])(using
      bridge: ZioBridge[R]
  ): Unit =
    useEffect(deps*)(bridge.forkScoped(effect))

  /** Runs `effect` on a scoped ZIO fiber and reports its progress as a [[Loadable]].
    *
    * Changing `deps` resets the value to [[Loadable.Loading]] immediately on that frame and interrupts the superseded
    * fiber (running its finalizers). Unmounting interrupts the active fiber and discards any late result.
    */
  def useZioTask[R, A](deps: Any*)(effect: => ZIO[R, Throwable, A])(using
      bridge: ZioBridge[R]
  ): Loadable[A] =
    val cell = useState(new ZioTaskCell[A])
    resetIfChanged(cell, deps)
    useEffect(deps*) {
      val gen    = cell.generation
      val active = AtomicBoolean(true)
      val handle = bridge.forkScoped {
        effect.exit.flatMap {
          case Exit.Success(value) =>
            commitIfCurrent(bridge, cell, active, gen, Loadable.Ready(value))
          case Exit.Failure(cause) =>
            if cause.isInterruptedOnly then ZIO.unit
            else commitIfCurrent(bridge, cell, active, gen, Loadable.Failed(cause.squash))
        }
      }
      () =>
        active.set(false)
        handle.cancel()
    }
    cell.value

  /** Subscribes a call-site [[io.worxbend.tui.runtime.Signal]] to `stream`, starting at `initial`.
    *
    * The stream runs in a scoped fiber started after paint and restarted whenever `deps` change; leaving the view
    * interrupts the fiber and closes its scope.
    */
  def useZStream[R, A](initial: A, deps: Any*)(stream: => ZStream[R, Throwable, A])(using
      scope: ReactiveScope,
      bridge: ZioBridge[R],
  ): A =
    val signal = useSignal(initial)
    useEffect(deps*)(bridge.forkScoped(ZioSignals.pipeStreamToSignal[R, A](stream, signal)))
    signal.get

  /** Subscribes a call-site [[io.worxbend.tui.runtime.Signal]] to `stream` with conflated latest-value sampling over
    * `interval`, starting at `initial`.
    *
    * The stream runs in a scoped fiber started after paint and restarted whenever `interval` or `deps` change; leaving
    * the view interrupts the fiber and closes its scope.
    */
  def useZStreamSampled[R, A](initial: A, interval: Duration, deps: Any*)(
      stream: => ZStream[R, Throwable, A]
  )(using
      scope: ReactiveScope,
      bridge: ZioBridge[R],
  ): A =
    require(!interval.isZero && !interval.isNegative, s"sampling interval must be positive, got $interval")
    val signal = useSignal(initial)
    useEffect((interval +: deps)*)(bridge.forkScoped(ZioSignals.pipeStreamSampled[R, A](stream, signal, interval)))
    signal.get

  /** Subscribes to `stream` on a scoped ZIO fiber and reports its lifecycle state as a [[StreamStatus]].
    *
    * Returns [[StreamStatus.Idle]] without evaluating `stream` when the bridge is inactive/stopping. Otherwise `stream`
    * is constructed lazily on the forked ZIO fiber (never synchronously on the render thread), starts at
    * [[StreamStatus.Running]](`None`), updates to [[StreamStatus.Running]](`Some(value)`) on each emission, transitions
    * to [[StreamStatus.Completed]](`latest`) when the stream finishes, and transitions to
    * [[StreamStatus.Failed]](`error`, `latest`) on a single non-fatal typed `Throwable` failure (including synchronous
    * non-fatal throws during `stream` construction) — preserving the most recent emitted value across completion and
    * failure.
    *
    * Defects (`Cause.Die`, including `RejectedExecutionException` from render-queue saturation), fatal errors
    * (`VirtualMachineError | LinkageError`), and composite multi-failure causes are routed to [[ZioBridge]]'s `onCause`
    * handler instead of being squashed into [[StreamStatus.Failed]] or retried onto a saturated render queue. Changing
    * `deps` resets immediately to [[StreamStatus.Running]](`None`) on that frame and interrupts the superseded fiber;
    * unmounting interrupts the active fiber and discards any late emission.
    */
  def useZStreamStatus[R, A](deps: Any*)(stream: => ZStream[R, Throwable, A])(using
      scope: ReactiveScope,
      bridge: ZioBridge[R],
  ): StreamStatus[A] =
    val cell         = useState(new ZioStreamStatusCell[A])
    val initial      = if bridge.isActive then StreamStatus.Running(None) else StreamStatus.Idle
    val statusSignal = useSignal[StreamStatus[A]](initial)
    if !cell.initialized || !sameDeps(cell.deps, deps) then
      cell.initialized = true
      cell.deps = deps
      cell.generation += 1L
      cell.pendingReset = true
    val tracked      = statusSignal.get
    val displayed    =
      if !bridge.isActive then StreamStatus.Idle
      else if cell.pendingReset then StreamStatus.Running(None)
      else tracked
    useEffect(deps*) {
      if !bridge.isActive then () => ()
      else
        val gen         = cell.generation
        val active      = AtomicBoolean(true)
        val latestRef   = AtomicReference[Option[A]](None)
        val commitFault = AtomicBoolean(false)
        cell.pendingReset = false
        statusSignal.set(StreamStatus.Running(None))

        def commit(next: StreamStatus[A]): UIO[Unit] =
          bridge.onRenderThread {
            if active.get() && cell.generation == gen then
              statusSignal.set(next)
              bridge.requestRedraw()
          }

        def commitGuarded(next: StreamStatus[A]): UIO[Unit] =
          commit(next).onError { cause =>
            if cause.isInterruptedOnly then ZIO.unit else ZIO.succeed(commitFault.set(true))
          }

        val handle = bridge.forkScoped {
          ZStream
            .unwrap(ZIO.attempt(stream))
            .runForeach { value =>
              ZIO.succeed(latestRef.set(Some(value))) *> commitGuarded(StreamStatus.Running(Some(value)))
            }
            .foldCauseZIO(
              cause =>
                if cause.isInterruptedOnly then ZIO.unit
                else if commitFault.get() then ZIO.refailCause(cause)
                else
                  cause.dieOption match
                    case Some(_) => ZIO.refailCause(cause)
                    case None    =>
                      cause.failures match
                        case List(err) if !isFatal(err) => commit(StreamStatus.Failed(err, latestRef.get()))
                        case _                          => ZIO.refailCause(cause),
              _ => commit(StreamStatus.Completed(latestRef.get())),
            )
        }
        () =>
          active.set(false)
          handle.cancel()
    }
    displayed

  private final class ZioTaskCell[A]:
    var initialized: Boolean = false
    var deps: Seq[Any]       = Seq.empty
    var value: Loadable[A]   = Loadable.Loading
    var generation: Long     = 0L

  private final class ZioStreamStatusCell[A]:
    var initialized: Boolean  = false
    var deps: Seq[Any]        = Seq.empty
    var generation: Long      = 0L
    var pendingReset: Boolean = false

  private def resetIfChanged[A](cell: ZioTaskCell[A], deps: Seq[Any]): Unit =
    if !cell.initialized || !sameDeps(cell.deps, deps) then
      cell.initialized = true
      cell.deps = deps
      cell.value = Loadable.Loading
      cell.generation += 1L

  private def commitIfCurrent[A](
      bridge: ZioBridge[?],
      cell: ZioTaskCell[A],
      active: AtomicBoolean,
      gen: Long,
      next: Loadable[A],
  ): UIO[Unit] =
    bridge.onRenderThread {
      if active.get() && cell.generation == gen then
        cell.value = next
        bridge.requestRedraw()
    }

  private def isFatal(error: Throwable): Boolean = error match
    case _: VirtualMachineError | _: LinkageError => true
    case _                                        => false

  private def sameDeps(previous: Seq[Any], current: Seq[Any]): Boolean =
    previous.sizeCompare(current) == 0 && previous.lazyZip(current).forall(sameDep)

  private def sameDep(previous: Any, current: Any): Boolean =
    (previous, current) match
      case (a: Double, b: Double) => java.lang.Double.compare(a, b) == 0
      case (a: Float, b: Float)   => java.lang.Float.compare(a, b) == 0
      case _                      => previous == current
