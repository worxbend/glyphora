package io.worxbend.tui.zio

import io.worxbend.tui.runtime.Signal
import zio.{Scope, UIO, ZIO}
import zio.stream.{SubscriptionRef, ZStream}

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
  ): ZIO[R & Scope, Throwable, Unit] =
    stream.runForeach(value => target.setZio(value))

  /** Mirrors a [[SubscriptionRef]] into a [[Signal]]: pushes the initial value immediately on the render thread and
    * forks a scoped fiber that forwards every subsequent change until the enclosing `Scope` closes.
    */
  def syncSubscriptionRef[A](ref: SubscriptionRef[A], target: Signal[A])(using
      bridge: ZioBridge[Any]
  ): ZIO[Scope, Nothing, Unit] =
    ref.get.flatMap(initial => target.setZio(initial)) *>
      ref.changes.runForeach(value => target.setZio(value)).forkScoped.unit
