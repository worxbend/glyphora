package io.worxbend.tui.dsl

import io.worxbend.tui.core.{ColorScheme, Effect, Event, KeyCode, KeyEvent, KeyModifiers, Position, Rect, Size, Widget}
import io.worxbend.tui.runtime.{
  CaptureStdio,
  Cleanup,
  EventOutcome,
  Frame,
  GenerationalScope,
  NonInteractivePolicy,
  Reactive,
  ReactiveScope,
  RunnerConfig,
  RunnerError,
  RunnerHandle,
  Signal,
  TerminalRunner,
}
import io.worxbend.tui.terminal.{
  Backend,
  BackendError,
  ColorDepth,
  HeadlessBackend,
  JLine3Backend,
  PointerShape,
  TaskbarState,
}
import io.worxbend.tui.terminal.MouseCaptureMode
import io.worxbend.tui.terminal.ImageProtocol
import io.worxbend.tui.widgets.{Clipboard, NoticeLevel}

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.control.NonFatal

/** How long a toast lives when the caller does not say. */
private val DefaultToastDuration: FiniteDuration = 3.seconds

/** The application entry point for the declarative DSL.
  *
  * `view` is re-evaluated under a tracking [[ReactiveScope]]: any `Signal` read during the last evaluation schedules a
  * redraw when it changes — state lives in signals, not in an explicitly threaded `State` value.
  *
  * Focus and events: focusable elements form a tab order in depth-first view order; `Tab` / `Shift+Tab` cycle focus and
  * a mouse press focuses the innermost focusable under the pointer; [[focusTo]] and [[clearFocus]] move it from code.
  * Key events start at the focused element and bubble to its ancestors (`true` consumes), then the top screen's
  * `Screen.bindings` merged over the app's [[bindings]] run — see [[activeBindings]]; an unconsumed `Ctrl+P` opens the
  * command palette (when bindings exist) and `Ctrl+C` quits.
  *
  * App services: [[pushScreen]]/[[popScreen]]/[[replaceScreen]]/[[resetScreens]] for modal or full-screen navigation
  * (layers below a modal leave the tab order), with [[currentScreen]]/[[screenDepth]] as reactive reads of where
  * navigation stands, [[notify]] for timed toasts, [[openPalette]] for the fuzzy command palette over the declared
  * bindings. Call [[quit]] from any handler to exit cleanly.
  *
  * Lifecycle: [[onStart]] runs on the render thread before the first frame — start pollers and timers there — and
  * [[onStop]] runs on every exit path, which is where they are cancelled. A screen has the same pair of its own,
  * `Screen.onEnter`/`Screen.onLeave`, for work that belongs to a subtree rather than to the whole app. Between the two,
  * [[requestRedraw]] schedules a frame for state the reactive layer cannot see, such as a plain field of the app's own
  * filled in by a background result (widget states are versioned and watched, and need no such call).
  *
  * Running it: the trait supplies `main`, so `object MyApp extends TuiApp` is already a runnable program. Reach for
  * [[run]] directly only when the app is started from code that owns the process (an existing `main`, a launcher), and
  * for [[runWith]] when a test drives it over a `HeadlessBackend`.
  */
trait TuiApp:

  /** The whole UI, as a function of current state. Re-evaluated whenever a `Signal` it read changes.
    *
    * Both contexts are supplied by the framework on every frame. The [[ReactiveScope]] is what makes a `Signal` read
    * inside the body subscribe the next redraw. The [[Theme]] is this app's own [[theme]], handed in so that a themed
    * helper called from here — `statusBar(bindings)`, `topBar(...)`, `panel(...)` — picks up the override rather than
    * the library default.
    */
  def view(using ReactiveScope, Theme): Element

  def config: RunnerConfig = RunnerConfig()

  /** Whether Alt+arrow keys move focus spatially — to the nearest focusable painted in that direction — once nothing in
    * the tree and no binding claimed them. Off by default, because Alt+arrows are a common app binding and a terminal
    * may reserve them; turn it on for grid-shaped screens (a dashboard of tiles, a keypad).
    */
  def spatialNavigation: Boolean = false

  /** The theme the built-in overlays (toasts, palette), the chrome presets and the themed element factories render
    * with. Overriding it re-themes all of them, because it is handed to [[view]] as a `using` parameter.
    *
    * The default is [[Theme.auto]]: `Theme.Light` on a terminal that reported a light background, `Theme.Dark` on a
    * dark one and on one that could not say, following a live switch where the terminal reports one (mode 2031). An app
    * that returns any other theme pins it and sees none of that; [[colorScheme]] and `lightDark` are still there to
    * read the terminal's answer by hand.
    *
    * Read once per frame, on the render thread, *outside* the tracking scope — so this is a constant for the lifetime
    * of a run unless something else asks for a repaint. An app that switches theme at runtime should back it with a
    * `Signal[Theme]` and read that signal inside `view`:
    *
    * {{{
    * private val palette = Signal(Theme.Dark)
    * override def theme: Theme = palette.peek
    * def view(using ReactiveScope, Theme): Element =
    *   given Theme = palette.get // tracked: flipping the signal repaints, and shadows the handed-in theme
    *   scaffold(statusBar = Some(statusBar(bindings)))(body)
    * }}}
    */
  def theme: Theme = Theme.auto

  /** Optional TCSS-lite [[Stylesheet]] applied during the focus pass beneath explicit inline styles. Read once per
    * frame on the render thread; override or call [[watchStylesheet]] for live hot-reload.
    */
  def stylesheet: Option[Stylesheet] = None

  /** Watches `path` as a theme file (`Theme.parse`), reloads it on a daemon thread onto this run's render loop, and
    * auto-closes the watcher in teardown. Invalid or oversized edits keep the last valid theme and show a warning
    * toast.
    */
  protected final def watchThemeFile(
      path: Path,
      debounce: FiniteDuration = FileReloadWatcher.DefaultDebounce,
  ): Either[String, FileReloadWatcher] =
    startConfigWatcher(
      path = path,
      debounce = debounce,
      label = "Theme",
      applyText = text =>
        Theme.parse(text).map { parsed =>
          watchedTheme.set(Some(parsed))
          requestRedraw()
        },
    )

  /** Watches `path` as a TCSS-lite stylesheet ([[Stylesheet.parse]]), reloads it on a daemon thread onto this run's
    * render loop, and auto-closes the watcher in teardown. Invalid or oversized edits keep the last valid stylesheet
    * and show a warning toast.
    */
  protected final def watchStylesheet(
      path: Path,
      debounce: FiniteDuration = FileReloadWatcher.DefaultDebounce,
  ): Either[String, FileReloadWatcher] =
    startConfigWatcher(
      path = path,
      debounce = debounce,
      label = "Stylesheet",
      applyText = text =>
        Stylesheet.parse(text).left.map(_.head.toString).map { parsed =>
          watchedStylesheet.set(Some(parsed))
          requestRedraw()
        },
    )

  /** Watches `path` as a user keymap (`Keymap.validate` against this app's [[bindings]] and [[frameworkKeys]]), reloads
    * it on a daemon thread onto this run's render loop, and auto-closes the watcher in teardown. Invalid or oversized
    * edits keep the last valid keymap and show a warning toast.
    */
  protected final def watchKeymap(
      path: Path,
      debounce: FiniteDuration = FileReloadWatcher.DefaultDebounce,
  )(using leader: KeyLeader): Either[String, FileReloadWatcher] =
    watchedKeyLeader = leader
    startConfigWatcher(
      path = path,
      debounce = debounce,
      label = "Keymap",
      applyText = text =>
        Keymap.validate(text, bindings, frameworkKeys)(using leader).map { parsed =>
          watchedKeymap.set(Some(parsed))
          requestRedraw()
        },
    )

  private def startConfigWatcher(
      path: Path,
      debounce: FiniteDuration,
      label: String,
      applyText: String => Either[Any, Unit],
  ): Either[String, FileReloadWatcher] =
    def warn(detail: Any): Unit =
      val name = Option(path.getFileName).fold(path.toString)(_.toString)
      notify(s"$label reload failed ($name): $detail", NoticeLevel.Warning)

    def handle(result: Either[String, String]): Unit =
      result match
        case Left(err)   => warn(err)
        case Right(text) =>
          applyText(text) match
            case Right(()) => ()
            case Left(err) => warn(err)

    handle(FileReloadWatcher.readBoundedUtf8(path, FileReloadWatcher.MaxFileBytes))
    val started = FileReloadWatcher.watch(path, handle, debounce = debounce, maxBytes = FileReloadWatcher.MaxFileBytes)
    started match
      case Right(watcher) =>
        val _ = activeWatchers.updateAndGet(_ :+ watcher)
      case Left(err)      =>
        warn(err)
    started

  /** Called once on the render thread, after the terminal is ready and before the first frame is composed.
    *
    * This is the app's "now I am running" seam, and the only correct place to arm repeating background work. `Async`
    * captures the render loop of the thread that calls it, and an app instance is constructed long before any loop
    * exists — so `Async.every(...)` in a constructor or a field initialiser attaches to no loop and its results are
    * discarded forever. Started here, it lands on this run's loop.
    *
    * Calling [[quit]] from here exits before anything is drawn, which is how a start-up check ("no config file", "not a
    * TTY") declines to run at all. Whatever this starts should be stopped in [[onStop]]. Retained screens are inactive
    * here: after this hook returns successfully they re-enter outermost first, before rendering. Screens newly pushed
    * from this hook enter immediately; removing inactive entries calls no screen hook.
    *
    * {{{
    * override def onStart(): Unit = poller = Some(Async.every(5.seconds)(refresh()))
    * override def onStop(): Unit  = poller.foreach(_.cancel())
    * }}}
    */
  def onStart(): Unit = ()

  /** Called once on the way out of [[runWith]], whatever ended the run: [[quit]], an unconsumed `Ctrl+C`, a backend
    * failure, or an event handler that threw. The place to cancel timers, stop pollers, and close whatever [[onStart]]
    * opened — the runtime retires an uncancelled repeating `Async.every` only on its first firing after the owner has
    * closed, so cancelling here is what frees its slot and its scheduler entry at once. It can also run before
    * [[onStart]] when preparation (for example, evaluating [[config]] or [[splash]]) fails, so cleanup must tolerate
    * resources not yet being opened.
    *
    * After the event loop exits, its owner remains registered until cleanup completes. Preparation failure instead
    * installs a temporary registered cleanup owner; signal updates remain render-thread-confined in either case.
    * Terminal services ([[quit]], [[suspend]], [[printAbove]], [[copyToClipboard]]) are already no-ops here. Screen
    * callbacks run first; root subscriptions and clocks, when acquired, are disposed afterwards even if a callback
    * throws.
    *
    * Normal non-fatal runner failures are returned as `RunnerError`, preserving a prior run failure and exposing
    * secondary cleanup failures in `cleanupFailures` (also suppressed on its throwable, when present). A preparation
    * exception, or a throwable escaping the runner, escapes unchanged after cleanup with cleanup failures suppressed on
    * it instead of being converted to `RunnerError`. This hook does not run when backend acquisition fails in
    * [[createBackend]]: [[runWith]] was never reached and there was no owned backend to release.
    */
  def onStop(): Unit = ()

  /** Called on every synthetic tick (requires a `config.tickRate`), on the render thread — the place to advance
    * animation state via `Signal` updates.
    */
  def onTick(): Unit = ()

  /** Called when the terminal window gains or loses focus (terminals with mode-1004 reporting). */
  def onTerminalFocus(focused: Boolean): Unit = ()

  /** Called on the render thread whenever the terminal is resized, before the frame that reflects the new size.
    *
    * A redraw already happens on every resize, and [[terminalSize]] is already updated by the time this runs — this is
    * for the side effects a resize implies, like clamping a scroll offset or re-fetching a differently sized page.
    * Overriding it is not needed to make the view respond to size.
    */
  def onResize(size: Size): Unit = ()

  /** The terminal's current size, as a reactive read: a `view` that branches on it re-evaluates on every resize.
    *
    * {{{
    * def view(using ReactiveScope, Theme): Element =
    *   if terminalSize.width < 80 then column(header, tabbedContent(pages, active))
    *   else row(sidebar.percent(25), detail.fill)
    * }}}
    *
    * This is the whole-terminal size. To branch deeper in the tree without threading it through every builder, use
    * [[Element.responsive]], which resolves against the same size.
    */
  protected final def terminalSize(using scope: ReactiveScope): Size = terminalSizeSignal.get(using scope)

  /** The current [[Breakpoint]] band, as a reactive read — `terminalSize` bucketed by width. */
  protected final def breakpoint(using scope: ReactiveScope): Breakpoint = Breakpoint.of(terminalSize)

  /** Whether the terminal is light or dark, as a reactive read: the capability probe's answer at start-up (OSC 11),
    * then whatever mode 2031 reports. `Unknown` when the terminal could not say — read it as dark, as [[Theme.auto]]
    * does. A view that branches on it recomputes when the terminal flips.
    */
  protected final def colorScheme(using scope: ReactiveScope): ColorScheme = colorSchemeSignal.get(using scope)

  /** [[colorScheme]] read without subscribing — the spelling for [[theme]] and for an event handler, neither of which
    * has a [[ReactiveScope]]. A `theme` override that picks between two palettes by it still follows a live switch,
    * because every frame subscribes to the scheme before it asks for the theme.
    */
  protected final def colorSchemeNow: ColorScheme = colorSchemeSignal.peek

  /** Mirrors `progress` on the terminal's tab or the taskbar (OSC 9;4) until [[clearTaskbarProgress]] — see
    * [[AppServices.taskbarProgress]]. Call it from [[onStart]] or a handler; binding again replaces the source.
    */
  protected final def taskbarProgress(progress: Reactive[Option[Double]]): Unit =
    taskbarSource = Some(scope => TaskbarState.fromProgress(progress.get(using scope)))
    requestRedraw()

  /** [[taskbarProgress]] with the error, indeterminate and paused states — see [[AppServices.taskbarState]]. */
  protected final def taskbarState(state: Reactive[TaskbarState]): Unit =
    taskbarSource = Some(scope => state.get(using scope))
    requestRedraw()

  /** Stops mirroring the bound progress source and clears the indicator. */
  protected final def clearTaskbarProgress(): Unit =
    taskbarSource = None
    showTaskbar(TaskbarState.Cleared)

  /** A toast, plus a desktop notification when the terminal window is unfocused — see [[Notifications.desktop]]. */
  protected final def notifyDesktop(title: String, body: String): Unit =
    notify(if title.isEmpty then body else s"$title: $body")
    if !terminalFocused then activeHandle.get().foreach(_.notifyDesktop(title, body))

  /** Called when an interrupt (`Ctrl+C`, i.e. SIGINT/SIGQUIT) reaches the app.
    *
    * Return `true` to consume it and keep running — the place to ask "really quit?" or cancel in-flight work. The
    * default declines, so the app exits through its normal teardown and the terminal is restored.
    *
    * Note that `Ctrl+C` arrives here as a signal on most terminals, but as an ordinary `Ctrl+C` key event on terminals
    * that speak the kitty keyboard protocol (which reports the key instead of letting the line discipline raise a
    * signal). Both routes end in a clean quit; override this and the `Ctrl+C` binding together if you change that.
    */
  def onInterrupt(): Boolean = false

  /** The app's declared keys (see [[binding]]): consulted for any key event no element consumed, and the source for
    * `statusBar(bindings)` hints, [[helpOverlay]], and the command palette.
    */
  def bindings: KeyBindings = KeyBindings.empty

  /** The keys that will actually fire right now: the top screen's `Screen.bindings` followed by the app's own
    * [[bindings]] — as a reactive read, so a `view` that shows them recomputes when a screen is pushed or popped.
    *
    * This is what a `view` should hand to the chrome — `statusBar(activeBindings)`, `helpOverlay(activeBindings)` —
    * rather than [[bindings]]. Passing the app's own list advertises keys the screen on top may have shadowed and omits
    * the ones that screen added, so the hints disagree with what pressing them does.
    *
    * The screen comes first because `KeyBindings.handle` runs the first binding that matches: a screen key wins over an
    * app key that answers to the same spec, and the app's other keys are still there. When nothing is pushed, this is
    * exactly [[bindings]].
    */
  protected final def activeBindings(using scope: ReactiveScope): KeyBindings =
    merged(screenStack.top(using scope), effectiveAppBindingsTracked(using scope))
      .snapshot(keyModeSignal.get(using scope), pendingKeys.signal.get(using scope).map(_.sequence))

  /** [[activeBindings]] read without subscribing: the spelling for the event path, which must not add a dependency to
    * whatever view happens to be recomputing. Dispatch, the `Ctrl+P` gate and the command palette all read this one
    * accessor, so they cannot disagree about which keys exist.
    */
  private def activeBindingsNow: KeyBindings =
    merged(screenStack.topNow, effectiveAppBindings)
      .snapshot(keyModeSignal.peek, pendingKeys.current.map(_.sequence))

  private def effectiveAppBindings: KeyBindings =
    val base = bindings
    watchedKeymap.peek.fold(base)(km => base.rebindEither(km)(using watchedKeyLeader).getOrElse(base))

  private def effectiveAppBindingsTracked(using scope: ReactiveScope): KeyBindings =
    val base = bindings
    watchedKeymap.get(using scope).fold(base)(km => base.rebindEither(km)(using watchedKeyLeader).getOrElse(base))

  private def effectiveFrameworkKeys: FrameworkKeys =
    val base = frameworkKeys
    watchedKeymap.peek.fold(base)(km => base.rebindEither(km)(using watchedKeyLeader).getOrElse(base))

  /** How long a started key sequence waits for its next key before it is dropped — `g` of `g g` pressed and then
    * nothing. Checked on every tick; a run with no `config.tickRate` borrows ambient ticks while a prefix is pending.
    */
  def sequenceTimeout: FiniteDuration = 1.second

  /** The mode the app's [[bindings]] dispatch in — see `KeyBindings.modes`. Starts at the first declared mode (or
    * `ModeId.Default` for bindings with no modes); a binding switches it with `keyMode.set(ModeId("insert"))`.
    * Render-thread only, like every `Signal`.
    */
  protected final def keyMode: Signal[ModeId] = keyModeSignal

  /** Whether a pending key-sequence prefix shows the [[whichKeyPopup]] of its possible continuations. On by default; it
    * only ever appears in an app whose bindings declare sequences, because only those can leave a prefix pending.
    */
  def whichKey: Boolean = true

  /** Whether the `inspector` framework key (F12 by default) opens the inspector overlay. On by default; `false` turns
    * it off for the whole app — for a shipped binary that does not want the overlay one stray key away — and leaves the
    * key free to reach nothing. `frameworkKeys.unbind(FrameworkKeys.Inspector)` does the same from a keymap.
    */
  def inspector: Boolean = true

  /** The keys the framework handles once nothing else claimed them — focus traversal, the command palette, quit, the
    * modal close — and the PageUp/PageDown step, each rebindable through a user keymap:
    * `override def frameworkKeys = FrameworkKeys.default.rebind(userKeymap)`. Read for every key that reaches that
    * stage, on the render thread.
    */
  def frameworkKeys: FrameworkKeys = FrameworkKeys.default

  /** The labels the framework draws on its own — dialog buttons, the palette's title and placeholder, the help
    * overlay's heading, the wizard's buttons, the inspector's titles, the prompts' hints and glyphs. Override it to
    * translate them: `override def messages: Messages = Messages.Default.withDialogOk("Sí")`.
    *
    * Read once per run, on the thread that called [[runWith]] — the default is whatever [[Messages.scoped]] installed
    * there, [[Messages.Default]] otherwise — and bound on the render thread around every frame and every event.
    */
  def messages: Messages = Messages.active

  /** [[messages]] as this run read it at [[runWith]]; written before the runner starts, read on the render thread. */
  @volatile private var runMessages: Messages = Messages.Default

  private lazy val keyModeSignal: Signal[ModeId] = Signal(bindings.modes.headOption.getOrElse(ModeId.Default))

  /** The screen's bindings followed by the app's, minus any app binding the screen has completely taken over.
    *
    * Dropping the shadowed ones matters because this one list feeds three different consumers. `KeyBindings.handle`
    * runs the first binding that matches, so an app binding every one of whose triggers the screen also declares can
    * never fire while that screen is up. Left in the list it would still be drawn as a status-bar hint and offered as a
    * command-palette row — advertising a key that does nothing, or worse, does the screen's thing instead. An app
    * binding that answers to two keys of which the screen claims only one survives, because its other key still works.
    */
  private def merged(top: Option[Screen], appBindings: KeyBindings): KeyBindings =
    top.fold(appBindings) { screen =>
      val screenBindings = screen.bindings
      if screenBindings.bindings.isEmpty then
        if screenBindings.modes.isEmpty then appBindings else screenBindings.concat(appBindings)
      else
        val claimed  = screenBindings.bindings.flatMap(_.triggers).toSet
        // `triggers.nonEmpty &&` matters: `forall` on an empty sequence answers true, so a command with no keys at all
        // — a palette-only entry, reached by name through Ctrl+P and by nothing else — read as "the screen claimed
        // every one of its keys" and was dropped for as long as any screen was on the stack. A binding with no trigger
        // cannot be shadowed by anything, because there is nothing to shadow.
        val shadowed = (app: KeyBinding) => app.triggers.nonEmpty && app.triggers.forall(claimed.contains)
        screenBindings.concat(appBindings.filter(!shadowed(_)))
    }

  /** An intro screen shown before the first `view` render — see [[SplashScreen]]. Any key skips it. */
  def splash: Option[SplashScreen] = None

  // ---- services ----

  /** Starts a post-render [[Effect]] over the whole frame. Animates on the run's own negotiated tick — the ambient
    * ticker retargets to whatever the composed frame needs, so no `config.tickRate` is required; the effect is dropped
    * once done.
    */
  protected final def runEffect(effect: Effect): Unit =
    effects.start(effect)
    owePlaybackFrame()

  /** Starts a post-render [[Effect]] over the whole frame under `key`, replacing the effect already running under that
    * key — pressing a flash binding twenty times plays one flash, timed from the last press, rather than twenty
    * stacked. Unkeyed effects and effects under other keys are left running.
    */
  protected final def runEffect(key: String, effect: Effect): Unit =
    effects.start(key, effect)
    owePlaybackFrame()

  /** Starts a post-render [[Effect]] under `key` confined to the element declared with `.key(scope)` — flash this
    * panel, dissolve this toast. The effect covers only the rect that node was painted into, looked up on every frame,
    * so it follows the node when the layout moves and paints nothing on a frame the node is not on screen. Starting one
    * turns the host's bounds recording on. `runEffect("flash", fx, scope = "flash")` keys and scopes it by the same
    * name.
    */
  protected final def runEffect(key: String, effect: Effect, scope: String): Unit =
    effects.start(key, effect, scope)
    owePlaybackFrame()

  // the ambient ticker is retargeted after a frame, so an effect started from a timer or an `Async` continuation — where
  // no consumed key paints one — owes one frame before it ticks
  private def owePlaybackFrame(): Unit = requestRedraw()

  /** Pushes a screen; modal screens layer over the current view, full screens replace it.
    *
    * During a run, the screen's `Screen.onEnter` runs immediately afterwards, on the render thread, before the frame
    * that first shows it — after the stack has been written, so a callback that reads [[screenDepthNow]] sees itself on
    * it. Outside a run or during cleanup, only navigation changes; the entry waits for a later successful startup.
    */
  protected final def pushScreen(screen: Screen): Unit = screenStack.push(screen)

  /** Pushes a typed [[Modal]] and guarantees `onResult` runs **at most once**: with `Some(value)` when the modal
    * resolves, or `None` when it cancels, is dismissed via [[Dismissal.Escape]] or [[Dismissal.ClickOutside]], is
    * popped externally, or leaves on teardown.
    */
  protected final def pushModal[A](modal: Modal[A])(onResult: Option[A] => Unit): Unit =
    val bound = modal.bind(screenStack, onResult)
    screenStack.pushWithId(bound.screen, bound.onDiscard)(bound.bindId)

  /** Pops the top screen and, if active, runs its `Screen.onLeave`. No-op on an empty stack. */
  protected final def popScreen(): Unit = screenStack.pop()

  /** Swaps the screen on top for `screen` in a single update.
    *
    * A `popScreen()` followed by a `pushScreen(...)` writes the stack twice, and anything that renders in between — a
    * redraw the pop itself asked for — briefly shows the layer underneath. This writes once, so the swap is one frame.
    * On an empty stack it does the same thing as [[pushScreen]].
    */
  protected final def replaceScreen(screen: Screen): Unit = screenStack.replace(screen)

  /** Unwinds every pushed screen at once, so the app's own [[view]] is what shows again.
    *
    * The one-call way out of a deep drill-down ("home" from four levels in). Already-empty is a silent no-op: a
    * `Signal` set to a value equal to the one it holds notifies nobody, so no redundant frame is scheduled.
    *
    * Every active unwound entry's `Screen.onLeave` runs, innermost first — the same order as popping them one at a
    * time.
    */
  protected final def resetScreens(): Unit = screenStack.reset()

  /** The screen on top, as a reactive read — `None` means the app's own [[view]] is showing.
    *
    * Reading it from `view` subscribes that view to navigation, so a breadcrumb or a title bar recomputes when a screen
    * is pushed or popped.
    */
  protected final def currentScreen(using scope: ReactiveScope): Option[Screen] = screenStack.top

  /** How many screens are stacked over the app's own [[view]] — `0` when none are — as a reactive read.
    *
    * Use this from `view` (a breadcrumb that shows the depth). An event handler has no [[ReactiveScope]] and must not
    * subscribe anything anyway, so it reads [[screenDepthNow]] instead.
    */
  protected final def screenDepth(using scope: ReactiveScope): Int = screenStack.depth

  /** The names of the screens on the stack, outermost first — the sequence a breadcrumb wants — as a reactive read.
    *
    * A screen with no `Screen.label` contributes nothing rather than a blank, so a dialog that never wanted a name does
    * not open a gap in the trail. The app's own [[view]] is not in this list: it is the thing everything else is
    * stacked *on*, and only the application knows what to call it.
    *
    * {{{
    * text(("Home" +: screenLabels).mkString(" > "))
    * }}}
    *
    * There is deliberately no accessor for the screens themselves. Handing out the list would publish the order the
    * stack happens to be stored in, and every use for it that came up — a breadcrumb, a title bar — wants the names.
    */
  protected final def screenLabels(using scope: ReactiveScope): Seq[String] = screenStack.labels

  /** [[screenDepth]] read without subscribing — the spelling for an event handler, which has no [[ReactiveScope]].
    *
    * What it is for: one global `Esc` binding that means "go back a level" while anything is pushed and "quit" at the
    * top, without the app keeping a parallel counter of its own.
    *
    * {{{
    * binding("esc", "back")(if screenDepthNow > 0 then popScreen() else quit())
    * }}}
    */
  protected final def screenDepthNow: Int = screenStack.depthNow

  /** Shows a toast in the top-right corner for `duration`. The run's ambient ticker keeps ticking for as long as a
    * toast is live, so it ages out on its own without a `config.tickRate`.
    */
  protected final def notify(
      message: String,
      level: NoticeLevel = NoticeLevel.Info,
      duration: FiniteDuration = DefaultToastDuration,
  ): Unit =
    toasts.push(message, level, duration)

  protected final def dismissToasts(): Unit = toasts.dismissAll()

  /** This app's cross-cutting services as a value, so helpers written outside the app's own body can use them.
    *
    * Every service — [[notify]], [[pushScreen]], [[quit]] and the rest — is a `protected` method, which means only code
    * inside the app can call it. Handing this out instead lets a helper anywhere take `(using AppServices)` and
    * navigate, notify or ask for a repaint, with no callbacks threaded down from the app. Each member delegates to the
    * app method of the same name, so there is exactly one implementation of every behaviour.
    *
    * It is published as a `given` below, so a call made from any method of this app resolves it with nothing to write;
    * pass it explicitly when the call site is not lexically inside the app. `AppServices` extends [[Notifications]], so
    * a helper that only needs to raise a toast can ask for that narrower type and still be satisfied by this.
    *
    * {{{
    * // in some other file
    * def saveRow(row: Row)(using n: Notifications): Unit = { repository.save(row); n.success("saved") }
    *
    * // in the app
    * binding("ctrl+s", "save")(saveRow(selected))   // resolves `services` on its own
    * }}}
    */
  protected final lazy val services: AppServices = new AppServices:
    def notify(message: String, level: NoticeLevel, duration: FiniteDuration): Unit =
      TuiApp.this.notify(message, level, duration)
    def dismissToasts(): Unit                                                       = TuiApp.this.dismissToasts()
    def pushScreen(screen: Screen): Unit                                            = TuiApp.this.pushScreen(screen)
    override def pushModal[A](modal: Modal[A])(onResult: Option[A] => Unit): Unit   =
      TuiApp.this.pushModal(modal)(onResult)
    def popScreen(): Unit                                                           = TuiApp.this.popScreen()
    override def screenLabels(using scope: ReactiveScope): Seq[String]              = screenStack.labels
    override def replaceScreen(screen: Screen): Unit                                = TuiApp.this.replaceScreen(screen)
    override def screenDepthNow: Int                                                = screenStack.depthNow
    def openPalette(): Unit                                                         = TuiApp.this.openPalette()
    def closePalette(): Unit                                                        = TuiApp.this.closePalette()
    def runEffect(effect: Effect): Unit                                             = TuiApp.this.runEffect(effect)
    def runEffect(key: String, effect: Effect): Unit                                = TuiApp.this.runEffect(key, effect)
    override def runEffect(key: String, effect: Effect, scope: String): Unit        =
      TuiApp.this.runEffect(key, effect, scope)
    def requestRedraw(): Unit                                                       = TuiApp.this.requestRedraw()
    def copyToClipboard(text: String): Unit                                         = TuiApp.this.copyToClipboard(text)
    def quit(): Unit                                                                = TuiApp.this.quit()
    def editExternally(initial: String, suffix: String): Option[String]             =
      ExternalEditor.edit(ExternalEditor.command(editorEnvironment), initial, suffix, body => suspend(body))
    def openInEditor(path: Path, line: Option[Int]): Unit                           =
      ExternalEditor.open(ExternalEditor.command(editorEnvironment), path, line, body => suspend(body))
    def desktop(title: String, body: String): Unit                = TuiApp.this.notifyDesktop(title, body)
    def colorScheme: Reactive[ColorScheme]                        = colorSchemeSignal
    def taskbarProgress(progress: Reactive[Option[Double]]): Unit = TuiApp.this.taskbarProgress(progress)
    def taskbarState(state: Reactive[TaskbarState]): Unit         = TuiApp.this.taskbarState(state)
    def clearTaskbarProgress(): Unit                              = TuiApp.this.clearTaskbarProgress()
    override def clipboard: Clipboard                             = appClipboard
    def keyMode: Signal[ModeId]                                   = keyModeSignal

  /** Just this app's toast stack, for a helper that notifies and does nothing else. The same object as [[services]]. */
  protected final def notifications: Notifications = services

  protected final given AppServices = services

  /** Opens the fuzzy command palette over the declared [[bindings]]. */
  protected final def openPalette(): Unit = palette.open()

  protected final def closePalette(): Unit = palette.close()

  /** Requests a clean exit; safe to call from event handlers. No-op when the app is not running. */
  protected final def quit(): Unit =
    activeHandle.get().foreach(_.quit())

  /** Schedules one frame. No-op when the app is not running.
    *
    * Most state does not need this. A `Signal` write already invalidates the view that read it, an event handler that
    * returns `true` already asks for a repaint, and a caller-owned widget state painted on the last frame — every one
    * is [[io.worxbend.tui.core.Versioned]] — is watched, so a mutation of it on the render thread is drawn too. What
    * needs it is state nothing watches: a plain field of the app's own that the view reads, mutated outside the event
    * path:
    *
    * {{{
    * Async.run(fetchCount()) { count =>
    *   lastCount = count // a plain var, not a Signal
    *   requestRedraw()
    * }
    * }}}
    *
    * Call it on the render thread — which every `Async` continuation, timer body and event handler already is.
    */
  protected final def requestRedraw(): Unit =
    activeHandle.get().foreach(_.requestRedraw())

  /** Public focus-by-key seam for embeddings and tests, without a pointer press or activation. Call on this app's
    * render thread (`pilot.readOnRenderThread(app.focusKey("search"))` in a test). Returns false for absent, disabled
    * or inert targets and when the app is stopped; a successful move requests the next frame before subsequent input is
    * delivered. The caller owns ordering with that frame.
    */
  final def focusKey(key: String): Boolean =
    if activeFocus.get().isEmpty then false
    else
      RenderThread.checkRenderThread()
      focusTo(key)

  /** Moves keyboard focus to the focusable declared with `.key(name)`, and asks for the frame that shows it.
    *
    * This is the imperative half of focus, next to the `Tab` traversal and click-to-focus the framework does by itself.
    * What needs it: a form that failed validation putting the cursor back on the offending field, a list row selection
    * handing focus to the detail pane beside it, a dialog that opens with the cursor already in its search box.
    *
    * {{{
    * input(email).key("email")                     // in the view
    * if !emailIsValid then focusTo("email")        // in a handler
    * }}}
    *
    * Answers `false`, and changes nothing, when no focusable with that key was in the frame the app last rendered — the
    * element lives in a branch the view did not render, the key is misspelt, or the app is not running. The key is then
    * *remembered*, so focus follows that element across later renders even when the tree changes shape.
    *
    * Call it on the render thread, which every event handler, timer body and `Async` continuation already is.
    */
  protected final def focusTo(key: String): Boolean =
    activeFocus.get().exists { tracker =>
      val moved = tracker.focusToKey(key)
      if moved then requestRedraw()
      moved
    }

  /** Drops focus entirely: no element renders focused, and keys go past the tree straight to the app's [[bindings]]
    * until `Tab`, a mouse press or [[focusTo]] puts focus back. `Tab` from here lands on the first focusable and
    * `Shift+Tab` on the last.
    *
    * Useful when a view enters a mode where element-level keys would be in the way — a "press any key to continue"
    * state, or a global search overlay whose keys must not be eaten by whatever happened to be focused. No-op when the
    * app is not running.
    */
  protected final def clearFocus(): Unit =
    activeFocus.get().foreach { tracker =>
      tracker.clearFocus()
      requestRedraw()
    }

  /** The `.key(name)` of the element that currently holds focus — `None` when it is unkeyed, nothing is focusable,
    * focus was cleared, or the app is not running. Read without subscribing, for an event handler.
    */
  protected final def focusedKey: Option[String] =
    activeFocus.get().flatMap(_.focusedKey)

  /** How the element declared with `.key(key)` is announced — see [[ElementHost.accessibleLabel]]: `button Save,
    * disabled`. `None` when no element on the last frame carried the key or the app is not running. Render-thread only.
    */
  final def accessibleLabel(key: String): Option[String] =
    activeHost.get().flatMap(_.accessibleLabel(key))

  /** Where the element declared with `.key(key)` was painted on the last frame: its rect in the frame's coordinates,
    * mapped out of any `scrollView` it sits in, so a test clicks it without knowing the layout —
    * `pilot.click(app.boundsOf("save").get)`. `None` when no element on the last frame carried the key, when it was
    * scrolled entirely out of view, or when the app is not running.
    *
    * Public rather than `protected` like [[focusTo]], because its caller is the test *outside* the app. It is also the
    * opt-in: bounds are recorded on every frame of a headless run already, and the first call from an app on a real
    * terminal switches recording on for the frames that follow, so the second call answers.
    *
    * Readable from the test thread once the frame has been observed as drawn (`pilot.waitForIdle()` first): the answer
    * is the last *published* frame's record, never the paint in progress.
    */
  final def boundsOf(key: String): Option[Rect] =
    boundsRequested = true
    activeHost.get().flatMap(_.boundsOf(key))

  /** Copies `text` to the system clipboard via OSC 52. Best-effort — terminals without OSC 52 support ignore it, and it
    * is a no-op when the app is not running.
    */
  protected final def copyToClipboard(text: String): Unit =
    activeHandle.get().foreach(_.copyToClipboard(text))

  /** Hands the terminal to `body` — leaving the app's alternate screen and raw mode — then restores the UI and forces a
    * full repaint. The place to launch an external program like `$EDITOR` or a shell. Call from an event handler.
    */
  protected final def suspend(body: => Unit): Unit =
    activeHandle.get().foreach(_.suspend(body))

  /** Where `editExternally` and `openInEditor` read `VISUAL` and `EDITOR` from: the process environment, unless a test
    * or a host embedding the app points them at an editor of its own choosing.
    */
  protected def editorEnvironment: Map[String, String] = sys.env

  /** Prints `lines` into the terminal scrollback above the live UI (durable after the app exits) — a `tea.Println`
    * equivalent for surfacing occasional log output. Call from an event handler.
    */
  protected final def printAbove(lines: String*): Unit =
    activeHandle.get().foreach(_.printAbove(lines))

  /** [[printAbove]] with styling: draws a block `height` rows tall and inserts *that* into the scrollback above the
    * live UI, so a durable line can carry colour, bold and hyperlinks.
    *
    * `printAbove` emits plain text — the backend strips control sequences out of what it is given, which is the right
    * thing to do with strings of unknown provenance and also means an inserted line can never be styled. Here the app
    * draws instead: `widget` receives a buffer as wide as the terminal and `height` rows tall, and whatever it paints
    * becomes permanent output above the UI. Call it from an event handler, like `printAbove`.
    *
    * Curried so the call site reads as a block:
    * {{{
    * insertBefore(1) { (area, buffer) =>
    *   buffer.setString(area.x, area.y, "done: config written", Style.Default.withFg(Color.Green).bold)
    * }
    * }}}
    *
    * A `height` of zero or less inserts nothing.
    */
  protected final def insertBefore(height: Int)(widget: Widget): Unit =
    activeHandle.get().foreach(_.insertBefore(height, widget))

  // ---- entry points ----

  /** The program entry point, so `object MyApp extends TuiApp` runs as-is — no hand-written `main` needed.
    *
    * A failed run reports on standard error and exits non-zero: standard *output* is where the UI was just drawn, and a
    * process that could not start its own terminal has not succeeded.
    */
  final def main(args: Array[String]): Unit =
    val _ = args // the shell hands these over; a TuiApp reads its own configuration from its members
    run() match
      case Right(_)    => ()
      case Left(error) =>
        System.err.println(s"glyphora: ${error.message}")
        sys.exit(1)

  /** How many colors [[createBackend]] tells the default JLine backend it may use.
    *
    * Defaults to sniffing the environment (`NO_COLOR`, `CLICOLOR_FORCE`, `COLORTERM`, `TERM`). Override it to pin a
    * palette — `ColorDepth.Ansi16` is how you check that a theme still reads on a sixteen-color terminal without
    * finding one. Read once per [[run]], on the thread that called it.
    */
  protected def colorDepth: ColorDepth = ColorDepth.detect()

  /** Whether every frame is painted with debug borders: each container outlined dimly, each child a `row` or `column`
    * laid out to zero cells marked in red. Read once, from `GLYPHORA_DEBUG_LAYOUT=1` by default; override it to switch
    * the borders on from code (a test, a `--debug-layout` flag).
    */
  protected def debugLayout: Boolean = DebugLayout.enabled(sys.env)

  /** Opens the terminal [[run]] will draw on. JLine on the process's controlling terminal by default.
    *
    * Override it to substitute another [[Backend]] — a recording backend, a remote one, a `HeadlessBackend` wired to
    * something other than a test — and the app keeps its `main` and its `run()`. Everything else about the app is
    * unchanged, because [[runWith]] is what actually runs the loop and it takes whatever backend it is handed. Called
    * once per `run()`, before any rendering starts.
    */
  protected def createBackend(): Either[BackendError, Backend] = JLine3Backend.create(colorDepth = colorDepth)

  /** Where this run prints when the process has no terminal to be interactive on, or `None` when it has one.
    *
    * Consulted by [[run]] only when `config.nonInteractive` is not [[NonInteractivePolicy.Fail]] — the default never
    * asks, so an app that has not opted in behaves exactly as before and the environment is not even read. The default
    * answer is `Some(PrintTarget.detect())` when [[Console.isNonInteractive]] says so (standard output is not a
    * terminal, or `CI` is set): the frame is composed at `COLUMNS`×`LINES` (80×24 when unset), encoded at the colour
    * depth [[Console.detectedColors]] resolves, and written to standard output.
    *
    * Override it to decide for yourself: `None` forces the interactive path whatever the environment looks like;
    * `Some(PrintTarget(size, colors, sink))` is how a test captures what a no-TTY run prints. Read once per [[run]], on
    * the calling thread.
    */
  protected def printTarget: Option[PrintTarget] =
    Option.when(Console.isNonInteractive())(PrintTarget.detect())

  /** Runs on the terminal [[createBackend]] opens — or, under a [[NonInteractivePolicy]] other than `Fail` in a process
    * [[printTarget]] says has no terminal, drives the app once without one and prints what it composed. Blocks until
    * the app quits.
    */
  final def run(): Either[RunnerError, Unit] =
    nonInteractiveRun() match
      case Some(result) => result
      case None         =>
        createBackend() match
          case Left(error)    => Left(RunnerError.Backend(error))
          case Right(backend) => runWith(backend)

  /** The print-mode branch of [[run]]: `Some(result)` when a policy other than `Fail` applies and [[printTarget]] names
    * a target, `None` to take the terminal path.
    */
  private def nonInteractiveRun(): Option[Either[RunnerError, Unit]] =
    // `config` is the app's own and may throw. A throwing one is left for the interactive path to evaluate, because
    // that path owns the preparation-failure contract — the backend is closed and `onStop` runs exactly once
    // (`TuiAppLifecycleSpec`) — and a second policy for the same failure would be one too many.
    val policy =
      try config.nonInteractive
      catch case NonFatal(_) => NonInteractivePolicy.Fail
    if policy.output == NonInteractivePolicy.Fail then None
    else printTarget.map(target => runPrinting(policy, target))

  /** Drives the app over a [[PrintBackend]] at the target's size and writes what the policy asks for. The run ends on
    * the loop's first wait for input — see [[PrintBackend]] — so `onStart`, the first frame and synchronously queued
    * work are what gets printed.
    */
  private def runPrinting(policy: NonInteractivePolicy, target: PrintTarget): Either[RunnerError, Unit] =
    val printer = FramePrinter(policy, target.colors, target.write)
    val backend = PrintBackend(target.size, printer.frame, () => quit(), policy.idleTimeout)
    val result  = runWith(backend)
    printer.finish()
    result

  /** Runs over an explicit backend — how headless tests drive a `TuiApp`.
    *
    * Everything this sets up lives in one [[RunState]], and every stage below is handed that state explicitly rather
    * than closing over it, so the four-stage key precedence the trait's Scaladoc promises is four named methods.
    *
    * `nanoTime` is the clock the whole run times itself against — the intro player, the effect and toast stacks, and
    * the runner's own tick schedule all read it — so a test can hand in a hand-moved clock such as
    * `testsupport.ManualClock.reading` and step every timed feature without waiting out wall-clock durations. It
    * defaults to the system clock.
    *
    * After preparation and terminal setup: [[onStart]] on the render thread, re-entry of retained inactive screens,
    * then frames and events until something ends the loop. Teardown deactivates screens before [[onStop]], even on
    * failure, but retains navigation for the next run. See [[onStop]] for preparation-failure cleanup.
    */
  final def runWith(backend: Backend, nanoTime: () => Long = () => System.nanoTime()): Either[RunnerError, Unit] =
    val (runConfig, run, scope) =
      try
        val intro     = splash
        // read once: `config` is overridable, so the runner, tick decision and resize path must agree
        val runConfig = config
        runMessages = messages
        val run       = RunState(SplashPlayer(intro, nanoTime), runConfig)
        // the toast and effect stacks outlive a single run and reach this clock through RunClock
        runClock.use(nanoTime)
        run.host.clock = nanoTime
        val scope     = ReactiveScope.generational(() => run.invalidated = true)
        run.runnerTicks = runConfig.tickRate.isDefined
        (runConfig, run, scope)
      catch
        case error: Throwable =>
          // Ownership starts at entry, before any user override is evaluated. Preserve its escaping throwable while
          // releasing the backend and callbacks even when no configured runner could be constructed.
          TerminalRunner.cleanupBeforeStart(
            backend,
            error,
            () => Messages.scoped(runMessages)(Cleanup.all(() => leaveRemainingScreens(), () => onStop())),
          )
          throw error
    TerminalRunner(
      backend,
      // the app default for stdio: a `println` lands above the UI rather than on it. Only a config that left the field
      // unset takes it, so `RunnerConfig(tickRate = …)` keeps the capture and `.withCaptureStdio(CaptureStdio.Off)`
      // is how an app declines it
      withStdioDefault(runConfig, backend),
      nanoTime,
      // a widget state painted last frame and mutated since — a background write — invalidates the view the way a
      // signal write does; polled first so the flag read after it already counts the invalidation
      redrawRequested = () => run.host.pollStates() || run.invalidated,
      onStop = () => stopRun(run, scope),
    ).run(
      handle => startRun(run, handle, backend, runConfig, nanoTime),
      (event, handle) => Messages.scoped(runMessages)(handleEvent(event, run, handle)),
      frame => Messages.scoped(runMessages)(renderFrame(frame, run, scope)),
    )

  /** The start stage, on the render thread once the terminal is dressed: publishes this run's handle, focus and host,
    * attaches the loop's animation clocks, applies what the backend probe established, resets the per-run terminal
    * state, then runs [[onStart]] and re-enters retained screens.
    */
  private def startRun(
      run: RunState,
      handle: RunnerHandle,
      backend: Backend,
      runConfig: RunnerConfig,
      nanoTime: () => Long,
  ): Unit =
    activeHandle.set(Some(handle))
    // published for the same reason and with the same lifetime as the handle: `focusTo`/`clearFocus` are called
    // from app code that cannot see this run's `RunState`, and must be inert once the run is over
    activeFocus.set(Some(run.tracker))
    activeHost.set(Some(run.host))
    // per-node bounds cost a wrapper per node per frame, so they are recorded only where something reads them: a
    // headless run (a test, which is what `boundsOf` exists for), an app that has asked once, and — switched on
    // frame by frame in `effectiveView` — a modal that closes on a click outside it
    run.host.recordBounds = boundsRequested || recordsBoundsByDefault(backend)
    // a headless run is a test: the element-tree snapshot and the a11y lint read every node, so it records them all
    run.host.recordAllBounds = recordsBoundsByDefault(backend)
    // a mouse-capturing app has taken the terminal's own selection away, so it selects text itself
    run.host.textSelection = runConfig.mouseCapture
    // on the render thread, and while this run is still registered on it: the clock this app's animations read
    // is the one belonging to this loop, and the exit path in `stopRun` can no longer resolve it for itself
    run.renderLoop = Some(AnimationClock.attachToCurrentLoop())
    // the same loop's `animateTo` motions sample this run's clock and ask this run for their frames
    SignalMotion.attachToCurrentLoop(nanoTime, () => requestRedraw())
    // what the probe established, before the first frame: a `Theme.auto` first frame is already the right one
    colorSchemeSignal.set(backend.capabilities.colorScheme)
    // and the picture protocol, so `pixelImage` encodes for it off the render thread from the first frame
    run.host.imageProtocol = ImageProtocol.select(backend.capabilities)
    shownPointer = PointerShape.Default
    motionRequested = false
    shownTaskbar = TaskbarState.Cleared
    terminalFocused = true
    screenStack.beginRun()
    Messages.scoped(runMessages) {
      onStart()
      screenStack.enterRemaining()
    }

  /** `config` with the app's stdio-capture default applied. Backends that do not own process stdio ([[PrintBackend]],
    * `StreamBackend`, and any other backend overriding `Backend.usesProcessStdio` to `false`) default to
    * `CaptureStdio.Off`, so a session never hijacks the JVM's global `System.out`/`System.err`.
    */
  private def withStdioDefault(config: RunnerConfig, backend: Backend): RunnerConfig =
    if !backend.usesProcessStdio then config.captureStdio.fold(config.withCaptureStdio(CaptureStdio.Off))(_ => config)
    else config.captureStdio.fold(config.withCaptureStdio(CaptureStdio.PrintAbove))(_ => config)

  /** Releases all run-owned resources while the runner is still registered. Terminal services become inert first;
    * screen callbacks precede app cleanup, and framework releases cannot be skipped by a callback failure.
    */
  private def stopRun(run: RunState, scope: GenerationalScope): Unit =
    activeHandle.set(None)
    activeFocus.set(None)
    activeHost.set(None)
    Cleanup.all(
      () => ambientTicker.cancel(run),
      () => closeWatchers(),
      () => Messages.scoped(runMessages)(leaveRemainingScreens()),
      () => Messages.scoped(runMessages)(onStop()),
      () => closeWatchers(),
      // the view's hooks: running effects are cancelled and in-flight `useTask`s closed with their app
      () => run.host.reset(),
      () => scope.dispose(),
      () => run.renderLoop.foreach(AnimationClock.releaseLoop),
      () => run.renderLoop.foreach(SignalMotion.releaseLoop),
    )

  private def closeWatchers(): Unit =
    val watchers = activeWatchers.getAndSet(Vector.empty)
    watchers.foreach { watcher =>
      try watcher.close()
      catch case NonFatal(_) => ()
    }

  /** Runs `Screen.onLeave` for active entries still on the stack when a run ends, innermost first, so every attempted
    * `onEnter` is matched exactly once however the run finished. Inactive retained entries owe no cleanup.
    *
    * It deliberately does not clear the stack: per-instance state survives repeated runs. Each callback is attempted on
    * the registered owner; the first failure carries the later failures as suppressed exceptions.
    */
  private def leaveRemainingScreens(): Unit = screenStack.leaveAll()

  // ---- the loop ----

  /** Composes one frame: publish the size the view branches on, then either the intro or the reconciled view tree. */
  private def renderFrame(frame: Frame, run: RunState, scope: GenerationalScope): Unit =
    // the frame's area is what is actually about to be painted, so it — not the last resize event — is the size
    // the view branches on. Published before `invalidated` is cleared: the write invalidates the *previous*
    // generation's subscribers, and letting that survive into this frame would schedule a redundant redraw.
    val frameSize = Size(frame.area.width, frame.area.height)
    terminalSizeSignal.set(frameSize)
    run.invalidated = false
    if run.splash.isActive then run.splash.render(frame)
    else
      scope.beginGeneration()
      // the demand is rebuilt from what *this* frame renders, so an animation that has just gone off screen stops
      // costing ticks as soon as the frame without it is composed
      AnimationClock.beginFrame()
      // a modal that closes on a click outside reads where its dialog was painted, so the frame that first shows it
      // already records — the host's own demand detection would only switch recording on for the frame after
      if !run.host.recordBounds && modalClosesOnClickOutside then run.host.recordBounds = true
      // an effect scoped to an element resolves that element's rect from this very frame's bounds
      if !run.host.recordBounds && effects.hasScoped then run.host.recordBounds = true
      // the inspector reads the bounds of the frame it is painted over, so that frame has to record them
      if inspectorMode != InspectorMode.Off || debugLayoutOn then run.host.enableFullBoundsRecording()
      // inside the generation, so a `Theme.auto` frame subscribes to the colour scheme and a mode 2031 report repaints
      val resolved         = resolvedTheme(using scope)
      val activeStylesheet = watchedStylesheet.get(using scope).orElse(stylesheet).getOrElse(Stylesheet.Empty)
      run.host.renderComposed(
        frame,
        resolved,
        effectiveView(resolved)(using scope),
        () => syncFocusLayers(run),
        activeStylesheet,
      )(using scope)
      effects.applyTo(frame, key => run.host.bounds.current.boundsOf(key))
      paintInspector(frame, run)
      syncTaskbar(using scope)
      syncMouseMotion(run)
    // asked after either branch: an intro is an animation like any other, and it is what a run with no configured
    // `tickRate` borrows ticks for. Borrowing through this negotiation rather than through the runner's tick rate is
    // what lets the loan end when the intro does.
    ambientTicker.retarget(run)

  /** Moves focus into a layer that has just appeared, or back out of one that has gone, before the frame is reconciled.
    *
    * A layer is a pushed [[Screen]] or the open command palette. Both remove everything beneath them from the tab
    * order, so the set of focusables changes completely — and `reconcile` on its own would merely clamp the old index
    * into the new, much shorter range. Opening a three-field dialog while the app's fifth control was focused would
    * land the cursor on the dialog's *last* field rather than its first, and closing it again would leave focus
    * wherever the clamp had dropped it rather than where the user left it.
    *
    * Ordered entry IDs preserve unchanged ancestry and retire a changed suffix. An open palette remains visible when
    * navigation underneath changes, but its focus frame starts fresh over the new screen. Its query is retained.
    *
    * Reads through `peek` rather than `get`: this is bookkeeping about the frame, and subscribing it would make every
    * frame depend on the navigation signal whether or not the view looked at it.
    */
  private def syncFocusLayers(run: RunState): Unit =
    val now = screenStack.layerSnapshotNow(palette.isOpenNow, palette.activationIdNow)
    if !(now eq run.layers) then
      now.reconcile(run.layers, run.tracker)
      run.layers = now

  /** The runner's single event entry point: dispatches one event and answers whether the frame must be redrawn.
    *
    * "Redrawn" is the union of two independent reasons: an element or binding consumed the event and said so, or the
    * dispatch wrote a `Signal` the last view read, which `run.invalidated` records. Either one owes a frame.
    *
    * [[Event.Interrupt]] is the exception, and deliberately does not fold `invalidated` in. There the runner reads the
    * answer as "did the app consume Ctrl+C?", so a signal that happened to change while declining the interrupt must
    * not be mistaken for consuming it — that would leave Ctrl+C not quitting. See [[EventOutcome]].
    */
  private def handleEvent(event: Event, run: RunState, handle: RunnerHandle): EventOutcome =
    activeHandle.set(Some(handle))
    AppClipboard.during(appClipboard)(dispatchEvent(event, run, handle))

  /** The text-entry nodes' clipboard: OSC 52 out, plus the in-app paste buffer `Ctrl+V` reads — see
    * [[AppServices.clipboard]].
    */
  private lazy val appClipboard: Clipboard = new Clipboard:
    private var copied: Option[String] = None
    def copy(text: String): Unit       =
      copied = Some(text)
      copyToClipboard(text)
    def paste(): Option[String]        = copied

  private def dispatchEvent(event: Event, run: RunState, handle: RunnerHandle): EventOutcome =
    val redraw = event match
      case Event.Key(key)                   => handleKey(key, run, handle) || run.invalidated
      case Event.Mouse(mouse)               =>
        val consumed = run.host.dispatchMouse(mouse)
        followPointer(run, mouse.position, handle)
        val moved    = inspectedPointer.forall(_ != mouse.position)
        inspectedPointer = Some(mouse.position)
        consumed || run.invalidated || (moved && inspectorMode != InspectorMode.Off)
      // Releases reach the focused element's own `.onKeyRelease` and stop there. They deliberately do not bubble on
      // to `bindings`: a binding names a press, so firing it again on the way up would run every chord twice.
      case Event.KeyRelease(key)            => run.host.dispatchKeyRelease(key) || run.invalidated
      case Event.Paste(text)                =>
        val consumed = run.host.dispatchPaste(text)
        consumed || run.invalidated
      case Event.FocusGained                =>
        terminalFocused = true
        onTerminalFocus(true)
        run.invalidated
      case Event.FocusLost                  =>
        terminalFocused = false
        val cancelled = run.host.cancelPointerGestures()
        onTerminalFocus(false)
        cancelled || run.invalidated
      // a mode 2031 report: the terminal flipped between light and dark under the app. The signal write is what owes
      // the frame — a `Theme.auto` view read it and recomputes; a view that never looked is left alone.
      case Event.ColorSchemeChanged(scheme) =>
        colorSchemeSignal.set(scheme)
        run.invalidated
      case Event.Interrupt                  => onInterrupt()
      // Deliberately routed nowhere. The runner is stopping the loop whatever this answers, so handing the end of the
      // stream to the focused element would only invite a handler to redraw a frame nobody will see; an app that wants
      // to act on it overrides `handleEvent` itself. `false`: no repaint is owed.
      case Event.EndOfInput                 => false
      case Event.Resize(size)               =>
        // the render pass sets this too, from the frame it is about to draw; doing it here as well means an
        // `onResize` override — and anything it calls — already peeks the new size rather than the previous frame's.
        // What is published is the app's own area, not the terminal's: an inline app owns the bottom few rows, so the
        // two differ in height, and the frame about to be composed publishes the area. Writing the terminal size here
        // let an `onResize` — and any view recomputed from it — lay itself out for a height it does not have. The
        // viewport comes from `run.config` — the one read of the overridable `config` this run made — not a fresh one.
        val area = run.config.viewport.areaIn(size)
        terminalSizeSignal.set(Size(area.width, area.height))
        onResize(size)
        true
      case Event.Tick                       => handleTick(run) | pendingKeys.expire(sequenceTimeout)
    if redraw then EventOutcome.Redraw else EventOutcome.Ignored

  private def handleTick(run: RunState): Boolean =
    // before user code, so an `onTick` that reads the clock sees this tick's value rather than the last one's
    AnimationClock.advance()
    SignalMotion.step()
    toasts.age()
    onTick()
    val splashJustFinished  = run.splash.advance()
    val effectsJustFinished = effects.prune()
    val tooltipDue          = run.host.tooltips.hasDue(run.host.clock())
    run.invalidated || !effects.isEmpty || run.splash.isActive || splashJustFinished || effectsJustFinished ||
    tooltipDue

  private def handleKey(key: KeyEvent, run: RunState, handle: RunnerHandle): Boolean =
    if run.splash.isActive then
      run.splash.skip() // any key skips the intro; it never reaches the view
      true
    else routeKey(key, run, handle)

  /** Focused element first, then its ancestors, then the top screen's bindings merged over the app's, then the host
    * selection/group navigation, then the framework's own keys. Capture handlers run before the focused path; an active
    * drag's Escape cancellation is also offered before that path.
    */
  private def routeKey(key: KeyEvent, run: RunState, handle: RunnerHandle): Boolean =
    val _ = pendingKeys.expire(sequenceTimeout)
    if key.code == KeyCode.Escape && key.modifiers.isEmpty && run.host.cancelDrag() then
      pendingKeys.clear()
      true
    else
      pendingKeys.current match
        case Some(prefix) => continueSequence(prefix, key, run, handle)
        case None         => routeFresh(key, run, handle)

  /** A key arriving while a sequence is pending goes to the sequence first — the user has started typing a binding, so
    * the focused element does not get to swallow the rest of it. The app's bindings are tried first, then the framework
    * keys bound to sequences. A key that continues nothing drops the prefix; `Esc` is consumed as the cancel, anything
    * else is routed afresh as if no prefix had been typed — so a key typed into a focused text input while a prefix
    * waits still reaches the input.
    */
  private def continueSequence(prefix: PendingPrefix, key: KeyEvent, run: RunState, handle: RunnerHandle): Boolean =
    activeBindingsNow.dispatch(prefix.keys, key) match
      case KeyMatch.Fired         =>
        pendingKeys.clear()
        true
      case KeyMatch.Pending(keys) =>
        pendingKeys.start(keys)
        true
      case KeyMatch.NoMatch       =>
        val typed = prefix.keys :+ key
        val keys  = effectiveFrameworkKeys
        if keys.continues(typed) then
          pendingKeys.start(typed)
          true
        else
          pendingKeys.clear()
          frameworkAction(keys.completes(_, typed), run, handle)
            .getOrElse(key.code == KeyCode.Escape || routeFresh(key, run, handle))

  private def routeFresh(key: KeyEvent, run: RunState, handle: RunnerHandle): Boolean =
    val keys     = effectiveFrameworkKeys
    val consumed = FrameworkKeys.current.withValue(keys)(run.host.dispatchTreeKey(key))
    val bound    = !consumed && !palette.isOpenNow && dispatchBinding(key)
    if consumed || bound || run.host.dispatchNavigationKey(key) then true else handleFrameworkKey(key, run, handle)

  /** A key no element consumed, offered to the bindings: it fires one, or starts a sequence and waits. */
  private def dispatchBinding(key: KeyEvent): Boolean =
    activeBindingsNow.dispatch(Vector.empty, key) match
      case KeyMatch.Fired         => true
      case KeyMatch.Pending(keys) =>
        pendingKeys.start(keys)
        true
      case KeyMatch.NoMatch       => false

  /** The last stage: the keys the framework reserves for itself once nothing else claimed the event — `Tab` /
    * `Shift+Tab` focus traversal, `Ctrl+P` for the command palette, `Ctrl+C` to quit, and `Esc` when the modal on top
    * of the stack asked to be closed by it (see `Screen.dismissal`). A key that starts a framework key bound to a
    * sequence waits for the rest under the same pending prefix the app's bindings use.
    *
    * `Esc` is handled here, last, and not earlier, so that an element or a key binding that wants `Esc` for itself
    * still gets it: a text field leaving its editing mode consumes the key long before the event reaches this method.
    *
    * Answers `true` only when focus actually moved, because that is the one outcome here that changes the next frame
    * without going through a signal; opening the palette and quitting each schedule their own redraw.
    */
  private def handleFrameworkKey(key: KeyEvent, run: RunState, handle: RunnerHandle): Boolean =
    val keys = effectiveFrameworkKeys
    frameworkAction(keys.fires(_, key), run, handle).getOrElse {
      if keys.continues(Vector(key)) then
        pendingKeys.start(Vector(key))
        true
      else if spatialNavigation && key.modifiers == KeyModifiers.Alt then
        SpatialDirection.of(key.code).exists(run.tracker.focusInDirection)
      else false
    }

  /** The framework action whose key `fired` says was typed — one key through `fires`, a whole sequence through
    * `completes` — with whether the frame changed, or `None` when no framework key matched. `copy-selection` is always
    * consumed before quit, including when no selection shows: a copy chord must never fall through to Ctrl+C.
    */
  private def frameworkAction(fired: KeySequence => Boolean, run: RunState, handle: RunnerHandle): Option[Boolean] =
    val keys    = effectiveFrameworkKeys
    val tracker = run.tracker
    if fired(keys.copySelection) then
      val _ = run.host.copySelection()
      Some(true)
    else if fired(keys.focusPrevious) then Some(tracker.focusPrevious())
    else if fired(keys.focusNext) then Some(tracker.focusNext())
    else if fired(keys.commandPalette) && activeBindingsNow.bindings.nonEmpty && !palette.isOpenNow then
      openPalette()
      Some(false)
    else if fired(keys.quit) then
      handle.quit()
      Some(false)
    else if fired(keys.closeModal) && run.host.cancelDrag() then Some(true)
    else if fired(keys.closeModal) && topScreenClosesOnEscape then
      popScreen()
      Some(false)
    else if inspector && fired(keys.inspector) then
      inspectorMode = inspectorMode.next
      Some(true)
    else None

  /** Whether the screen on top of the stack is a modal that asked to be closed by `Esc`.
    *
    * Reads the stack with `peek` rather than `get`: this runs from the event loop, not from a view evaluation, so
    * subscribing here would attach a dependency to whatever view happened to be recomputing.
    */
  private def topScreenClosesOnEscape: Boolean = screenStack.closesOnEscape

  /** Whether any modal on the stack asked to be closed by a click outside it — read with `peek`, from the render pass,
    * for the reason [[topScreenClosesOnEscape]] gives.
    */
  private def modalClosesOnClickOutside: Boolean =
    screenStack.entriesNow.exists((_, screen) =>
      screen.presentation == Presentation.Modal && screen.dismissal.byClickOutside
    )

  /** [[theme]] with an auto theme ([[Theme.isAuto]]) resolved against the terminal's colour scheme; any other theme is
    * returned as is. Reading the scheme through `scope` is what subscribes a frame to a later mode 2031 report.
    */
  private def resolvedTheme(using scope: ReactiveScope): Theme =
    // subscribed before `theme` is asked and whether or not it answers `auto`, so an override that reads
    // `colorSchemeNow` to choose between two palettes of its own is repainted by a mode 2031 report too
    val scheme     = colorSchemeSignal.get(using scope)
    val configured = watchedTheme.get(using scope).getOrElse(theme)
    configured.resolve(scheme)

  /** The debug-border overlay and then the F12 overlay over the frame just composed — see [[Inspector]]. Painted after
    * effects, so it is never dissolved.
    */
  private def paintInspector(frame: Frame, run: RunState): Unit =
    if debugLayoutOn then frame.renderWidget(DebugLayout.overlay(run.host), frame.area)
    if inspectorMode != InspectorMode.Off then
      frame.renderWidget(Inspector.overlay(run.host, inspectorMode, inspectedPointer), frame.area)

  /** Pushes the bound progress source's current value to the taskbar when it differs from what is showing. Read under
    * `scope`, so a change to the source schedules the frame that pushes it.
    */
  private def syncTaskbar(using scope: ReactiveScope): Unit =
    taskbarSource.foreach(source => showTaskbar(source(scope)))

  /** Hands `state` to the backend when it is not what the taskbar already shows. */
  private def showTaskbar(state: TaskbarState): Unit =
    if state != shownTaskbar then
      activeHandle.get().foreach(_.setTaskbarState(state))
      shownTaskbar = state

  /** Upgrades a run with mouse capture to all-motion tracking the first frame that contains a hover or pressed cue or
    * an explicit pointer shape, so `.hoverStyle` works without the app configuring anything. Once per run, and never
    * for an app that left mouse capture off: turning the mouse on would take the terminal's own text selection away.
    */
  private def syncMouseMotion(run: RunState): Unit =
    if !motionRequested && run.host.wantsMouseMotion && run.config.mouse == MouseCaptureMode.Buttons then
      motionRequested = true
      activeHandle.get().foreach(_.setMouseCaptureMode(MouseCaptureMode.AllMotion))

  /** Asks the terminal for the pointer the last frame wants at `position`, when it differs from the one showing.
    *
    * Pointer shape is terminal state, so the backend is told only on a change: a mouse moving across one button costs
    * one OSC 22, not one per cell.
    */
  private def followPointer(run: RunState, position: Position, handle: RunnerHandle): Unit =
    val wanted = run.host.pointerShapeAt(position)
    if wanted != shownPointer then
      handle.setPointerShape(wanted)
      shownPointer = wanted

  /** The composed view: base -> screens -> palette -> toasts.
    *
    * The theme is resolved once here and passed *into* `view` and every screen's `view` as a `using` argument, not
    * merely installed as a given around the call — a given installed here is lexically scoped to this method and would
    * not be in scope inside an app's own `view` body.
    */
  private def effectiveView(resolved: Theme)(using scope: ReactiveScope): Element =
    given Theme      = resolved
    val entries      = screenStack.entries
    val firstVisible = entries.lastIndexWhere(_._2.presentation == Presentation.Full)
    if firstVisible == 0 then ViewState.current.retainCoveredScreens(ViewState.BaseScreenIds)
    else if firstVisible > 0 then
      // Only the last full page and the modals above it can paint. Preserve eager hook slots below it without
      // evaluating their builders; responsive hooks in discarded trees still follow the ordinary sweep contract.
      val covered = new Array[Long](firstVisible + 1)
      covered(0) = 0L
      var i       = 0
      while i < firstVisible do
        covered(i + 1) = entries(i)._1
        i += 1
      ViewState.current.retainCoveredScreens(covered)
    val base         =
      if firstVisible < 0 then ViewState.current.screen(0L)(view)
      else Element.text("")
    val visible      = if firstVisible < 0 then entries else entries.drop(firstVisible)
    val withScreens  = visible.foldLeft(base) { case (below, (id, screen)) =>
      val content = ViewState.current.screen(id)(screen.view)
      screen.presentation match
        case Presentation.Modal =>
          // a modal that closes on a click outside is wrapped in the backdrop that notices such a click; the layer
          // underneath stays inert either way, so nothing down there sees the press
          val top =
            if screen.dismissal.byClickOutside then dismissibleOverlay(content)(() => popScreen())
            else content
          Element.layers(FocusPass.suppressFocus(below), top)
        case Presentation.Full  => content
    }
    val withPalette  =
      if palette.isOpen then Element.layers(FocusPass.suppressFocus(withScreens), palette.element)
      else withScreens
    val withWhichKey =
      // the tracked read of the pending prefix is the subscription that brings the popup up; the merged bindings —
      // a user `bindings` call plus its validation — are built only on the frames that can actually show it
      if whichKey && pendingKeys.signal.get(using scope).isDefined then
        whichKeyPopup(activeBindings, terminalSizeSignal.peek).fold(withPalette)(Element.layers(withPalette, _))
      else withPalette
    toasts.overlay(terminalSizeSignal.peek.width) match
      case Some(stack) => Element.layers(withWhichKey, stack)
      case None        => withWhichKey

  // ---- per-instance state ----

  /** The size the last frame was drawn at. Zero until the first render publishes the real one — nothing can observe
    * that gap through [[terminalSize]], which is only readable from `view`.
    */
  private val terminalSizeSignal: Signal[Size] = Signal(Size(0, 0))

  /** The terminal's colour scheme: what the capability probe established at start-up, then whatever mode 2031 reports
    * afterwards. `Unknown` until a run publishes the probe's answer, which every reader takes as dark.
    */
  private val colorSchemeSignal: Signal[ColorScheme] = Signal(ColorScheme.Unknown)

  /** Hot-reloaded config overrides set by [[watchThemeFile]], [[watchStylesheet]], and [[watchKeymap]]. */
  private val watchedTheme: Signal[Option[Theme]]                        = Signal(None)
  private val watchedStylesheet: Signal[Option[Stylesheet]]              = Signal(None)
  private val watchedKeymap: Signal[Option[Map[BindingId, KeySequence]]] = Signal(None)
  @volatile private var watchedKeyLeader: KeyLeader                      = KeyLeader.default
  private val activeWatchers: AtomicReference[Vector[FileReloadWatcher]] = AtomicReference(Vector.empty)

  /** [[debugLayout]], asked once per app instance rather than once per frame. */
  private lazy val debugLayoutOn: Boolean = debugLayout

  /** Which inspector overlay the `inspector` framework key has cycled to, and the last pointer position it saw. Both
    * render-thread only.
    */
  private var inspectorMode: InspectorMode       = InspectorMode.Off
  private var inspectedPointer: Option[Position] = None

  // Terminal-state bookkeeping for the modern OSC set, written only on the render thread and reset at the start of every
  // run: the pointer shape and taskbar progress the terminal was last told, the bound progress source, and whether the
  // terminal window has focus (true until the terminal says otherwise, since a terminal without focus reporting never
  // says anything).
  private var shownPointer: PointerShape                           = PointerShape.Default
  private var shownTaskbar: TaskbarState                           = TaskbarState.Cleared
  private var taskbarSource: Option[ReactiveScope => TaskbarState] = None
  private var terminalFocused: Boolean                             = true

  /** Whether this run already asked for all-motion tracking — see `syncMouseMotion`. Render thread only. */
  private var motionRequested: Boolean = false

  // Everything below is per-instance state written only from the render thread (event handlers, the render lambda, and
  // the app's own callbacks all run there). None of it is reset by `runWith`, so running the same instance a second
  // time keeps whatever the first run left behind — a screen still on the stack, an effect still running.
  // Screen activation is separate: retained entries re-enter only after the next onStart completes.
  private val runClock: RunClock       = RunClock()
  private val screenStack: ScreenStack = ScreenStack()
  private val toasts: ToastStack       = ToastStack(runClock.now)
  private val palette: CommandPalette  = CommandPalette(() => activeBindingsNow)
  private val effects: EffectStack     = EffectStack(runClock.now)
  private val pendingKeys: PendingKeys = PendingKeys(runClock.now)
  private val ambientTicker            =
    AmbientTicker(effects, toasts, () => requestRedraw(), pendingKeys, () => sequenceTimeout)
  private val activeHandle             = AtomicReference[Option[RunnerHandle]](None)

  /** The running invocation's focus tracker, so [[focusTo]] and [[clearFocus]] can reach it. `None` outside a run,
    * which is what makes both of them no-ops rather than failures when the app is not running.
    */
  private val activeFocus = AtomicReference[Option[FocusTracker]](None)

  /** The running invocation's host, so [[boundsOf]] can reach its bounds recorder; `None` outside a run. */
  private val activeHost = AtomicReference[Option[ElementHost]](None)

  /** The running invocation's host for [[ElementTreeSnapshot]], which prints its decorated tree; `None` outside a run.
    */
  private[dsl] def currentHost: Option[ElementHost] = activeHost.get()

  /** The screen on top of the stack, read with `peek`, for [[A11yLint]]. Render-thread only. */
  private[dsl] def topScreenNow: Option[Screen] = screenStack.topNow

  /** Whether [[boundsOf]] has ever been called on this app — the sticky half of the opt-in, so a run started after the
    * call records from its first frame. Written from whichever thread asked, read on the render thread at run start.
    */
  @volatile private var boundsRequested: Boolean = false

  /** A headless backend is a test, and a test is what `boundsOf` is for; a terminal pays for the wrappers only once
    * something asks.
    */
  private def recordsBoundsByDefault(backend: Backend): Boolean =
    backend match
      case _: HeadlessBackend => true
      case _                  => false

/** Companion of every [[TuiApp]]: holds the accessibility audit `pilot.a11yReport(app)` finds for any app type, because
  * a type's implicit scope includes the companions of its base traits.
  */
object TuiApp:

  /** The lint `tui-test`'s `Pilot.a11yReport` runs on a `TuiApp` — see [[A11yLint]]. */
  given a11yAudit: io.worxbend.tui.runtime.A11yAudit[TuiApp] = A11yLint.audit
