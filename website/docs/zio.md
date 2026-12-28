---
title: ZIO 2 integration
description: Use ZIO layers, scoped fibers, ZStream, and SubscriptionRef safely with glyphora's render thread.
---

# ZIO 2 integration

The optional `com.worxbend::tui-zio` module bridges ZIO 2 effects, scoped fibers,
`ZStream`, and `SubscriptionRef` onto glyphora's single-render-thread model. Applications
that do not depend on `tui-zio` do not pull in ZIO.

## Installation

```scala
// build.mill
def mvnDeps = Seq(mvn"com.worxbend::tui-zio:0.22.0")
```

```scala
// build.sbt
libraryDependencies += "com.worxbend" %% "tui-zio" % "0.22.0"
```

`tui-zio` depends on `tui-terminal`, `tui-runtime`, and `tui-dsl` transitively, so a single
dependency covers both the DSL and the ZIO bridge.

## `ZioTuiApp` and `SimpleZioTuiApp`

Extend `ZioTuiApp[R]` when your app uses a ZIO environment `R` supplied by a `ZLayer`, or
`SimpleZioTuiApp` when `R` is `Any`:

```scala
import io.worxbend.tui.dsl.*
import io.worxbend.tui.zio.*
import zio.{Scope, ZIO}
import zio.stream.ZStream

class CounterApp extends SimpleZioTuiApp:
  private val count = Signal(0)

  override def onStartZio: ZIO[Scope, Throwable, Unit] =
    count.setZio(1)

  override def bindings: KeyBindings = KeyBindings(
    bindingZio("+", "increment")(count.updateZio(_ + 1)),
    binding("q", "quit")(quit()),
  )

  def view(using ReactiveScope, Theme): Element =
    val tick = useZStream(0L, "ticks")(ZStream.iterate(0L)(_ + 1))
    column(
      text(s"count: ${count.get}"),
      text(s"tick: $tick"),
      buttonZio("bump")(count.updateZio(_ + 10)),
    )

object Counter extends CounterApp
```

### Lifecycle

- `onStart()` captures the current `RenderThread.RenderLoop`, builds `layer` inside a
  runner-lifetime `Scope`, installs `zioBridge`, and forks `onStartZio`. If `layer` fails,
  the cause is reported via `onUnhandledCause` and the app exits cleanly before the first
  frame is drawn.
- `onUnhandledCause(cause)` runs on the render thread for failures and defects escaping
  forked effects. Pure interrupts are ignored. The default displays an error toast.
- `forkZio(effect)` and `forkLatestZio(key)(effect)` fork scoped effects from handlers or
  lifecycle hooks onto `zioBridge` (`forkLatestZio` cancels any prior fiber under `key`).
- `onStop()` clears `zioBridge`, marks the bridge as stopping, and runs `onStopZio` on a ZIO
  worker thread while waiting on the render thread for at most `stopTimeout` (5 seconds by
  default, wall-clock). Because the render thread is waiting during shutdown, `onStopZio`
  must not call `zioBridge` (which throws `IllegalStateException`) and cannot await
  `onRenderThread` or `signal.*Zio` (which interrupt immediately once stopping begins). If
  `stopTimeout` expires — even for an uninterruptible or blocking `onStopZio` — interruption
  is forked asynchronously and shutdown proceeds to close the bridge and restore the terminal.

If you override `onStart` or `onStop` directly, call `super.onStart()` / `super.onStop()`.

## `ZioBridge[+R]`

`ZioBridge[+R]` is covariant in `R` because it supplies the captured `ZEnvironment[R]`, so a
`ZioBridge[MyService]` satisfies `(using ZioBridge[Any])` automatically for signal helpers
and `SubscriptionRef` synchronization:

- `onRenderThread(thunk)` runs inline when already on the owning render loop, or queues
  onto it. If the loop has already retired, the fiber is interrupted instead of hanging.
- `forkScoped(effect)` attaches a child `Scope.Closeable` to the runner scope. Calling
  `cancel()` interrupts the fiber and closes the child scope asynchronously.
- `forkLatest(key)(effect)` cancels any prior fiber running under `key` before starting the
  new one.
- `close()` is idempotent and non-blocking.

## Signals and streams

Import `io.worxbend.tui.zio.*` for render-thread-safe adapters:

- `signal.getZio`, `signal.setZio(value)`, `signal.updateZio(f)`
- `pipeStreamToSignal(stream, target)` and `pipeStreamToSignal(stream, target, onError)` —
  the 3-arg overload routes typed `Throwable` stream failures to `onError: Throwable => Unit`
  **on the render thread** (defects still escape to `ZioBridge.onCause`).
- `pipeStreamDebounced(stream, target, window)` — debounces emissions before writing to
  `target` on the render thread. A 5-arg overload accepts `(retry, onError)`
  (`retry: Schedule[R, Throwable, Any]`, `onError: Throwable => UIO[Unit]`) to report every
  typed `Throwable` failure **on the ZIO fiber thread** (call `bridge.onRenderThread` or
  `signal.*Zio` before mutating UI state; defects still escape to `ZioBridge.onCause`), retry
  according to `retry`, and complete cleanly once retries are exhausted.
- `pipeStreamSampled(stream, target, interval)` — conflates high-frequency streams into a
  single latest-value slot, delivering at most one render-thread write per `interval` and
  flushing the final element on completion. If the sampling ticker stops due to bridge
  shutdown, loop retirement, or a render-queue defect, the stream fiber stops as well rather
  than draining indefinitely. A matching 5-arg overload accepts `(retry, onError)`
  (`retry: Schedule[R, Throwable, Any]`, `onError: Throwable => UIO[Unit]`), flushing the
  latest unsent value on a best-effort basis before running `onError` **on the ZIO fiber
  thread** for typed `Throwable` failures only (call `bridge.onRenderThread` or
  `signal.*Zio` before mutating UI state; defects still escape to `ZioBridge.onCause`),
  retrying according to `retry`, and completing cleanly once retries are exhausted.
- `syncSubscriptionRef(ref, target)` — pushes the current value immediately and forks a
  scoped fiber forwarding `ref.changes` until the enclosing `Scope` closes.
- `syncSubscriptionRefSampled(ref, target, interval)` — pushes the initial value immediately
  and mirrors subsequent changes using conflated sampling over `interval`.

## View-scoped hooks

Built on glyphora's `useEffect`, `useState`, and `useSignal`, following the same hook
ordering rules:

- `useZioEffect(deps*)(effect)` — starts a scoped fiber after paint and cancels it when
  `deps` change or the call site disappears.
- `useZioTask(deps*)(effect)` — returns `Loadable[A]` (`Loading`, `Ready`, `Failed`).
  Changing `deps` resets immediately to `Loading` and interrupts the superseded fiber;
  unmounting interrupts the active fiber and discards late results.
- `useZStream(initial, deps*)(stream)` — updates a call-site `Signal` from `stream` and
  returns its current tracked value.
- `useZStreamSampled(initial, interval, deps*)(stream)` — like `useZStream`, backed by
  `pipeStreamSampled` to avoid render-thread queue saturation under high-frequency streams.
- `useZStreamStatus(deps*)(stream)` — subscribes to `stream` and reports its lifecycle state
  as `StreamStatus[A]` (`Idle`, `Running(latest)`, `Failed(error, latest)`,
  `Completed(latest)`), with `latestOption`, `isRunning`, and `errorOption` helpers. Returns
  `Idle` without evaluating `stream` when the bridge is inactive/stopping; otherwise `stream`
  is evaluated lazily on the forked ZIO fiber, starts in `Running(None)`, preserves the most
  recent emitted value on completion and single non-fatal typed `Throwable` failure (including
  synchronous non-fatal throws during `stream` construction), and interrupts stale fibers on
  `deps` change or unmount. Defects (`Cause.Die`, including `RejectedExecutionException` from
  render-queue saturation), fatal errors (`VirtualMachineError | LinkageError`), and composite
  multi-failure causes route to `ZioBridge.onCause` instead of `StreamStatus.Failed`.

## Prompt workflows (`ZioPrompt`)

`ZioPrompt` wraps `Prompt`'s blocking methods via `ZIO.attemptBlockingCancelable` over a
`PromptSession` layer (`ZioPrompt.live` for the controlling terminal with non-interactive
fallback, `ZioPrompt.scripted(answers, echo)` for tests and unattended runs):

- `text`, `password`, `confirm`, `select`, `multiSelect`, `number`, `path`, `task`, `loader`
- `required` (re-exported `Prompt.required` validator for non-blank input)
- `form[A]` (compile-time `Mirror.ProductOf[A]` derivation, zero reflection) and
  `formOf(spec, validators*)`

Interrupting a prompt fiber requests stop on any active inline prompt render loop and
interrupts the worker thread cleanly, clearing its interrupt flag before returning it to
the blocking pool.

## Subprocess streaming (`ZioProcess`)

`ZioProcess.spawn` (exported from `io.worxbend.tui.zio.*`) starts a scoped
`ProcessBuilder` subprocess using explicit `argv` (never shell-interpolated) and feeds
incrementally decoded UTF-8 output onto the `ZioBridge` render thread in coalesced
batches:

- `ZioProcessConfig`: `command`, `workingDirectory`, `environment`, `inheritEnvironment`,
  `redirectErrorStream`, `chunkSize`, `flushInterval`, `shutdownGrace`,
  `inputQueueCapacity`, and `maxPendingChars` (all validated before spawning).
- `ProcessStatus`: `Running`, `Exited(exitCode)`, and `Terminated(exitCode)`.
- `ZioProcess`: `pid`, `status`, `awaitExit`, bounded non-blocking `send(text)` /
  `sendInput(bytes)`, and idempotent `terminate` (`destroy` → wait `shutdownGrace` →
  `destroyForcibly`).
- Both `spawn(config, target)` overloads accept either `TerminalEmulator` or
  `TerminalViewState`. When `redirectErrorStream` is `false`, stdout and stderr are
  flushed line-atomically per stream so competing output cannot splice mid-line.

## Example

See [`examples/zio-monitor`](https://github.com/worxbend/glyphora/tree/main/examples/zio-monitor)
for a runnable, CI-verified GraalVM `--no-fallback` application using `ZioTuiApp[MonitorService]`,
`syncSubscriptionRefSampled`, `pipeStreamSampled`, `useZStreamSampled`, and `useZStreamStatus`:

```bash
./mill examples.zio-monitor.run
./mill examples.zio-monitor.test
./mill examples.zio-monitor.nativeImage
```

## Running as a ZIO effect

`ZioTui.run(app)` and `ZioTui.runWith(app, backend)` execute a `TuiApp` on ZIO's blocking
pool and return `ZIO[Any, RunnerError, Unit]`. Interrupting the fiber calls
`RenderLoop.requestStop()`, waking the backend so the event loop exits cleanly and runs
normal teardown.

See [Async work & timers](./async-and-timers) for the lower-level `Async` API.
