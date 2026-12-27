package io.worxbend.tui.zio

import io.worxbend.tui.dsl.TuiApp
import io.worxbend.tui.runtime.{RenderThread, RunnerError}
import io.worxbend.tui.terminal.Backend
import zio.{UIO, ZIO}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

/** Runs a [[TuiApp]] as an interruptible ZIO effect on the blocking pool.
  *
  * Fiber interruption marks the run cancelled and calls `RenderLoop.requestStop()`, which wakes the backend and exits
  * the loop cleanly so terminal restoration and `onStop` always execute.
  */
object ZioTui:

  /** Runs `app` on its configured backend (`app.run()`), failing with [[RunnerError]] if startup or execution fails. */
  def run(app: TuiApp): ZIO[Any, RunnerError, Unit] =
    ZIO.suspendSucceed(runLoop(app.run()))

  /** Runs `app` against an explicit `backend` (`app.runWith(backend)`), useful for tests and custom hosts. */
  def runWith(app: TuiApp, backend: Backend): ZIO[Any, RunnerError, Unit] =
    ZIO.suspendSucceed(runLoop(app.runWith(backend)))

  private def runLoop(start: => Either[RunnerError, Unit]): ZIO[Any, RunnerError, Unit] =
    val cancelled                                = AtomicBoolean(false)
    val loopRef                                  = AtomicReference[Option[RenderThread.RenderLoop]](None)
    val observe: RenderThread.RenderLoop => Unit = loop =>
      loopRef.set(Some(loop))
      if cancelled.get() then loop.requestStop()
    val stop: UIO[Unit]                          = ZIO.succeed {
      cancelled.set(true)
      loopRef.get().foreach(_.requestStop())
    }
    ZIO
      .attemptBlockingCancelable(RenderThread.observingRegistration(observe)(start))(stop)
      .orDie
      .absolve
