# Changelog

All eight `com.worxbend::tui-*` artifacts share one version. Before 1.0, a minor release may break
source compatibility; every break is listed under **Breaking** with a pointer to its migration
note in [Versioning & releases](website/docs/versioning.md).

## 0.22.0

### Added

- New optional published module `com.worxbend::tui-zio` (`io.worxbend.tui.zio`) providing first-class ZIO 2 integration:
  - `ZioBridge[+R]` with render-thread marshalling (`onRenderThread`), scoped background fibers (`forkScoped`), key-based cancellation (`forkLatest`), and non-blocking `close()`.
  - `ZioSignals`: `getZio`, `setZio`, and `updateZio` extensions on `Signal[A]`, plus `pipeStreamToSignal` (2-arg and 3-arg with `onError`), `pipeStreamDebounced` (3-arg and 5-arg retry/`onError` overload), `pipeStreamSampled` (conflated latest-value coalescing flushing the final element on completion, plus 5-arg retry/`onError` overload), `syncSubscriptionRef`, and `syncSubscriptionRefSampled`.
  - `ZioHooks`: `useZioEffect`, `useZioTask` (interrupting stale fibers on `deps` change and unmount), `useZStream`, `useZStreamSampled`, and `useZStreamStatus` returning `StreamStatus[A]` (`Idle`, `Running(latest)`, `Failed(error, latest)`, `Completed(latest)` with `latestOption`, `isRunning`, and `errorOption` helpers, sharing `sameDeps`).
  - `ZioPrompt`: blocking `Prompt` wrappers via `ZIO.attemptBlockingCancelable` over `ZLayer[Any, Nothing, PromptSession]` (`live` and `scripted` layers) with compile-time `inline def form[A]` via `Mirror.ProductOf[A]` (zero reflection).
  - `examples/zio-monitor`: first CI-verified `tui-zio` GraalVM `--no-fallback` example demonstrating `ZioTuiApp[MonitorService]`, `syncSubscriptionRefSampled`, `pipeStreamSampled`, `useZStreamSampled`, and `useZStreamStatus`.
  - `ZioTuiApp[R]` / `SimpleZioTuiApp` with managed `ZLayer` lifecycle, `onStartZio` / `onStopZio`, `onUnhandledCause`, and `forkZio` / `forkLatestZio` / `bindingZio` / `buttonZio` helpers.
  - `ZioTui.run` and `ZioTui.runWith` running a `TuiApp` on the blocking pool with clean fiber-interruption teardown.
  - `ZioProcess`, `ZioProcessConfig`, and `ProcessStatus` (`Running`, `Exited`, `Terminated`): managed, scoped `ProcessBuilder` bridge decoding stdout/stderr incrementally as UTF-8 into coalesced batches on the `ZioBridge` render thread for `TerminalEmulator` or `TerminalViewState`, with bounded non-blocking stdin (`send`/`sendInput`), idempotent `terminate`, `awaitExit`, and per-stream line-atomic flushing when `redirectErrorStream = false`.
- Translucent buffer compositing and general z-ordering:
  - `core`: `Buffer.applyTint(region, color, alpha)` and `Buffer.blitComposite(source, destination, opacity, tint)` (with a 1-arg overload defaulting to `source.area.position`), clamping alpha/opacity to `0.0..1.0` (`NaN` -> `0.0`), preserving underneath glyphs for unstyled blanks, and sharing wide-grapheme seam blanking with `blit`.
  - `dsl`: `.opacity(alpha)`, `.tint(color, alpha)`, and `.zIndex(z)` fluent builders backed by `ElementProps`, offscreen scratch-buffer compositing via `CompositeElement` in `FocusPass` and `PortalElement`, and stable `zIndex` sorting in `LayersElement` and `PortalQueue`.
- Generalized signal interpolation and spring motion:
  - `core`: `Interpolable[A]` typeclass with built-in instances for `Double`, `Int` (saturating half-up rounding), `Color` (via `Color.mix` with exact endpoints), `Position`, and `Rect` (non-negative clamped extents).
  - `dsl`: generalized `signal.animateTo` to any `Interpolable[A]`, exported `Interpolable` from `io.worxbend.tui.dsl`, deprecated `AnimatedValue`, and added `signal.springTo(target, frequency = 12.0, damping = 0.75)` backed by a normalized, automatically sub-stepped `core.Spring` that settles cleanly onto `target` and disarms the ambient ticker.
- Overlay primitives (`Modal[A]`, `popover`, hover/focus `.tooltip`, and `drawer`):
  - `dsl`: added covariant `Modal[+A]`, `ModalOutcome[-A]`, and `Modal.confirm(...)`, wired `pushModal[A](modal)(onResult)` on `TuiApp` and `AppServices` (default no-op), backed by `ScreenStack.pushWithId`/`removeEntry` with `AtomicBoolean` at-most-once settlement across `resolve`, `cancel`, `Dismissal.Escape`, `Dismissal.ClickOutside`, and `onLeave`.
  - `dsl`: added `PopoverPlacement` (`Below`, `Above`, `Auto`) and `popover(open, placement, onDismiss)(trigger)(content)` floating via `PortalQueue` with `Popups.placeVertically`, focus trapping, and Escape/click-outside dismissal.
  - `dsl`: added `.tooltip(text, delay = 400.millis)` decorator backed by per-host `TooltipDwellTracker` (woken by `AmbientTicker`, stepped deterministically under `ManualClock`), floating `widgets.Tooltip` via `PortalQueue` with viewport-safe placement.
  - `dsl`: added `DrawerSide` (`Left`, `Right`, `Top`, `Bottom`) and `drawer(side, open, size, onDismiss)(panelContent)(body)` layering a translucent tinted scrim (`.tint`) with a docked focus-trapped panel and Escape/scrim dismissal.
- 2D horizontal `ScrollView` and `.sticky` pinned headers:
  - `widgets`: extended `ScrollViewState` with `offsetX`, `scrollX`, `contentWidth`, `viewportWidth`, `maxScrollX`, `scrollRight`, `scrollLeft`, `scrollToX`, `scrollByX`, `firstX`, `lastX`, and `revealX`, bumping `Versioned` version on changes. Extended `ScrollView` with `showHorizontalScrollbar` and `contentWidth: Option[Int]` (6 defaulted params, within `WidgetOptionsDisciplineSpec`), mutual vertical/horizontal scrollbar reservation with a clean bottom-right corner, and one-column horizontal gutters so wide graphemes cut at either edge are blanked in the owner's style.
  - `dsl`: appended `sticky: Boolean = false` to `ElementProps`, added `.sticky` on `Element`, added `.horizontalScroll(contentWidth)`, `.horizontalScrollbar(show)`, and `.scrollX` on `ScrollViewElement`, routed `ScrollLeft`/`ScrollRight`, `Shift+ScrollUp`/`Shift+ScrollDown`, and focused/bubbled `Left`/`Right` arrow keys to horizontal scrolling, translated `boundsOf`/`FrameCoordinates`/mouse hit-testing by `offsetX`, and pinned direct `.sticky` children (of `scrollView` or its root `column`) at the top of the viewport with accurate hit-testing and focus coordinates.
- Table derivation, color `Heatmap`, `Histogram`, and async autocomplete:
  - `macros`: added compile-time, reflection-free `deriveTable[A]`, `TableCellType[A]`, `TableColumnAlign`, `TableColumnSpec[A]`, and `TableSpec[A]` (with `rename`, `hide`, and `humanize`).
  - `dsl`: added `dataTableOf(rows, state, spec, widths)` deriving headers, alignments, and typed sort comparators from `TableSpec[A]`, added the `histogram` factory, and added `autocomplete(...).asyncSuggestions(provider, debounce, onError)` with `AutocompleteState.isLoading` and `AutocompleteState.lastError`.
  - `widgets`: added `HeatmapOptions` with optional `ColorRamp`, row/column labels, and legend; added `Histogram`, `HistogramBucket`, and `HistogramOptions` with `Histogram.fromValues`.
- Pure-Scala Sixel graphics, Kitty `f=100` PNG transmission, and safe opt-in `tmux` DCS passthrough:
  - `terminal`: added pure-Scala, zero-AWT, zero-reflection `SixelEncoder` over `core.RgbaImage` (`MaxDimension = 4096`, `Long` pixel arithmetic, alpha `< 128` transparency, deterministic 6×7×6 = 252-color palette emitting only used entries, 6-row bands with `$`/`-`, RLE runs `>= 4`).
  - `terminal`: appended `sixelGraphics: Support = Support.Unknown` to `TerminalCapabilities`, detected DA1 attribute `4` (`CSI ? … ; 4 ; … c`) in `CapabilityReplies`, added `ImageProtocol.Sixel` (precedence: Kitty > iTerm2 > Sixel), and wired Sixel in `GraphicsLayer` and `PictureEncodings`.
  - `core`: allowed validated Sixel bodies (no `ESC`/`BEL`/`NUL`/controls) in `GraphicPayload` when `protocol == "sixel"`, keeping strict Base64 validation for Kitty, iTerm2, and all other tags.
  - `terminal`: added `KittyGraphics.pngPayload` and `KittyGraphics.transmitPng` (`f=100` chunked PNG transfer) sharing validation and chunking with `f=32` `display`.
  - `terminal`: added `AnsiSequences.tmuxPassthrough` (doubling every `ESC`, rejecting empty/`NUL`/payloads over `16 MiB`) and opt-in `GLYPHORA_TMUX_PASSTHROUGH=1` in `EnvironmentOverrides` (requires `set -g allow-passthrough on` in `tmux.conf`; applies only to `tmux`, not GNU `screen`).
- High-resolution `SubCellBlitter` and `ImageBlitter` for raster `Image` and `PixelImage` fallback rendering:
  - `widgets`: added `ImageBlitter` (`Auto`, `HalfBlock`, `Quadrant`, `Sextant`, `Octant`, exported from `dsl`) and `SubCellBlitter` reusing `SubCell`'s Unicode glyph tables with `Long`/`BigInt`-safe scaling, `alpha < 128` transparency, uniform-tile space+`bg` handling, two-color channel-range partitioning, and `GlyphSupport` degradation (`Ascii` density ramp, `BoxDrawing` -> `HalfBlock`/`Quadrant`, `Full` -> chosen mode with `Auto` defaulting to `Sextant`).
  - `widgets`: wired defaulted `blitter: ImageBlitter = ImageBlitter.HalfBlock` into `Image` and `PixelImageOptions` (preserving existing default half-block rendering and golden fixtures).
- Pure, bounded 2D VT100/xterm `TerminalEmulator` and `TerminalView`:
  - `core`: added `TerminalEmulator` (`VersionedState`), clamping dimensions to `1..500`, scrollback to `0..50_000`, and CSI/OSC/DCS/APC strings to `4096`, with primary/alternate screens (`?47`/`?1047`/`?1049`), `DECSTBM` scroll margins, `DECAWM` auto-wrap, cursor visibility/application-cursor/bracketed-paste modes, saved cursor (`ESC 7/8`, `CSI s/u`), `CUP`/`HVP`/`ED`/`EL`/`IL`/`DL`/`ICH`/`DCH`/`ECH`/`SU`/`SD`/`RI`/`IND`/`NEL`/`RIS`, SGR (via shared `AnsiParser.applySgr`), sanitized `http`/`https`/`mailto` OSC 8 hyperlinks, sanitized/capped OSC 0/2 window titles, wide-grapheme handling via `CharWidth`, and `encodeKey`/`encodePaste` (linear-time bracketed-paste breakout stripping).
  - `widgets`: added `TerminalViewState`, `TerminalViewOptions`, and `TerminalView`.
  - `dsl`: added `TerminalViewElement` and `terminalView(state, options, onInput)` (forwarding encoded keys/pastes and wheel scrollback), exporting `TerminalEmulator`, `TerminalViewOptions`, `TerminalViewState`, and `terminalView`.
- `TextArea` IDE ergonomics and four new stateful syntax lexers (`Rust`, `Go`, `Java`, `Toml`):
  - `widgets`: added `EditKeymap` (`Standard`, `Vim`) and `VimMode` (`Normal`, `Insert`, `Visual`), appended `autoIndent`, `highlightMatchingBrackets`, `lineCommentPrefix`, and `keymap` to `TextAreaOptions`, added bounded bracket matching (`TextArea.MaxBracketScan = 16_384`, `TextArea.findMatchingBracket`, `TextAreaState.matchingBrackets`), `TextAreaState.newlineWithIndent`, single-undo `TextAreaState.toggleLineComment(prefix)`, and Vim Normal/Insert/Visual modal dispatch (`TextAreaState.vimMode`, `setVimMode`, `handleVimKey`).
  - `dsl`: exported `EditKeymap` and `VimMode`, added `.autoIndent`, `.highlightMatchingBrackets`, `.lineComment(prefix)`, and `.keymap(keymap)` on `TextAreaElement`, and wired `Ctrl+/` comment toggling, auto-indent on Enter, and opt-in Vim dispatch.
  - `widgets`: added stateful, linear-time, regex-free built-in lexers `Lexer.Rust` (`rs`), `Lexer.Go` (`golang`), `Lexer.Java`, and `Lexer.Toml` (also exposed on `Language`), with nested block comments and raw strings in Rust, multiline raw backtick strings in Go, text blocks in Java, multiline basic/literal strings, tables, inline tables, and ISO dates in TOML, and `0x`/`0b`/`0o` number prefix scanning in `LexerSupport`.
- TCSS-lite `Stylesheet` cascade and `WatchService` live hot-reload:
  - `dsl`: appended `styleId: Option[String] = None` and `styleClasses: Set[String] = Set.empty` to `ElementProps`, added `.id(name)` and `.classes(names*)` fluent builders on `Element`, and added pure, bounded, reflection-free `Stylesheet`, `ResolvedStyle`, `SelectorState`, `AncestorMeta`, and `Specificity` supporting comments (`/* ... */`, `//`), `$token` variables with cycle detection, compound and descendant selectors, `:focus`/`:hover`/`:pressed`/`:disabled` pseudo-classes, specificity ordering, and `fg`/`bg`/`bold`/`dim`/`italic`/`underline`/`reverse`/`crossed-out`/`border`/`frame-fg`/`frame-bg`/`opacity`/`tint` properties.
  - `dsl`: wired `TuiApp.stylesheet: Option[Stylesheet] = None` into `FocusPass` so rules layer beneath explicit inline fluent builders, zero-allocating when empty and enabling motion tracking for `:hover`/`:pressed` rules.
  - `dsl`: added `FileReloadWatcher` (`AutoCloseable` daemon `WatchService` with parent-dir watching, filename filtering, debouncing, symlink/directory/size validation up to `256 KiB`, and `RenderThread.RenderLoop` delivery) and `TuiApp` opt-in helpers `watchThemeFile`, `watchStylesheet`, and `watchKeymap` (auto-closed on teardown, surfacing parse errors as warning toasts while retaining the last valid config).
- Rich, secret-safe `accessibleName` announcements across interactive `tui-dsl` widgets (`input`, `numberInput`, `templateInput`, `textArea`, `autocomplete`, `tagInput`, `select`, `dropdown`, `radioGroup`, `slider`, `rangeSlider`, `datePicker`, `timePicker`, `colorPicker`, `list`, `selectionList`, `dataTable`, `tree`, `tabs`, `tabbedContent`, `collapsible`, `accordion`, and `terminalView`), with additive read-only `TreeState.selectedLabel` and `TreeState.visibleCount` helpers in `tui-widgets`. Masked and `Modifiers.Hidden` inputs never disclose values, lengths, or hidden counts; `list` announcements omit hidden spans/lines; `terminalView` announces only role and sanitized OSC title.
- Transport-agnostic `StreamBackend`, opt-in Unix-domain-socket `DevToolsSink`, and deterministic `FuzzHarness`:
  - `terminal`: added `StreamBackend` over arbitrary `(InputStream, OutputStream)` pairs for SSH, WebSocket, and multi-session hosting with zero process-global `System.in`/`System.out`/TTY/signal mutation, serialized writes, lazy daemon UTF-8 reader with exact EOF semantics, thread-safe `postResize(size)`, `wake()`, and idempotent `close()`. Added `Backend.usesProcessStdio: Boolean = true` (`StreamBackend` and `PrintBackend` override to `false`) so `TuiApp.withStdioDefault` leaves `CaptureStdio.Off` for session/print backends without `isInstanceOf`.
  - `runtime`: added `DevToolsSink` publishing bounded NDJSON telemetry over JDK 25 `UnixDomainSocketAddress` with symlink refusal, `0700`/`0600` private permissions, and a drop-oldest ring buffer (`MaxPending = 1024`, `MaxMessageBytes = 16_384`) drained non-blockingly on a daemon writer thread. Wired via `RunnerConfig.devToolsSocket` / `.withDevToolsSocket(path)` (preserving the default-free 10-field `MouseCaptureMode` `apply` overload) and optional `GLYPHORA_DEVTOOLS_SOCKET`; the runner automatically emits `frame_timing` and `event` (with `KeyCode.Char` payloads redacted), while `focus` and `log` require explicit calls to `DevToolsSink.emitFocus` / `emitLog`.
  - `test-support`: added deterministic SplitMix64 `FuzzGen` and `FuzzHarness` (`check`/`checkAt`) with exact seed/iteration failure replay, plus fuzz/property suites covering `AnsiParser`, `TerminalEmulator`, `LayoutSolver`, `GridLayout`, `Buffer.blitComposite`, `CharWidth`, `InputDecoder`, `MouseReports`, `SixelEncoder`, `AnsiSequences.tmuxPassthrough`, `MarkdownParser`, `Histogram.fromValues`, `SubCellBlitter`, `TextArea` (Vim modal transitions, bounded bracket matching, `toggleLineComment`), `TableSpec` derivation/sorting total-order laws, and `Stylesheet.parse`.
  - `test-support`: added interactive `GoldenReviewer` and `GoldenReviewSession` with `GoldenDiff`, `ReviewDecision` (`Pending`, `Accepted`, `Rejected`), `DiffViewMode` (`SideBySide`, `Unified`), and `ReviewSummary`, depending only on `tui-core`, `tui-terminal`, and `tui-runtime` and writing accepted fixtures through `SafeFixtureName.writeUtf8ContainedNoFollow`.

### Fixed

- `dsl`: re-resolved `Stylesheet` `:focus` rules inside `A11yLint.focusCues` (`9afe8fa9`) so stylesheet-driven focus styles are recognized accurately by accessibility lint checks.
- `examples/gallery`, `zio`: added gallery pages and golden fixtures for `0.22.0` factories (`drawer`, `histogram`, `popover`, `terminalView`) (`71368e27`).

### Changed

- `core`: memoized `Buffer.blitComposite` and `Buffer.applyTint` style blending (`fe37aa8c`) to eliminate repeated per-cell style allocations.
- `widgets`, `dsl`: reduced per-pixel and per-node allocations in `SubCellBlitter` and `Stylesheet` (`5f8c625f`).
- `core`, `terminal`, `dsl`: reduced allocations in `FrameEncoder`, `TerminalEmulator` scrolling, and `SignalMotion` (`772745e2`).

### Security

- `core`, `terminal`: hardened `GraphicPayload.validateSixelBody` (shared with `SixelEncoder.validateBody`/`wrap`) to bound per-band `$` carriage-return passes (`MaxPassesPerBand = 256`), cap total expanded column writes (`MaxSixelExpandedColumns`) against `!4096~$` decompression-bomb floods, permit at most one `"` raster directive per body with declared width/height cross-checks (`col <= declaredWidth`, `bands <= (declaredHeight + 5) / 6`), and reject truncated or out-of-range raster and palette parameter sequences.
- `scripts`: stripped `Authorization` headers when following approved GitHub Packages HTTPS blob storage redirects in `scripts/verify-packaged-consumer.py` (`f030cdc7`).
- `terminal`, `dsl`: prevented `Long` overflow in deadline ceiling conversion (`ceilNanosToMillis`) in `StreamBackend` and `FileReloadWatcher`, and capped `StreamBackend.insertBefore` height at `InputDecoder.MaxWindowDimension` (`1202c98a`).
- `test-support`: hardened `SafeFixtureName.writeUtf8ContainedNoFollow` (used by `GoldenReviewer`) with atomic temporary-file creation, `SecureDirectoryStream` traversal, and `NOFOLLOW_LINKS` checks against symlink/TOCTOU races (CWE-59, `02fc3290`).
- Post-`v0.21.2` hardening commits: the four security commits `7df30a8c` (Markdown/table DoS, unsafe URL scheme clearing, `Modifiers.Hidden` redaction across `TextArea`/`TextSelection`/`SearchHighlight`/`Log`, KMP search, `PasteStore` bounds, `AsciicastRecorder` `NOFOLLOW_LINKS`/`0600`), `2154a7e3` (`SafeFixtureName`/`GoldenFrames`/`StyledGoldens`/`Tape` containment & regex safety, bounded example HTTP/process boundaries), `100144dc` (CI `autofix.yml` patch gate, anchored askpass regex, `docs.yml` main guard, `./mill` SHA-256 verification, `export-wiki.mjs` and `generate-width-table.py` hardening), and `c99f2fff` (fail-closed `website/audit-check.mjs`, `.npmrc` `ignore-scripts=true`, exact npm pins, `SECURITY.md`, issue templates, `.gitignore`) landed on `main` after tag `v0.21.2` (`63d61c73`) and ship in `0.22.0` rather than `0.21.2`.

### Breaking

- `TerminalCapabilities` grew from 15 to 16 fields (appended trailing defaulted `sixelGraphics: Support = Support.Unknown`), and `ImageProtocol` gained `ImageProtocol.Sixel`.
- `Image` grew from 1 to 2 fields (appended trailing defaulted `blitter: ImageBlitter = ImageBlitter.HalfBlock`) and `PixelImageOptions` grew from 3 to 4 fields (appended trailing defaulted `blitter: ImageBlitter = ImageBlitter.HalfBlock`). Named construction and `copy` remain source-compatible, while positional pattern matches (`case Image(pixels) =>`, `case PixelImageOptions(fit, aspect, bg) =>`) and pre-compiled `0.21.2` bytecode must be updated/recompiled.
- `Signal.animateTo` changed its context parameter from `AnimatedValue[A]` to `Interpolable[A]` (JVM descriptor change for pre-compiled `0.21.2` consumers and source break for explicit `AnimatedValue` arguments).
- `ElementProps` grew from 27 to 33 constructor fields (`opacity`, `tint`, `zIndex`, `sticky`, `styleId`, `styleClasses`), breaking positional pattern matches (`case ElementProps(...)`) and bytecode referencing `ElementProps` directly.
- `Heatmap`'s second parameter changed from `style: Style = Style.Default` to `options: HeatmapOptions = HeatmapOptions()` (binary and source break for positional/named `style`, `.style`, `.copy(style = ...)`, and pattern matching).
- `TextAreaOptions` grew from 7 to 11 fields (appended trailing defaulted `autoIndent`, `highlightMatchingBrackets`, `lineCommentPrefix`, and `keymap`). Named construction and `copy` remain source-compatible; positional pattern matches and pre-compiled `0.21.2` bytecode must be updated/recompiled.
- `Lexer.forName` and `Language.of` now resolve `rust`/`rs`, `go`/`golang`, `java`, and `toml` to the new built-in lexers instead of `None` / `Language.Generic`.
- `ScrollView` grew from 6 to 8 fields (inserted `showHorizontalScrollbar: Boolean = true` and `contentWidth: Option[Int] = None` before `contentIdentity`, `matchStyle`, and `currentMatchStyle`), shifting `$default$4..$default$6` to `$default$6..$default$8` and breaking positional 4/5/6-argument callers, positional `case ScrollView(...)` pattern matches, and pre-compiled `0.21.2` bytecode.
- See [Upgrading to 0.22.0](website/docs/versioning.md#upgrading-to-0220) for migration examples.

## 0.21.2

### Security

- Reject non-Base64 payloads and negative geometry parameters in Kitty Graphics and iTerm2 inline image encoders, and strip Unicode bidirectional overrides/isolates and OSC control characters across terminal text, OSC 8 hyperlinks, titles, and desktop notifications.
- Prevent CSS font injection and illegal XML 1.0 control characters in `BufferExport.svg`; blank `Modifiers.Hidden` cells in `FrameEncoder.plainLines` and `TextArea`, and disable/clear undo history on secret inputs.
- Eliminate unbounded recursion in `InputDecoder` control-string resumption, guard SGR/URXVT mouse decoding against `Int.MinValue` underflow, stream `PngEncoder` scanlines to avoid 32-bit overflow, and cap ANSI parser, directory walk, image decode (`32 MiB`), persistence load (`16 MiB`), print-above batch, codec nesting (`128`), and UI accumulator bounds.
- Restrict Markdown and `Link` OSC 8 hyperlinks to `http`, `https`, and `mailto`, enforce linear-time Markdown inline scanning and GFM table column shrinking, and normalize `ExternalEditor` paths and positive line numbers against argument injection.
- Confine `test-support` golden fixture, report, cast, and screenshot paths to single segments within their base directories, use private temporary directories for JAR fallbacks, and bound `Tape` regex waits against catastrophic backtracking.
- Bound HTTP response bodies and validate URLs/redacted diagnostics across examples (`airsensor`, `weather`, `loadtest`), resolve `ps` and `kill` from trusted absolute paths, and harden CI/CD release isolation, SHA-256 tool pinning, askpass host/redirect checks, and website dependencies (`websocket-driver` 0.8.3, `parse5` 8.1.1, and in-range updates).

### Security notes

- The website build retains two upstream-blocked `domutils <=4.0.2` high-severity advisories (`GHSA-42h4-gpjh-8xhf`, `GHSA-67qx-9g9r-35qr`) because `domutils` 4.x removes `isTag` required by `css-select` 4.x/5.x; see [dependency security](website/DEPENDENCY_SECURITY.md). Zero critical advisories remain, and both CI and Pages enforce `website/audit-check.mjs`.

## 0.21.1

### Fixed

- Keep stacked bars inside their drawing area for extreme values and prevent histogram/latency-summary overflow.
- Commit graphics accounting only after successful output; recover uncertain image deletion and partially delivered hardware scrolling through the next ordinary draw.
- Keep authenticated artifact redirects within the approved HTTPS origin; normalize tape output paths and reject incomplete arguments.
- Resolve Scaladoc member queries and validate real cross-module pages/fragments, including enum-entry and parameter anchors.
- Synchronize installation coordinates and deploy Pages when served assets change.

### Changed

- Consolidate characterized buffer copying, sparse grid search, memo refresh, mouse-dispatch stages and widget painting without changing public APIs.
- Make async graphics/weather regressions deterministic and expand tooling, generator and external-input example coverage.
- Apply consumer-scoped website dependency repairs, including KaTeX 0.18.2 with matching CSS/fonts, and disable unreviewed install lifecycle scripts in CI.

### Security notes

- The website's braces dependency remains affected by GHSA-vfj7-8cjw-p6xm with no supported patched release. Plain npm audit still reports high-severity entries; see [dependency security](website/DEPENDENCY_SECURITY.md). No audit suppression or forced framework upgrade is included.

## 0.21.0

### Fixed

- Correct keyed and deferred hook lifetimes, focus placement, dialog/dropdown hit geometry, caret occlusion, pointer capture and deterministic key-sequence/click timing.
- Protect secret input across editing, clipboard/kill rings, frame exports, hardware carets and prompt diagnostics; bound malformed PNG, ANSI, codec and diff processing.
- Repair terminal input handover, per-screen keyboard restoration, stdio/JUL capture, redraw scheduling and owner-checked store mutations.
- Correct layout allocation and style inheritance, window/picker geometry, Unicode/export/recording fidelity, persistence recovery and prompt cancellation; retain viewport-bounded editor and collection work.

### Added

- Reusable composer state and painting now live in `tui-widgets`; the existing DSL state aliases remain available. Added `TuiApp.focusKey`, safe keymap validation and complete one-import embedding vocabulary.

### Breaking

- Source migrations include reserved `framework.*` keymap ids, named grid/RGB/lexer/selection/Pretty/menu/toolbar/accordion records, explicit `ImageIoLoader` opt-in, and `SyntaxHighlighter`'s `lexer =` named argument. See [Migrating to 0.21.0](website/docs/versioning.md#migrating-to-0210) for exact replacements and custom runner/backend compatibility.

## 0.20.0

### Added

**Layout and composition**

- `grid(cols, rows, gap)(children*)` with `.at(row, col)`, `.span(rows, cols)` and named `.areas(…)` / `.area(name)`; core `GridLayout`, widget `Grid`.
- `flow(gap, rowGap)(children*)`: children at their natural width, wrapped onto new lines; widget `Flow`.
- `dock(top, bottom, left, right)(center)`: panes docked to the edges of a centre pane.
- `Constraint.Auto` / `.auto` sizes to measured content; `Constraint.Bounded` / `.minSize(n).maxSize(m).fill` bounds any size.
- `CrossAlign` with `.alignItems(…)`, `.alignSelf(…)` and `Layout.withCrossAlign`; `Element.intrinsicWidth`.
- `container(children*)(place, chrome, measure)` with `ChildInfo`: custom placement that keeps focus, hit-testing and `boundsOf`; `measure` lets it size itself for `.auto`.
- Panel slots `panel(…).header(e)` / `.footer(e)`; `.border`, `.padding`, `.background`, `.shadow` (`Shadow`), `.clip` on any element.
- `scrollView(…).followFocus` (on by default) and `.ensureVisible`; `ScrollViewState.reveal(top, height)`.
- `responsive.local { size => … }`: container queries against the node's own area.
- `lazyList(count, itemHeight, state)(i => element)` with `LazyListState`: builds only the visible items.

**Theming and style**

- Component styles: `StateStyles` per role via `Theme.withComponent`, roles `ButtonRole`, `InputRole`, `ListRole`, `TableHeaderRole`, `ComponentRole.named`, and `.variant(ButtonRole.Primary)`.
- Hierarchical `StyleName` (`"list.selected"` falls back to `"list"`), `theme.component(role)`, `theme.style(name)`.
- `.frameStyle(…)` for borders and `.style(s)` for content on every container.
- Theme files: `Theme.parse` / `Theme.render`; `Style.parse` / `Style.render`. Theme files and keymaps share one `LineError(line, message)`.
- Presets `Theme.Dracula`, `Catppuccin`, `Nord`, `Gruvbox`, `Solarized`, `Ansi16`; `Theme.presets` lists all nine.
- `Theme.auto` follows the terminal's light or dark background; `lightDark(light, dark)`, `ColorScheme`, `Event.ColorSchemeChanged`.
- Component roles `DialogRole` / `DialogRole.Selected` for `dialog` and `confirmDialog`, and `SearchRole.Match` / `SearchRole.Current` for search highlights (defaulting to the theme's `warning` / `error`).
- `statusBar`, `topBar`, `helpOverlay`, `whichKeyPopup` and `.border()` built outside a view paint in the app's theme (late binding).
- `widget(…)` leaves paint the element style (and a `withStyle` cascade) under the wrapped widget.
- Theme files read and write `loading.fill-ramp`.

**Keys and focus**

- Key sequences: `binding("g g", …)`, `KeySequence`, the compile-checked `keyseq"…"` literal, `KeyLeader`, `TuiApp.sequenceTimeout`.
- `whichKeyPopup` for pending prefixes; modes via `KeyBindings.modes(Mode(…), …)`, `ModeId`, `keyMode`.
- Framework keys handled by `TuiApp` may be sequences (`FrameworkKeys.rebind(Map(FrameworkKeys.Quit -> keyseq"ctrl+x ctrl+c"))`); keymap files take trailing `# comments`, with `\#` for the `#` key.
- User keymaps: `BindingId`, `Keymap.parse`, `KeyBindings.rebind`, `Keymap.markdown`; `FrameworkKeys` ids via `TuiApp.frameworkKeys`. Key help is typed: `KeyHint`, `HelpSection` (`KeyBindings.continuations`, `helpSections`) and `KeymapEntry` (`FrameworkKeys.entries`).
- `.disabled(cond)`, `.hoverStyle(…)`, `.pressedStyle(…)`, `TuiApp.accessibleLabel(key)`.
- `focusGroup(children*)` (one tab stop, arrows inside), `.trapFocus`, `TuiApp.spatialNavigation` (Alt+arrows).

**Mouse, selection and drag and drop**

- Pointer capture for drags; `.onMouse(ctx => …)` with `MouseContext`; synthesised `MouseEvent.clickCount`.
- `RunnerConfig.withMouse(MouseCaptureMode)` — one mouse setting, `Off`, `Buttons` or `AllMotion`; `RunnerHandle.setMouseCaptureMode`.
- Mouse text selection over `text`, `markdown`, `log`, `logConsole` and tables, copied through OSC 52; `.selectable(…)`, framework key `copy-selection`. On a `dataTable` a press selects the row and a drag past two cells selects cell text.
- Typed drag and drop: `.draggable(payload)`, `.dropTarget[A](accept)(onDrop)`, `DragKey[A]`.
- Pointer shapes (OSC 22) with `.pointer(PointerShape.…)`.

**Editing**

- `EditBuffer` shared by `TextInputState` and `TextAreaState`: selection, word and paragraph motion, `Clipboard`, `KillRing` (`Ctrl+K`/`U`/`W`/`Y`, `Alt+D`/`Y`).
- `textArea(state, options)` with `.wrap`, `.lineNumbers`, `.lexer(…)`, `.readOnly`, incremental search (`Ctrl+F`, `F3`).
- `promptComposer(state)(onSubmit)` with `PromptComposerState`: history, reverse search, ghost suggestions, `/` and `@` completion.
- `AppServices.clipboard`; `AppServices.editExternally` / `openInEditor` through `$VISUAL` / `$EDITOR`.
- `.caretStyle(CaretStyle.…)`; `TextInput.caretAt` / `TextArea.caretAt`.

**State, hooks and async**

- `useEffect`, `useMemo`, `useTask` (returning `Loadable`) and `useArea` hooks; `memo(deps*)(subtree)`.
- `Versioned` caller-owned widget states that redraw on mutation; `ElementHost.pollStates()`.
- `TaskScope.latest(key)` latest-wins tasks; `Store[S]` with `dispatch`, `select`, undo and redo. `Async.scopeIfRunning()` answers `None` where no runner is registered.
- `Codec[A]` / `deriveCodec` (`tui-macros`), `Persisted.signal` and `persisted[A](path, initial)`.
- `signal.animateTo(target, duration, easing)` for `Signal[Double]` / `Signal[Int]`.
- `TreeState.keyed` / `TreeState.byLabelPath`; `TableRows[K]` for lazily read table rows.

**Text, Markdown and highlighting**

- `Text.fromAnsi`, the streaming `AnsiParser`, and the compile-checked `markup"[bold red]…[/]"` interpolator.
- `text(content: Text)` for pre-styled text.
- GFM tables, nested lists and task lists in `markdown`; `MarkdownOptions`, `TableOverflow`.
- `MarkdownStream` and `markdownStream(stream)` / `markdownStream(stream, scroll)` for streamed output. Inside a `scrollView`, `markdownStream(stream)` pins the view to its newest row while the view is at its end; `ScrollViewState.isAtEnd`.
- The open `Lexer` trait with `Lexer.Yaml`, `Sql`, `Markdown`, `Diff`, `TypeScript`, `Python`, `Lexer.forName`.
- `.searchable(state)` on `log`, `scrollView` and `markdown`, `searchBar(state)`, `SearchState`, `Searchable`.
- `textArea(state).searchable(search)` (and `TextArea.render(…, search)`) puts an editor on the shared `SearchState` path; `SearchState.view(key)` gives each of several views its own matches under one query.
- Multi-line lexing: `Lexer.highlightLine(line, theme, state)` with `LexState`, threaded through `highlight`, Markdown fences and `textArea` — block comments, triple-quoted strings and template literals span lines. The YAML lexer highlights flow collections, block scalars and quoted scalars that span lines.
- `AnsiParser` expands tabs to eight-column stops and honours `\r` overwrite and erase-in-line (`ESC [ K`), so progress bars show their latest state.
- `markup` accepts a named close (`[/bold]`, `[/link]`) that names the innermost open tag.
- Markdown list items wrap with a hanging indent.

**Widgets**

- `datePicker`, `timePicker`, `rangeSlider`, `colorPicker`, `hexViewer`, `treeTable`, `placeholder`, `inspect` (with `Pretty` / `derivePretty`) and `qrCode`.
- `menuBar`, `contextMenu`, `window` / `windowStack` (windows built by a caller-owned `WindowStack`), `tagInput`, `wizard`, `breadcrumb`, `toolbar`, `buttonGroup` and `accordion` (`AccordionSection`). A focused text field keeps its `Alt+B`/`D`/`F`/`Y` chords over a `menuBar` mnemonic; `F10` then the letter reaches the menu.
- `timePicker` takes typed digits into the focused field (`TimePickerState.typeDigit`); `datePicker` bounds the cursor with `DatePickerState(…, min, max)`, dims the days outside and chooses a day on click (`DatePicker.dateAt`, `Calendar.dateAt`, `DatePicker.disabledStyle`).
- `colorPicker(state, onSelect, ColorPickerMode.Rgb)`: three validated R/G/B fields beside the palette, choosing a `Color.Rgb` (`ColorPickerField`, `ColorChannel`, `ColorPickerState.chooseRgb`).
- Collapsible `inspect(value, state)` over `InspectState`: Enter/Space/click fold a node, Left/Right collapse/expand; `Inspect` also renders as a `StatefulWidget[InspectState]`.
- `toolbar(state)(buttons*)` over `ToolbarState`: the overflow marker opens the controls that did not fit in a popup; `Toolbar.hidden(width)`.
- `dataTable` selects the row under a click (`DataTable.rowAt`).
- `diffView(patch, state)` with `Patch.parse`, `Patch.of` (Myers), `DiffView`, `DiffViewState` (scrolls like `ScrollViewState`, `pageUp`/`pageDown` included).
- `diffView` expands a folded context run (Enter, a click; `DiffViewState.expandAt` / `expandFirstVisible` / `collapseAll`), scrolls line text sideways (Left/Right, Shift+wheel; `scrollLeft` / `scrollRight` / `column`) and picks each file's lexer from its extension (`DiffViewOptions.lexerFromPath`). `Patch.of(…, maxEditDistance)` caps Myers' search at `Patch.DefaultMaxEditDistance` (2 000) and marks a capped patch `approximate`.
- `TableRows.view(sort, filter)`: a provider sorts and filters at the source. `DataTableOptions(multiLine = true)`: a `\n` in a cell adds a row to its record.
- `TreeNode` gained an optional stable `id`; `TreeState.byId` keys nodes by it (falling back to the label).
- `promptComposer(…).prompt("❯ ")` draws a prompt glyph; the composer grows with its soft-wrapped rows up to `maxRows` (`TextArea.heightAt(width, state)`).
- `pixelImage(image, options)` with `RgbaImage`, `ImageLoader` and `Buffer.placeGraphic` (kitty graphics, iTerm2 inline images, half-block fallback). Pictures are encoded off the render thread (the first frame shows the fallback), and a picture a `scrollView` edge cuts is drawn cropped (`GraphicCrop`, `GraphicPayload`).
- `multiProgress(tasks, columns)` with `ProgressTask`, `ProgressColumn`, `MultiProgress`.
- `logConsole(ring)` over `LogRing`, `LogRecord`, `LogLevel` and `JulBridge`; `errorBoundary(fallback)(subtree)`.
- Effects: `CellFilter` / `Effect.filtered`, `Pattern` / `Effect.patterned`, `Progress.staggered`, `Effect.hslShift`, `paint`, `glitch`, `evolve`, `reversed`, `pingPong`, `slideIn(MotionDirection)`.
- Keyed `runEffect(key, fx)` and element-scoped `.withEffect(fx)` / `runEffect(key, fx, scope)`.
- `Effect.hslShift` and `paint` take a trailing `target: ColorTarget` (`Foreground`, `Background`, `Both`).

**Terminal, runner and output**

- `RunnerConfig.withCaptureStdio(CaptureStdio)`: `println` goes to the scrollback or a `LogRing`.
- Print mode: `Console.print` / `Console.render` / `Console.printLines`, and `RunnerConfig.withNonInteractive(NonInteractivePolicy)`.
- Inline prompts: `Prompt.text`, `password`, `confirm`, `select`, `multiSelect`, `number`, `path`, `form`, `task`, `loader`; `PromptSession`, `Prompt.answers`. A terminal that fails under a prompt falls back to plain lines rather than throwing.
- Desktop notifications `Notifications.desktop`, taskbar progress `AppServices.taskbarProgress`, in-band resize (mode 2048), grapheme widths (mode 2027).
- `Backend.keepInlineRows(n)`; `StandardOutput.isTerminal` / `isInputTerminal` / `width`.
- `TerminalCapabilities.terminalVersion` (XTVERSION), `kittyGraphics`, `inlineImages`; `ImageProtocol.select`.
- `TaskbarState` (`Error`, `Indeterminate`, `Paused`, …) with `AppServices.taskbarState(signal)`, `Backend.setTaskbarState`, `RunnerHandle.setTaskbarState`.
- `NonInteractivePolicy.awaitIdle(timeout)`: print mode waits for queued `Async` work, timers and ticks to settle before printing.
- `logConsole(ring, state)` with `LogConsoleState`: scroll back, detach from the tail, `toggleFollow()`; `errorBoundary(fallback, ring)(subtree)` logs into a `LogRing`.
- `Codec` version tags with `codec.versioned(n) { case old => Codec.readAs[Old](upgrade) }` migrations.
- `Theme.isAuto` / `Theme.resolve(scheme)`; `ProgressTask(…, rateWindow)`; `input(state).masked()`, `TextInput(mask = …)`, `Prompt.password(label, mask = Some("•"))`.
- `AsciicastRecorder.flush()`; `HeadlessBackend.printAboveCalls`, `taskbarStateRequests`, `currentTaskbarState`.

**Testing and tooling**

- `TuiApp.boundsOf(key)` / `ElementHost.boundsOf`, `Pilot.click(rect)` / `Pilot.hover(rect)`; `NodeBounds`; `ElementHost.enableBoundsRecording()` (keyed nodes, containers, input targets, pointer roles) and `enableFullBoundsRecording()` (every node) for an embedding host.
- `ElementTreeSnapshot.render(app)` and `Element.debugName`.
- `BufferExport.svg` / `html` / `ansi` with `ExportOptions`; styled goldens `GoldenFrames.assertMatchesStyled` / `Pilot.assertGoldenStyled`.
- `BufferExport.ansiLines(buffer, colors)` (print-mode text) and `ExportOptions.ansiColors`; core `AnsiColors` and `ColorDepth.ansiColors` — the one SGR colour policy the terminal, print mode and the exports share.
- Asciicast recording via `RunnerConfig.withRecording(path)`, `-Dglyphora.record=…` or `AsciicastRecorder`; `Tape.parse` / `Tape.run`.
- Inspector overlay (F12, framework key `inspector`); `GLYPHORA_DEBUG_LAYOUT=1` debug borders; `examples/doctor`.
- `pilot.a11yReport(app)` accessibility lint (`A11yFinding`, `A11yRule`); its focus-cue exemption follows the node's own `selectionIsFocusCue`.
- `AppServices.screenLabels`: the screen trail for a `breadcrumb` drawn by a helper outside the app.
- `FormState.disable(name)` / `enable` / `setDisabled` / `disabled`: disabled form fields, announced by `Form.accessible`.
- `Theme.withDisabled(style)` and a theme file's `disabled = …`: the disabled role is stored, falling back to `muted.dim`.
- `Esc` cancels a drag and drop in flight; Shift+arrows select text on a focused selectable node; a drag-selection past a `scrollView`'s edge scrolls it.
- `TuiApp.inspector = false` and `FrameworkKeys.unbind(ids*)` (`KeySequence.unbound`) turn the inspector — or any framework key — off.
- JDK Flight Recorder events `FrameDrawn`, `EventRouted`, `FocusChanged`, `AsyncAdmitted`, `AsyncRejected` (`JfrEvents`).
- Environment overrides `GLYPHORA_COLOR_DEPTH`, `GLYPHORA_KEYBOARD`, `GLYPHORA_MOUSE`, `GLYPHORA_ESCAPE_DELAY`.

**Localisation, gallery and quickstart**

- `Messages` — one table for every built-in label (dialog and confirm buttons, palette title and placeholder, help title, wizard buttons, inspector titles, `searchBar` placeholder, prompt hints, glyphs and yes/no); `TuiApp.messages`, `Messages.Default`, `with…` builders, `Messages.scoped`.
- `Messages` also covers the which-key ellipsis, framework-key descriptions (`withFrameworkKeyDescription`), prompt validation errors (templates with `{input}`, `{min}`, `{max}`, …) and severity icons and tags (`withIcon(level, …)`, `withTag(level, …)`); `Badge.of(…, label)`.
- `examples/gallery`: every exported factory on its own page, grouped by family, with one golden frame per factory; `GLYPHORA_GALLERY_EXPORT` and `scripts/render-gallery.sh` write each page as an SVG screenshot. A generic Props panel (`Prop.Number`/`Toggle`/`Choice`) edits the simple arguments of the `gauge`, `sparkline`, `barChart`, `progressBar`, `spinner` and `badge` pages live.
- `errorBoundary` logs a repeated failure at `SEVERE` once, then at `FINE`.
- `examples/scala-cli/hello.scala`: a single-file app run with `scala run`, no build tool.

### Changed

- `TuiApp.theme` defaults to `Theme.auto` instead of `Theme.Dark`.
- `TuiApp` captures `System.out` / `System.err` into the scrollback by default.
- `scrollView` scrolls the focused child into view.
- `dropdown` floats its list over the frame instead of reflowing its siblings; `.passThroughOutside` lets the click that closes it also reach the control beneath.
- `button` measures its own width, so `flow` and `.auto` lay buttons out by label.
- `withStyle` is a paint-time cascade (`StyleScopeElement`); elements built outside a view paint in the app's theme.
- Widget states redraw on mutation; a `requestRedraw()` after a state write is no longer needed.
- `markdown` renders GFM tables, nested lists, task lists and more highlighted fence languages.
- `ColorDepth.detect` honours `FORCE_COLOR`.
- Frames make two tree walks instead of six; key routing follows the recorded focus path, and mouse routing each input target's recorded path.
- A `lazyList` inside a `scrollView` shows the rows a jump scrolled to on the same frame (no blank frame); the container-query pre-pass paints only the way to the `responsive.local` nodes, so other widgets render once per frame.
- `ListView` costs the viewport, not the list; `DataTable` no longer scans for its selected key every frame.
- A mouse-capturing `TuiApp` turns on all-motion tracking when a frame draws a hover or pressed cue or `.pointer`; hovered and pressed marks follow a keyed control across a reshaped tree.
- Searched views cache their matches by content and query: a searched `scrollView` paints its whole content once per query instead of every frame, and a searched `log` re-matches only when its lines change.
- A soft-wrapped `textArea` moves Up/Down by wrapped row and re-wraps only the lines an edit changed.
- Every `scrollView` around a focused or `.ensureVisible` child scrolls to it, nested ones included.
- `terminal.Sgr`, `BufferExport.ansi` and `FrameEncoder.encodeLines` write through one SGR codec (`core.SgrCodec`); their bytes are unchanged.
- Captured `println` under `CaptureStdio.PrintAbove` reaches the scrollback in one trip per frame, not one per line.
- Asciicast recording encodes and writes on a background writer thread, flushed before `suspend` and on every exit.
- `ProgressTask` rate and ETA follow a ten-second sliding window (`rateWindow = None` for the old average).
- `Theme.auto.withX(…)` stays automatic: every builder applies to both the light and the dark variant.
- A mode 2048 in-band resize report fills the window-size pixel cache.
- `Effect.patterned` caches each progress step's evaluation while the content is unchanged: a radial reveal over 120x40 costs about a fifth of what it did (`EffectPatternBench`).
- `ScrollWindow.offsetForItems` reads a multi-row `ListView`'s heights in place, bounded by the viewport.
- `log` draws each line at its own `Line.alignment`, and its search highlight follows.

### Fixed

- `Pilot`'s default wait is 10 s (was 2 s): a cold test JVM's first frame on a loaded machine crossed 2 s and failed healthy tests with "did not go idle". `PromptComposerSpec` waits on the last query's completions rather than any popup naming "albert".

- Focused DSL text fields now move the terminal's hardware cursor, so screen readers and input-method popups follow the caret.
- `dropdown` no longer reflows its siblings or clips its list near the bottom edge.
- A click on a click-outside dialog's own border, title or caption no longer dismisses it.
- `ListView` no longer does O(n) work per frame, restoring its row virtualisation.
- `TextArea` undo no longer snapshots the whole document per keystroke; typing a word is one undo step.
- `each` scopes hooks under the item key, so focus and hook state share one identity.
- A `scrollView` that scrolls to reveal a child no longer paints its content twice on that frame, so `boundsOf` and the other recorded rects are never one frame stale.
- A mouse selection stays on its node when nodes are added elsewhere in the tree, and moves with the content when a `scrollView` scrolls.
- `scrollbar(…)` and `notice(…)` can be placed in a `grid` with `.at(row, col)`.
- One resize on a mode 2048 terminal (SIGWINCH plus the in-band report) delivers one `Event.Resize`, not two.
- `keepInlineRows` erases the rows below the kept ones on close.
- `CaptureStdio.PrintAbove` lines still queued when the loop closes reach the original stream instead of being lost.
- `hexViewer` pads the ASCII column of a short final row, so its closing bar lines up.
- `Patch.of` over two very different large texts no longer exhausts the heap.

### Breaking

Each item has a before/after migration note in
[Migrating to 0.20.0](website/docs/versioning.md#migrating-to-0200).

- `panel` style builders style the content; borders move to `.frameStyle(…)`.
- `Constraint` gained `Auto` and `Bounded`; `.minSize` / `.maxSize` compose with a size.
- `KeyBinding.triggers` is `Seq[KeySequence]`; a sequence prefix that is also a binding throws.
- Focused text fields consume editing chords; in `textArea`, `Ctrl+Y` yanks and redo is `Ctrl+Shift+Z`.
- `each` hook state starts fresh once; `ListState`, `MenuState`, `DropdownState` lose `new`; `TreeState` takes a type parameter.
- `MouseEvent` gained `clickCount`; consumed presses capture the pointer.
- `TerminalCapabilities` and `FrameworkKeys` gained fields (positional patterns break); `Event` gained `ColorSchemeChanged`.
- `FrameworkKeys` fields and `KeymapEntry.key` are `KeySequence` (were `KeyEvent`); a keymap's `#` after a space starts a comment (`\#` is the key).
- `AppServices`, `Notifications` and `RunnerHandle` gained abstract members.
- `Console` under the one import is glyphora's print-mode object.
- `Language` is an alias for the open `Lexer` trait; `responsive` is an object; `PanelElement` field `children` → `content`.
- `TextAreaOptions` field order changed (`syntax` is fourth); `Theme.apply` gained `components`.
- `scrollbar(…).at(offset)` → `.thumbAt(offset)`, `notice(…).at(time)` → `.stamped(time)`, so `.at(row, col)` places both in a `grid`.
- Soft-wrapped `textArea` Up/Down move by wrapped row; a selection follows its node, not the screen; `widgets.ScrollView` and `widgets.Searchable` gained a `contentIdentity` parameter after `showScrollbar` / `content`; `ExportOptions` gained `ansiColors`.

- `Prompt.form` goes back a field with Shift+Tab (`focus-previous`); Ctrl-U kills to the line start in its text fields.
- `TuiApp` gained an overridable `messages` member; an app that declares its own `messages` needs `override` or a rename.
- `Dialog` widens its box to fit its buttons, so a button row wider than the message is no longer dropped.
- An unfocused `confirmDialog` (and the new pickers) underlines its selection instead of painting the focus cue, so focus is visible.
- `dialog(…)` returns `DialogElement` (was `WidgetElement`); `ConfirmDialogElement` keeps its theme style in `bodyStyle`.
- `widget(…)` leaves no longer ignore `.fg`/`.bg`/`.style`/`withStyle`; search highlights take theme colours (Dark's current match is red, not bright red).
- `Messages` gained trailing fields (positional construction past `searchPlaceholder` breaks).
- `AnsiParser` / `Text.fromAnsi` expand tabs and apply `\r` as an overwrite instead of dropping both; `log` honours `Line.alignment`.
- `DiffViewOptions` gained `lexerFromPath` (after `lexer`, on by default) and `approximateNotice`; `Patch` gained `approximate`; a focused `diffView` consumes Left/Right/Enter and a click; `DataTableOptions` gained `multiLine` after `alignments`; `TreeNode` gained `id`; `TextAreaElement` and `PromptComposerElement` gained trailing fields; the YAML lexer reads a block scalar's lines as one string.
- `RunnerConfig.mouseCapture: Boolean` is now `mouse: MouseCaptureMode` (`MouseCaptureMode` gained `Off`); `RunnerConfig(mouseCapture = true)` becomes `RunnerConfig(mouse = MouseCaptureMode.Buttons)`. `withMouseCapture`, `withoutMouseCapture`, a derived `mouseCapture` and the positional Boolean arities still work.
- `Codec` text gains a leading `@<version>;` tag (untagged files still decode); `NonInteractivePolicy` gained `AwaitingIdle`; `AppServices` gained `taskbarState`.
