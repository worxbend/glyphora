package io.worxbend.tui.zio

import io.worxbend.tui.dsl.{Loadable, useEffect, useSignal, useState}
import io.worxbend.tui.runtime.{Cancelable, ReactiveScope}
import zio.{Duration, Exit, Scope, UIO, ZIO}
import zio.stream.ZStream

import java.util.concurrent.atomic.AtomicBoolean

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

  /** Subscribes to `stream` on a scoped ZIO fiber and reports its latest state as a [[Loadable]].
    *
    * Starts at [[Loadable.Loading]], transitions to [[Loadable.Ready]] on each emitted element, and transitions to
    * [[Loadable.Failed]] if the stream fails with a non-interrupt cause. Changing `deps` resets the value to
    * [[Loadable.Loading]] immediately on that frame and interrupts the superseded fiber; unmounting interrupts the
    * active fiber and discards any late emission.
    */
  def useZStreamStatus[R, A](deps: Any*)(stream: => ZStream[R, Throwable, A])(using
      bridge: ZioBridge[R]
  ): Loadable[A] =
    val cell = useState(new ZioTaskCell[A])
    resetIfChanged(cell, deps)
    useEffect(deps*) {
      val gen    = cell.generation
      val active = AtomicBoolean(true)
      val handle = bridge.forkScoped {
        stream
          .runForeach(value => commitIfCurrent(bridge, cell, active, gen, Loadable.Ready(value)))
          .catchAllCause { cause =>
            if cause.isInterruptedOnly then ZIO.unit
            else commitIfCurrent(bridge, cell, active, gen, Loadable.Failed(cause.squash))
          }
      }
      () =>
        active.set(false)
        handle.cancel()
    }
    cell.value

  private final class ZioTaskCell[A]:
    var initialized: Boolean = false
    var deps: Seq[Any]       = Seq.empty
    var value: Loadable[A]   = Loadable.Loading
    var generation: Long     = 0L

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

  private def sameDeps(previous: Seq[Any], current: Seq[Any]): Boolean =
    previous.sizeCompare(current) == 0 && previous.lazyZip(current).forall(sameDep)

  private def sameDep(previous: Any, current: Any): Boolean =
    (previous, current) match
      case (a: Double, b: Double) => java.lang.Double.compare(a, b) == 0
      case (a: Float, b: Float)   => java.lang.Float.compare(a, b) == 0
      case _                      => previous == current
