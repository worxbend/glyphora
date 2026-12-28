package io.worxbend.tui.runtime

import io.worxbend.tui.core.Event
import io.worxbend.tui.terminal.{Backend, BackendError}

import scala.util.{Failure, Success, Try}

/** The production [[Runner]]: raw mode + alternate screen setup, diff-driven redraws, tick emission, resize handling,
  * and render-thread registration around a [[io.worxbend.tui.terminal.Backend Backend]].
  *
  * `nanoTime` is injectable so tick scheduling and opt-in frame phase timing are testable; production code uses the
  * system's monotonic elapsed-time clock, not a CPU-time clock.
  *
  * `redrawRequested` is the host's own "is a frame owed?" question, asked once per iteration — a `TuiApp` answers it
  * from its signal-invalidation flag. It is read alongside, not instead of, [[RunnerHandle.requestRedraw]]: the handle
  * serves code that has no reactive state to invalidate.
  *
  * `onStop` is the registered-loop teardown seam: it runs once on the owner thread after a bounded final queued-work
  * drain (at most 256 callbacks per queue), before the queue is closed, the owner is unregistered and the backend is
  * closed. Remaining owned callbacks are discarded; running callbacks are never interrupted. It also runs after partial
  * setup failure. Use it to dispose thread-confined subscriptions and services. Every release is attempted even if an
  * earlier one throws; a prior run failure stays primary, with secondary failures exposed by
  * [[RunnerError.cleanupFailures]] (and suppressed on its throwable when it has one). A first non-fatal teardown
  * throwable is returned as [[RunnerError.Handler]]; fatal throwables escape only after cleanup completes.
  */
final class TerminalRunner(
    backend: Backend,
    config: RunnerConfig = RunnerConfig(),
    nanoTime: () => Long = () => System.nanoTime(),
    redrawRequested: () => Boolean = () => false,
    onStop: () => Unit = () => (),
) extends Runner:

  def run(
      onStart: RunnerHandle => Unit,
      handleEvent: (Event, RunnerHandle) => EventOutcome,
      render: Frame => Unit,
  ): Either[RunnerError, Unit] =
    // Installed *before* the terminal is dressed up. Between `setup()` and this line the app runs in raw mode on the
    // alternate screen with no protection at all, and a signal that terminates the JVM directly (SIGTERM, SIGHUP)
    // skips straight to shutdown hooks — so a kill landing in that window used to hand back an unusable terminal.
    // Installing it early costs nothing: every sequence the hook writes is an idempotent DEC private-mode reset, so it
    // is harmless against a terminal on which nothing was ever enabled.
    val restoreOnShutdown = installRestoreHook()
    try runRegistered(AppCallbacks(onStart, handleEvent, render))
    finally removeRestoreHook(restoreOnShutdown)

  /** Runs the loop with this thread registered as the render thread, and tears that registration down around it.
    *
    * Split out of [[run]] so the teardown that must happen (unregister, close the work queue, restore the terminal) is
    * not tangled with the shutdown hook's own lifetime, which spans the setup that happens before any of it exists.
    */
  private def runRegistered(app: AppCallbacks): Either[RunnerError, Unit] =
    val failures = new QueuedTaskFailureRecorder
    val loop     = RenderThread.register(
      Thread.currentThread(),
      () => backend.wake(),
      config.onTaskError.getOrElse(failures),
    )

    val installed =
      try installCapture(loop)
      catch
        case error: Throwable =>
          try
            loop.close()
            RenderThread.unregister()
          catch case cleanup: Throwable => error.addSuppressed(cleanup)
          try backend.close()
          catch case cleanup: Throwable => error.addSuppressed(cleanup)
          throw error
    val scope     = RunScope(loop, failures, installed.map(_.capture), installed.flatMap(_.batch), new RunOutcome)
    val outcome   = scope.outcome

    var setupIncomplete                     = true
    var recorder: Option[AsciicastRecorder] = None
    var devTools: Option[DevToolsSink]      = None

    def execute(): Unit =
      try
        // Recording and DevTools sockets are opened before the terminal is dressed: a path that cannot be opened fails
        // the run here, with the terminal untouched, instead of a frame later from inside the loop.
        openRecorder() match
          case Failure(error)  =>
            outcome.recordResult(Left(RunnerError.Handler(error)))
          case Success(opened) =>
            recorder = opened
            openDevTools() match
              case Left(error)    =>
                outcome.recordResult(Left(RunnerError.Handler(error)))
              case Right(sinkOpt) =>
                devTools = sinkOpt
                setup() match
                  case Left(error) =>
                    outcome.recordResult(Left(RunnerError.Backend(error)))
                  case Right(())   =>
                    setupIncomplete = false
                    runDressed(app, opened, sinkOpt, scope)
      catch
        // Keep this boundary around exactly the same execution and final-drain work: the outcome owns only how
        // escaping failures are recorded, not which callbacks the runner guards.
        case error: Throwable => outcome.recordEscaping(error)
      finally releaseRun(scope, recorder, devTools, setupIncomplete)

    // Scala's `Console` streams are bound to the capturing ones for the duration, when capturing: the `System.setOut`
    // half of the swap misses every Scala `println`, which reads a dynamic variable initialised once from the original
    // `System.out` — see [[StdioCapture]].
    scope.capture match
      case Some(active) => Console.withOut(active.outStream)(Console.withErr(active.errStream)(execute()))
      case None         => execute()
    outcome.finalResult

  /** Runs the loop on a dressed terminal, reports its outcome, then gives queued work one final bounded batch and
    * reports again — so a task failing in that batch is reported too.
    */
  private def runDressed(
      app: AppCallbacks,
      opened: Option[AsciicastRecorder],
      devTools: Option[DevToolsSink],
      scope: RunScope,
  ): Unit =
    val beforeSuspend = () => { opened.foreach(_.flush()); scope.batch.foreach(_.flush()) }
    val loopOutcome   =
      LoopBody(
        backend,
        configWith(opened, devTools),
        nanoTime,
        redrawRequested,
        app,
        scope.loop,
        scope.capture,
        beforeSuspend,
        devTools,
      ).run()
    scope.outcome.recordResult(report(loopOutcome, scope.failures.collected))
    // One final bounded batch per queue, not a drain-until-empty: self-requeueing producers cannot postpone
    // onStop and backend restoration forever. Remaining owned work is discarded by close after onStop.
    RenderThread.drainPending(scope.loop, RenderThread.FinalDrainBudget)
    scope.outcome.recordResult(report(loopOutcome, scope.failures.collected))

  /** Releases one run's resources in order. Each release is attempted independently, and its failure is recorded on the
    * run's outcome rather than stopping the ones after it.
    */
  private def releaseRun(
      scope: RunScope,
      recorder: Option[AsciicastRecorder],
      devTools: Option[DevToolsSink],
      setupIncomplete: Boolean,
  ): Unit =
    def release(body: => Unit): Unit =
      val cleanup = new Cleanup
      cleanup.attempt(body)
      cleanup.collected.foreach(scope.outcome.recordCleanup)

    // Confined resources are disposed while their owner remains registered.
    // The recording is closed first, so the last frame is on disk whatever `onStop` does.
    recorder.foreach(opened => release(opened.close()))
    devTools.foreach(sink => release(sink.close()))
    release(onStop())
    release(scope.loop.close())
    release(RenderThread.unregister())
    release(scope.outcome.recordBackendClose(backend.close()))
    if setupIncomplete then release(backend.emergencyRestore())
    // last, once the terminal is the shell's again: the partial line this flushes belongs under the restored prompt,
    // not on an alternate screen that is about to be discarded
    // a batch whose flush the closed loop discarded: its lines belong under the prompt too, before the partial line
    release(scope.batch.foreach(_.drainToFallback()))
    release(scope.capture.foreach(_.restore()))

  /** Combines the loop's own outcome with the queued-task failures it absorbed into what [[run]] returns.
    *
    * A terminal backend failure ends the loop but says nothing about the tasks that already failed, so it carries them
    * rather than replacing them. A handler failure reports on its own: the throwable that stopped the app is the whole
    * story, and pinning absorbed background failures to it would bury it. Called from `run` on the render thread, once
    * the loop has exited.
    */
  private def report(
      outcome: Option[LoopFailure],
      tasks: Option[QueuedTaskFailures],
  ): Either[RunnerError, Unit] =
    outcome match
      case Some(LoopFailure.Backend(error)) => Left(RunnerError.Backend(error, tasks))
      case Some(LoopFailure.Handler(error)) => Left(RunnerError.Handler(error))
      case None                             => tasks.map(RunnerError.QueuedTask(_)).toLeft(())

  /** Registers a JVM shutdown hook that restores the terminal, and hands the hook back so `run` can remove it again.
    *
    * A `try/finally` alone only protects against exceptions unwinding this thread; a signal that terminates the JVM
    * directly (SIGTERM, SIGHUP) skips straight to shutdown hooks. `close()` is the tidy path, but by the time a hook
    * runs the backend's own resources may already have been torn down underneath it — so follow up with
    * `emergencyRestore()`, which takes the shortest path to a usable terminal and cannot fail.
    *
    * Installed before `setup()` dresses the terminal up, so there is no window in which the app is on the alternate
    * screen with no hook behind it; the hook writes only idempotent mode resets, which are harmless against a terminal
    * that was never dressed.
    *
    * The returned thread is owned by `run`, which is the only caller and the only thing that unregisters it.
    */
  private def installRestoreHook(): Thread =
    val hook = new Thread(
      () =>
        try
          val _ = backend.close()
        finally backend.emergencyRestore(),
      "glyphora-terminal-restore",
    )
    Runtime.getRuntime.addShutdownHook(hook)
    hook

  /** Unregisters the hook [[installRestoreHook]] returned, on the normal teardown path where `run` has already closed
    * the backend itself. Tolerates a JVM that is already shutting down: the hook is then running (or about to), there
    * is nothing left to remove, and its work is harmless anyway.
    */
  private def removeRestoreHook(hook: Thread): Unit =
    try
      val _ = Runtime.getRuntime.removeShutdownHook(hook)
    catch case _: IllegalStateException => ()

  /** Dresses the terminal for the configured viewport.
    *
    * A full-screen run switches to the alternate screen; an inline run stays on the primary screen and instead asks the
    * backend to scroll its rows free, so the shell's output above the app survives the run and the app's last frame
    * survives its exit.
    */
  private def setup(): Either[BackendError, Unit] =
    for
      _ <- config.viewport match
        case Viewport.Fullscreen     => backend.enterAlternateScreen().flatMap(_ => backend.enableRawMode())
        case inline: Viewport.Inline =>
          backend.enableRawMode().flatMap(_ => backend.reserveInlineRows(inline.reservedRows))
      _ <- backend.hideCursor()
      _ <- if config.mouseCapture then backend.enableMouseCapture(config.mouse) else Right(())
      _ <- if config.keyEventTypes then backend.enableKeyEventTypes() else Right(())
    yield ()

  /** Opens the asciicast recorder the configuration — or, failing that, `-Dglyphora.record` — asks for. `Success(None)`
    * when neither names a file; `Failure` when the file cannot be opened.
    */
  private def openRecorder(): Try[Option[AsciicastRecorder]] =
    config.recording.orElse(AsciicastRecorder.systemPropertyPath) match
      case Some(path) => Try(Some(AsciicastRecorder.toFile(path, nanoTime)))
      case None       => Success(None)

  private def openDevTools(): Either[java.io.IOException, Option[DevToolsSink]] =
    config.devToolsSocket.orElse(DevToolsSink.envPath()) match
      case Some(path) => DevToolsSink.open(path, nanoTime).map(Some(_))
      case None       => Right(None)

  /** The configuration the loop runs with: the user's own `onFrame` followed by the recorder, and `onFrameTiming`
    * followed by `DevToolsSink.emitFrameTiming`, when configured.
    */
  private def configWith(recorder: Option[AsciicastRecorder], devTools: Option[DevToolsSink]): RunnerConfig =
    val withRecorder = recorder match
      case None         => config
      case Some(record) =>
        config.withOnFrame { frame =>
          config.onFrame.foreach(observe => observe(frame))
          record(frame)
        }
    devTools match
      case None       => withRecorder
      case Some(sink) =>
        withRecorder.withOnFrameTiming { timing =>
          config.onFrameTiming.foreach(observe => observe(timing))
          sink.emitFrameTiming(timing)
        }

  /** Swaps the process streams for the configured [[CaptureStdio]], or does nothing for `Off` (and for the `None` a
    * bare runner reads as `Off`). Lines captured under `PrintAbove` are printed through the backend on the render
    * thread — inline when written there, queued onto `loop` otherwise — and fall back to the original stream once the
    * loop is closed or its queue is full, so no line is lost. A `printAbove` the backend refuses is dropped here rather
    * than ending the loop: the next frame's own draw reports a broken backend.
    */
  private def installCapture(loop: RenderThread.RenderLoop): Option[InstalledCapture] =
    config.captureStdio.getOrElse(CaptureStdio.Off) match
      case CaptureStdio.Off           => None
      case CaptureStdio.PrintAbove    =>
        // one batch for both streams, so stdout and stderr lines keep their relative order in the scrollback; the
        // fallback is the *original* stream: writing to the capturing one from inside its own sink would loop
        val priorOut = System.out
        val priorErr = System.err
        val batch    =
          PrintAboveBatch(
            loop,
            lines => { val _ = backend.printAbove(lines) },
            (line, stderr) => (if stderr then priorErr else priorOut).println(line),
          )
        val capture  = StdioCapture(line => batch.offer(line), line => batch.offer(line, stderr = true))
        capture.install()
        Some(InstalledCapture(capture, Some(batch)))
      case CaptureStdio.Console(ring) =>
        val capture = StdioCapture(
          line => ring.log(LogLevel.Info, "stdout", line),
          line => ring.log(LogLevel.Warning, "stderr", line),
        )
        capture.install()
        Some(InstalledCapture(capture, None))

  /** The streams one run swapped in, plus its `PrintAbove` batch if any. Kept per run, not on the runner, so a nested
    * run on the same instance cannot overwrite or clear the outer run's batch before the outer teardown drains it to
    * the original stream.
    */
  private final case class InstalledCapture(capture: StdioCapture, batch: Option[PrintAboveBatch])

  /** The per-run state one registered run threads from setup through teardown: its render loop, the recorder of
    * queued-task failures, the swapped-in streams and `PrintAbove` batch if any, and the outcome bookkeeping. Confined
    * to the run's owner thread.
    */
  private final case class RunScope(
      loop: RenderThread.RenderLoop,
      failures: QueuedTaskFailureRecorder,
      capture: Option[StdioCapture],
      batch: Option[PrintAboveBatch],
      outcome: RunOutcome,
  )

object TerminalRunner:
  /** Releases an already-owned backend when application preparation failed before a runner existed. No terminal modes
    * are entered. Cleanup callbacks still have a registered owner, and their failures cannot replace `primary`.
    */
  private[tui] def cleanupBeforeStart(backend: Backend, primary: Throwable, onStop: () => Unit): Unit =
    val cleanup = new Cleanup
    cleanup.attempt(throw primary)
    val loop    = RenderThread.register(Thread.currentThread(), () => backend.wake())
    cleanup.attempt(onStop())
    cleanup.attempt(loop.close())
    cleanup.attempt(RenderThread.unregister())
    cleanup.attempt {
      backend.close() match
        case Left(BackendError.Io(error)) => throw error
        case Left(error)                  => throw IllegalStateException(error.message)
        case Right(())                    => ()
    }
    cleanup.rethrow()
