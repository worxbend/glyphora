package io.worxbend.tui.runtime

import io.worxbend.tui.terminal.MouseCaptureMode

import java.nio.file.Path
import scala.concurrent.duration.FiniteDuration

/** Runner configuration: an optional tick rate (synthetic [[io.worxbend.tui.core.Event.Tick Event.Tick]]s for
  * animation) and whether to capture mouse events.
  *
  * `tickRate` is a [[scala.concurrent.duration.FiniteDuration FiniteDuration]] rather than a `Duration` on purpose: "no
  * ticks" is spelled `None`, and every infinite `Duration` is a runtime failure waiting to happen —
  * `Duration.Inf.toNanos` throws, so `RunnerConfig(tickRate = Some(Duration.Inf))`, a plausible spelling of "never
  * tick", used to type-check and then kill the render loop on its first iteration.
  *
  * `onTaskError` decides what happens when a body queued onto the render thread (an [[Async]] continuation, a timer
  * body) throws. `None` — the default — accumulates them and returns them from [[Runner.run]] as
  * [[RunnerError.QueuedTask]] once the app exits: the first throwable, the total count, and the later throwables
  * attached to the first as suppressed exceptions. Installing a handler takes reporting over instead: it is called as
  * each failure happens, and `run` then returns `Right` unless the backend itself failed. Either way the loop survives
  * the failing body and the bodies queued behind it still run — but only as long as the reporting itself does not
  * throw. A handler that throws is not isolated: it unwinds out of the drain, abandoning the bodies queued behind it,
  * and out of [[Runner.run]]. Keep a handler total.
  *
  * `onFrame`, when set, is called on the render thread immediately after each frame has been flushed, with a snapshot
  * of what was flushed — see [[CompletedFrame]]. It is what gives a *production* app the frame capture that until now
  * only tests could get through `HeadlessBackend.lastDrawn`: an "export the screen" command, a frame attached to a bug
  * report, a periodic sample. `None`, the default, costs nothing at all — no snapshot is taken. A body that throws is
  * not absorbed: like the render function it ends the loop as [[RunnerError.Handler]], because a second isolation
  * policy for frame observers would be one policy too many to reason about. For bounded off-thread sampling, pass a
  * caller-owned [[LatestFrameObserver]]; snapshot creation and admission still happen synchronously.
  *
  * `onFrameTiming` opts into elapsed phase measurements — see [[FrameTiming]]. It runs synchronously after successful
  * composition, draw, observation and cursor placement, on the render thread. Keep it short: it is not itself timed,
  * and a throwable ends the loop as [[RunnerError.Handler]]. `None` adds no profiling clock reads or timing records.
  * Timing alone takes no snapshots; only `onFrame` enables those.
  *
  * `keyEventTypes` asks the terminal to report key *releases* as well as presses, which reaches the app as
  * [[io.worxbend.tui.core.Event.KeyRelease Event.KeyRelease]]. It is off by default because it doubles the input volume
  * for every keystroke and an app that ignores releases gains nothing for the traffic, and it is best-effort even when
  * on: only a terminal speaking the kitty keyboard protocol can report a release at all, so an app must treat releases
  * as an enrichment rather than as the event a feature depends on.
  *
  * `viewport` decides how much of the terminal the run owns — the whole alternate screen (the default), or a strip of
  * rows at the bottom of the primary screen that leaves the shell's own output visible above it. See [[Viewport]].
  *
  * `captureStdio` decides what happens to `System.out`/`System.err` while the run owns the terminal — see
  * [[CaptureStdio]]. `None`, the default, leaves the decision to whoever owns the runner: a bare [[TerminalRunner]]
  * captures nothing, while `TuiApp` captures into `printAbove`. Set it explicitly —
  * `withCaptureStdio(CaptureStdio.Off)` — to overrule that host default.
  *
  * `recording`, when set, writes every flushed frame of the run to that file as an asciicast v2 recording — see
  * [[AsciicastRecorder]]. The runner opens the file before it touches the terminal (a path that cannot be opened ends
  * `run` with [[RunnerError.Handler]] and the terminal untouched), records synchronously after each flush alongside any
  * `onFrame` observer, and closes it during teardown. `None`, the default, records nothing — unless the JVM was started
  * with `-Dglyphora.record=<file>`, which names the file for a run whose configuration did not; the configuration wins
  * when both are set.
  *
  * `nonInteractive` says what a run does when the process has no terminal to be interactive on — standard output is not
  * a TTY, or `CI` is set. See [[NonInteractivePolicy]]; the default, [[NonInteractivePolicy.Fail]], is the behaviour
  * every release before 0.20.0 had, and the one the CI smoke test of every example relies on.
  *
  * `devToolsSocket`, when set, opens an opt-in private Unix domain socket via [[DevToolsSink]]. The runner
  * automatically publishes `frame_timing` and `event` NDJSON records (with `KeyCode.Char` payloads redacted); `focus`
  * and `log` records require explicit calls to [[DevToolsSink.emitFocus]] and [[DevToolsSink.emitLog]]. `None`, the
  * default, opens nothing — unless `GLYPHORA_DEVTOOLS_SOCKET` names a socket path; the configuration wins when both are
  * set.
  *
  * An immutable value with a private constructor: build one from [[RunnerConfig.Default]] (or the companion `apply`)
  * and the `with*` methods, each of which returns a new configuration. The two Booleans and every `Option` come as a
  * pair — `withMouseCapture`/`withoutMouseCapture`, `withTickRate(d)`/`withoutTickRate` — so a call site reads as a
  * sentence rather than a `true`. Equality and `hashCode` are structural over every field, with one caveat the type
  * system forces: `onTaskError`, `onFrame` and `onFrameTiming` hold functions, which compare by reference — two
  * configurations built from the same handler instance are equal, two built from separately written lambdas with the
  * same body are not — exactly as they did when this was a `case class`. `toString` lists only the fields that differ
  * from the default, so the common configuration prints as one short line.
  */
final class RunnerConfig private (
    val tickRate: Option[FiniteDuration],
    val mouse: MouseCaptureMode,
    val onTaskError: Option[RenderTaskErrorHandler],
    val onFrame: Option[CompletedFrame => Unit],
    val viewport: Viewport,
    val keyEventTypes: Boolean,
    val onFrameTiming: Option[FrameTiming => Unit],
    val captureStdio: Option[CaptureStdio],
    val recording: Option[Path],
    val nonInteractive: NonInteractivePolicy,
    val devToolsSocket: Option[Path],
):

  /** Synthetic [[io.worxbend.tui.core.Event.Tick Event.Tick]]s every `rate` — the whole-app clock for animation; see
    * the class notes on why the type is `FiniteDuration`.
    */
  def withTickRate(rate: FiniteDuration): RunnerConfig = updated(tickRate = Some(rate))

  /** No synthetic ticks at all: the loop blocks on input for its default poll between events. The default. */
  def withoutTickRate: RunnerConfig = updated(tickRate = None)

  /** How much mouse traffic the terminal is asked to report — see
    * [[io.worxbend.tui.terminal.MouseCaptureMode MouseCaptureMode]]. Reports reach the app as
    * [[io.worxbend.tui.core.Event.Mouse Event.Mouse]];
    * [[io.worxbend.tui.terminal.MouseCaptureMode.AllMotion MouseCaptureMode.AllMotion]] is what delivers
    * [[io.worxbend.tui.core.MouseEventKind.Moved]] and so hover. A DSL `TuiApp` running with
    * [[io.worxbend.tui.terminal.MouseCaptureMode.Buttons MouseCaptureMode.Buttons]] upgrades itself to `AllMotion` the
    * first time a frame asks for a hover cue, so asking for `AllMotion` here is for an app that wants hover from the
    * very first frame, or drives its own loop.
    */
  def withMouse(mode: MouseCaptureMode): RunnerConfig = updated(mouse = mode)

  /** Asks the terminal to report mouse buttons, the wheel and drags — `withMouse(MouseCaptureMode.Buttons)`. */
  def withMouseCapture: RunnerConfig = updated(mouse = MouseCaptureMode.Buttons)

  /** Leaves mouse reporting off — `withMouse(MouseCaptureMode.Off)`. The default. */
  def withoutMouseCapture: RunnerConfig = updated(mouse = MouseCaptureMode.Off)

  /** Whether the terminal is asked to report the mouse at all: [[mouse]] is anything but
    * [[io.worxbend.tui.terminal.MouseCaptureMode.Off MouseCaptureMode.Off]].
    */
  def mouseCapture: Boolean = mouse != MouseCaptureMode.Off

  /** Takes over the reporting of queued-body failures as they happen — see the class notes for what that changes about
    * what `run` returns, and keep the handler total.
    */
  def withOnTaskError(handler: RenderTaskErrorHandler): RunnerConfig = updated(onTaskError = Some(handler))

  /** Back to accumulating queued-body failures and returning them as [[RunnerError.QueuedTask]]. The default. */
  def withoutOnTaskError: RunnerConfig = updated(onTaskError = None)

  /** Observes every flushed frame on the render thread — see [[CompletedFrame]] and the class notes on cost and on a
    * throwing observer.
    */
  def withOnFrame(observer: CompletedFrame => Unit): RunnerConfig = updated(onFrame = Some(observer))

  /** No frame observation, and no snapshot taken. The default. */
  def withoutOnFrame: RunnerConfig = updated(onFrame = None)

  /** How much of the terminal the run owns — see [[Viewport]]. */
  def withViewport(viewport: Viewport): RunnerConfig = updated(viewport = viewport)

  /** Asks the terminal to report key releases as well as presses, as
    * [[io.worxbend.tui.core.Event.KeyRelease Event.KeyRelease]] — best-effort, see the class notes.
    */
  def withKeyEventTypes: RunnerConfig = updated(keyEventTypes = true)

  /** Key presses only. The default. */
  def withoutKeyEventTypes: RunnerConfig = updated(keyEventTypes = false)

  /** Opts into elapsed phase measurements per frame — see [[FrameTiming]]. */
  def withOnFrameTiming(observer: FrameTiming => Unit): RunnerConfig = updated(onFrameTiming = Some(observer))

  /** No phase timing, and no profiling clock reads. The default. */
  def withoutOnFrameTiming: RunnerConfig = updated(onFrameTiming = None)

  /** What to do with `System.out`/`System.err` during the run — see [[CaptureStdio]] and the class notes. */
  def withCaptureStdio(mode: CaptureStdio): RunnerConfig = updated(captureStdio = Some(mode))

  /** Back to the host's default: nothing for a bare runner, `printAbove` under `TuiApp`. The default. */
  def withoutCaptureStdio: RunnerConfig = updated(captureStdio = None)

  /** Records every flushed frame of the run to `path` as asciicast v2 — see the class notes and [[AsciicastRecorder]].
    */
  def withRecording(path: Path): RunnerConfig = updated(recording = Some(path))

  /** No recording from the configuration (`-Dglyphora.record` may still name one). The default. */
  def withoutRecording: RunnerConfig = updated(recording = None)

  /** What a run does without a terminal to be interactive on — see [[NonInteractivePolicy]]. */
  def withNonInteractive(policy: NonInteractivePolicy): RunnerConfig = updated(nonInteractive = policy)

  /** Publishes opt-in out-of-band NDJSON telemetry to a private Unix domain socket at `path` — see [[DevToolsSink]]. */
  def withDevToolsSocket(path: Path): RunnerConfig = updated(devToolsSocket = Some(path))

  /** No DevTools socket from the configuration (`GLYPHORA_DEVTOOLS_SOCKET` may still name one). The default. */
  def withoutDevToolsSocket: RunnerConfig = updated(devToolsSocket = None)

  private def updated(
      tickRate: Option[FiniteDuration] = tickRate,
      mouse: MouseCaptureMode = mouse,
      onTaskError: Option[RenderTaskErrorHandler] = onTaskError,
      onFrame: Option[CompletedFrame => Unit] = onFrame,
      viewport: Viewport = viewport,
      keyEventTypes: Boolean = keyEventTypes,
      onFrameTiming: Option[FrameTiming => Unit] = onFrameTiming,
      captureStdio: Option[CaptureStdio] = captureStdio,
      recording: Option[Path] = recording,
      nonInteractive: NonInteractivePolicy = nonInteractive,
      devToolsSocket: Option[Path] = devToolsSocket,
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      mouse,
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      recording,
      nonInteractive,
      devToolsSocket,
    )

  /** Structural over every field; the three function-valued fields compare by reference (see the class notes). */
  override def equals(other: Any): Boolean =
    other match
      case that: RunnerConfig =>
        (this eq that) ||
        (mouse == that.mouse && keyEventTypes == that.keyEventTypes && tickRate == that.tickRate &&
          viewport == that.viewport && onTaskError == that.onTaskError && onFrame == that.onFrame &&
          onFrameTiming == that.onFrameTiming && captureStdio == that.captureStdio && recording == that.recording &&
          nonInteractive == that.nonInteractive && devToolsSocket == that.devToolsSocket)
      case _                  => false

  override def hashCode(): Int =
    var hash = tickRate.hashCode()
    hash = 31 * hash + mouse.hashCode()
    hash = 31 * hash + onTaskError.hashCode()
    hash = 31 * hash + onFrame.hashCode()
    hash = 31 * hash + viewport.hashCode()
    hash = 31 * hash + keyEventTypes.hashCode()
    hash = 31 * hash + onFrameTiming.hashCode()
    hash = 31 * hash + captureStdio.hashCode()
    hash = 31 * hash + recording.hashCode()
    hash = 31 * hash + nonInteractive.hashCode()
    31 * hash + devToolsSocket.hashCode()

  /** Only the fields that differ from [[RunnerConfig.Default]], so the common configuration prints as one short line; a
    * function field prints as `<installed>`, a lambda having no readable text of its own.
    */
  override def toString: String =
    val fields = List(
      Option.when(tickRate.nonEmpty)(s"tickRate=$tickRate"),
      Option.when(mouseCapture)(s"mouse=$mouse"),
      Option.when(onTaskError.nonEmpty)("onTaskError=<installed>"),
      Option.when(onFrame.nonEmpty)("onFrame=<installed>"),
      Option.when(viewport != Viewport.Fullscreen)(s"viewport=$viewport"),
      Option.when(keyEventTypes)("keyEventTypes=true"),
      Option.when(onFrameTiming.nonEmpty)("onFrameTiming=<installed>"),
      captureStdio.map(mode => s"captureStdio=$mode"),
      recording.map(path => s"recording=$path"),
      Option.when(nonInteractive != NonInteractivePolicy.Fail)(s"nonInteractive=$nonInteractive"),
      devToolsSocket.map(path => s"devToolsSocket=$path"),
    ).flatten
    if fields.isEmpty then "RunnerConfig.Default" else fields.mkString("RunnerConfig(", ", ", ")")

object RunnerConfig:

  /** A configuration from its fields, every one defaulting to off — `RunnerConfig(tickRate = Some(d))` is
    * `RunnerConfig.Default.withTickRate(d)`.
    *
    * This is a construction convenience, not the compatibility surface. Adding a field changes its descriptor and
    * renumbers its default-argument getters, so a consumer compiled against `RunnerConfig(tickRate = …)` still fails
    * with `NoSuchMethodError` on the next field until it recompiles; at that growth the previous arity is kept as a
    * plain default-free overload so compiled callers keep working. Code that must survive a new field without
    * recompiling starts from [[Default]] and builds with the `with*` methods.
    */
  def apply(
      tickRate: Option[FiniteDuration] = None,
      mouse: MouseCaptureMode = MouseCaptureMode.Off,
      onTaskError: Option[RenderTaskErrorHandler] = None,
      onFrame: Option[CompletedFrame => Unit] = None,
      viewport: Viewport = Viewport.Fullscreen,
      keyEventTypes: Boolean = false,
      onFrameTiming: Option[FrameTiming => Unit] = None,
      captureStdio: Option[CaptureStdio] = None,
      recording: Option[Path] = None,
      nonInteractive: NonInteractivePolicy = NonInteractivePolicy.Fail,
      devToolsSocket: Option[Path] = None,
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      mouse,
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      recording,
      nonInteractive,
      devToolsSocket,
    )

  /** The ten-field arity `apply` had before `devToolsSocket` was added, kept default-free so code compiled against it
    * keeps working — the policy the `apply` above documents.
    */
  def apply(
      tickRate: Option[FiniteDuration],
      mouse: MouseCaptureMode,
      onTaskError: Option[RenderTaskErrorHandler],
      onFrame: Option[CompletedFrame => Unit],
      viewport: Viewport,
      keyEventTypes: Boolean,
      onFrameTiming: Option[FrameTiming => Unit],
      captureStdio: Option[CaptureStdio],
      recording: Option[Path],
      nonInteractive: NonInteractivePolicy,
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      mouse,
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      recording,
      nonInteractive,
      None,
    )

  /** The ten-field arity `apply` had while mouse capture was a Boolean, kept default-free so code compiled against it
    * keeps working — the policy the `apply` above documents. `mouseCapture = true` is
    * [[io.worxbend.tui.terminal.MouseCaptureMode.Buttons MouseCaptureMode.Buttons]].
    */
  def apply(
      tickRate: Option[FiniteDuration],
      mouseCapture: Boolean,
      onTaskError: Option[RenderTaskErrorHandler],
      onFrame: Option[CompletedFrame => Unit],
      viewport: Viewport,
      keyEventTypes: Boolean,
      onFrameTiming: Option[FrameTiming => Unit],
      captureStdio: Option[CaptureStdio],
      recording: Option[Path],
      nonInteractive: NonInteractivePolicy,
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      buttonsWhen(mouseCapture),
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      recording,
      nonInteractive,
      None,
    )

  /** The nine-field arity `apply` had before `nonInteractive` was added, kept default-free so code compiled against it
    * keeps working — the policy the `apply` above documents.
    */
  def apply(
      tickRate: Option[FiniteDuration],
      mouseCapture: Boolean,
      onTaskError: Option[RenderTaskErrorHandler],
      onFrame: Option[CompletedFrame => Unit],
      viewport: Viewport,
      keyEventTypes: Boolean,
      onFrameTiming: Option[FrameTiming => Unit],
      captureStdio: Option[CaptureStdio],
      recording: Option[Path],
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      buttonsWhen(mouseCapture),
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      recording,
      NonInteractivePolicy.Fail,
      None,
    )

  /** The eight-field arity `apply` had before `recording` and `nonInteractive` were added, kept default-free so code
    * compiled against it keeps working — the policy the `apply` above documents.
    */
  def apply(
      tickRate: Option[FiniteDuration],
      mouseCapture: Boolean,
      onTaskError: Option[RenderTaskErrorHandler],
      onFrame: Option[CompletedFrame => Unit],
      viewport: Viewport,
      keyEventTypes: Boolean,
      onFrameTiming: Option[FrameTiming => Unit],
      captureStdio: Option[CaptureStdio],
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      buttonsWhen(mouseCapture),
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      captureStdio,
      None,
      NonInteractivePolicy.Fail,
      None,
    )

  /** The seven-field arity `apply` had before `captureStdio`, `recording` and `nonInteractive` were added, kept
    * default-free so code compiled against it keeps working — the policy the `apply` above documents.
    */
  def apply(
      tickRate: Option[FiniteDuration],
      mouseCapture: Boolean,
      onTaskError: Option[RenderTaskErrorHandler],
      onFrame: Option[CompletedFrame => Unit],
      viewport: Viewport,
      keyEventTypes: Boolean,
      onFrameTiming: Option[FrameTiming => Unit],
  ): RunnerConfig =
    new RunnerConfig(
      tickRate,
      buttonsWhen(mouseCapture),
      onTaskError,
      onFrame,
      viewport,
      keyEventTypes,
      onFrameTiming,
      None,
      None,
      NonInteractivePolicy.Fail,
      None,
    )

  /** What a kept Boolean `mouseCapture` meant: button reporting when `true`, nothing when `false`. */
  private def buttonsWhen(mouseCapture: Boolean): MouseCaptureMode =
    if mouseCapture then MouseCaptureMode.Buttons else MouseCaptureMode.Off

  /** Full screen, no ticks, no mouse or key-release reporting, no observers: what `RunnerConfig()` builds and where
    * every `with*` chain starts.
    */
  val Default: RunnerConfig = RunnerConfig()
