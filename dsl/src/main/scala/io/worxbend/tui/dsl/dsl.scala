package io.worxbend.tui.dsl

/** Caller-owned composer state; retained DSL spelling, implemented in the backend-independent widget tier. */
type PromptComposerState = io.worxbend.tui.widgets.PromptComposerState
val PromptComposerState: io.worxbend.tui.widgets.PromptComposerState.type = io.worxbend.tui.widgets.PromptComposerState

import io.worxbend.tui.core.{Color, Constraint, Flex, KeyEvent, MouseEvent, Span, Style}
import scala.concurrent.duration.{DurationInt, FiniteDuration}

// One import to rule them all: `import io.worxbend.tui.dsl.*` brings in TuiApp, Element, every factory,
// the styling/layout extensions, and the core vocabulary the examples need.
export Element.{
  accordion,
  animatedText,
  animatedTextAt,
  autocomplete,
  badge,
  barChart,
  bigText,
  breadcrumb,
  button,
  buttonGroup,
  calendar,
  canvas,
  chart,
  checkbox,
  clear,
  collapsible,
  colorPicker,
  column,
  confirmDialog,
  container,
  contextMenu,
  dataTable,
  datePicker,
  dialog,
  diffView,
  directoryTree,
  dock,
  drawer,
  dropdown,
  dualSparkline,
  each,
  errorBoundary,
  filePicker,
  flow,
  focusGroup,
  gauge,
  grid,
  heatmap,
  hexViewer,
  histogram,
  horizontalBarChart,
  image,
  indeterminateBar,
  indeterminateBarAt,
  input,
  inspect,
  interactiveWidget,
  layers,
  lazyList,
  line,
  linearSpinner,
  linearSpinnerAt,
  link,
  list,
  log,
  logConsole,
  markdown,
  markdownStream,
  marquee,
  marqueeAt,
  memo,
  menu,
  menuBar,
  multiProgress,
  notice,
  numberInput,
  orbitSpinner,
  orbitSpinnerAt,
  paginator,
  panel,
  pieChart,
  pixelImage,
  placeholder,
  popover,
  portal,
  positioned,
  progressBar,
  promptComposer,
  qrCode,
  radioGroup,
  rangeSlider,
  responsive,
  row,
  rule,
  scrollbar,
  scrollView,
  searchBar,
  select,
  selectionList,
  skeleton,
  skeletonAt,
  slider,
  spacer,
  sparkline,
  spinner,
  spinnerAt,
  spinnerGrid,
  spinnerGridAt,
  splitPane,
  stackedBarChart,
  styledTable,
  tabbedContent,
  table,
  tabs,
  tagInput,
  templateInput,
  terminalView,
  text,
  textArea,
  timePicker,
  toggle,
  toolbar,
  tooltip,
  tree,
  treeTable,
  widget,
  window,
  windowStack,
  wizard,
}
// Form and table signatures are part of the one-import application surface too. `Codec` is the context bound of `persisted`, and
// an app teaching the derivation about its own type writes `given Codec[Mine] = Codec.atom(...)`, so it is named here;
// `deriveCodec`, `deriveForm`, and `deriveTable` (along with `FormFieldType`/`TableCellType`) stay behind the macros
// import, because `Codec.derived` already summons `deriveCodec` for every mirrored type and the explicit derivations
// are only ever written beside a type definition.
export io.worxbend.tui.macros.{
  Codec,
  DerivedField,
  FieldValidation,
  FormSpec,
  TableColumnAlign,
  TableColumnSpec,
  TableSpec,
}
// `inspect(value)` takes a `Pretty[A]`, and an app redacting a field writes `given Pretty[Secret] = Pretty.atom(...)`.
export io.worxbend.tui.macros.{Pretty, PrettyEntry, PrettyField, PrettyShape}

// Every core type the exported API's own signatures mention, so a view never needs a second import.
//
// The rule this block and the three below are kept to: if a name appears in the signature of anything this package
// exports — a factory's parameter, or a *member* of an exported type that a view, a theme or a config has to write —
// it is re-exported here. `ChartOptions` carries a `LegendConstraints`, `ScrollbarOptions` a `ScrollbarSide`,
// `OrbitSpinnerOptions` a `SpinDirection`, `Style.withUnderlineStyle` takes an `UnderlineStyle`, `Buffer.get` returns a
// `Cell` and `Signal.apply` wants a `SignalEquality`, so each of those is here too; each spent several releases
// missing, which is what `OneImportSurfaceSpec` now reads the constructors out of the sources to prevent. The
// regression tests are that suite, `OneImportSpec` (compiled from a package other than this one) and the examples
// directory — ten of the thirteen example apps take `io.worxbend.tui.dsl.*` and nothing else from glyphora;
// `form-demo` adds only `io.worxbend.tui.macros.deriveForm`, `loadtest` separately imports `io.worxbend.tui.runtime.Async`,
// and `zio-monitor` imports `io.worxbend.tui.zio.*`. An example that needs a second glyphora import means this list is short.
//
// The boundary runs where a name stops being something an application *writes* and becomes something it would only
// write while implementing a lower tier. Backend-implementation vocabulary (`TerminalCapabilities`, `Support`,
// `WindowSize`, `CursorShape`, …), `Frame` (the `ElementHost` embedding seam for a host that already owns a
// `TerminalRunner`), the `Buffer`/`Line`/`Span` encoding knobs (`DiffDirective`, `TrailingCellPolicy`, `WidthMode`,
// `StyledGrapheme`), the `deriveForm`/`FormFieldType`/`deriveTable`/`TableCellType`/`Field` derivation extension points
// and the `hex"…"` colour
// literal stay behind `io.worxbend.tui.terminal`, `core` and `macros` on purpose: the code that needs them is already
// a backend, a widget or a derivation, and is reaching into that module deliberately. (`key"…"` *is* forwarded, below,
// because a binding is written in every app; a colour literal is written in a theme, which is `core` territory.)
//
// `core.Progress` is the deliberate omission from the motion group (`Easing`, `Effect`, `Spring`, `Tween`): it is the
// shared time-to-position arithmetic those four and the animated widgets are built *from*, so it belongs to whoever
// writes a widget, not to whoever writes a view. Widget authors already import `io.worxbend.tui.core`.
export io.worxbend.tui.core.{
  Alignment,
  AnsiParser,
  Buffer,
  Cell,
  CellFilter,
  Color,
  ColorScheme,
  Constraint,
  CrossAlign,
  Direction,
  Easing,
  Effect,
  Flex,
  GlyphSupport,
  Interpolable,
  KeyCode,
  KeyEvent,
  Line,
  Masked,
  Measured,
  MediaKey,
  ModifierKey,
  MouseButton,
  MouseEvent,
  MouseEventKind,
  MotionDirection,
  Pattern,
  ColorTarget,
  Position,
  Rect,
  Rgb,
  Size,
  Span,
  Spring,
  GridCell,
  StatefulWidget,
  Style,
  TerminalEmulator,
  Text,
  Tween,
  UnderlineStyle,
  Versioned,
  VersionedState,
  Widget,
  RgbaImage,
  GraphicPlacement,
  GraphicCrop,
  GraphicPayload,
}

/** The modifier bitset carried by [[KeyEvent]] and [[MouseEvent]].
  *
  * Written out as a type alias plus a value alias rather than added to the `export` above on purpose: an `export`ed
  * *opaque* type loses its companion's extension methods at the re-export site, so
  * `KeyModifiers.Ctrl | KeyModifiers.Shift` would not compile for an application that only wrote
  * `import io.worxbend.tui.dsl.*`. The explicit pair keeps `|`, `hasAny`, `hasAll`, `names` and `show` reachable.
  *
  * [[Modifiers]] below is spelled the same way for the same reason. Plain classes and enums are unaffected, which is
  * why everything else here is an `export`.
  */
type KeyModifiers = io.worxbend.tui.core.KeyModifiers
val KeyModifiers: io.worxbend.tui.core.KeyModifiers.type = io.worxbend.tui.core.KeyModifiers

/** The text-attribute bitset carried by [[Style]] — bold, dim, italic, underline, reverse, and the rest.
  *
  * Named by the exported API's own signatures (`Style.modifiers` returns one, `Style.without(flags: Modifiers)` takes
  * one), so leaving it out would make those two members unusable from a `dsl`-only import. Written as a type alias plus
  * a value alias, not an `export`, for the reason given on [[KeyModifiers]]: it is an opaque type, and an exported
  * opaque type loses its companion's extension methods (`|`, `hasAny`, `hasAll`, `names`, `show`).
  *
  * [[Borders]] below is the third opaque type in the library and is spelled the same way for the same reason.
  */
type Modifiers = io.worxbend.tui.core.Modifiers
val Modifiers: io.worxbend.tui.core.Modifiers.type = io.worxbend.tui.core.Modifiers

/** Which sides of a `panel`'s frame are drawn — `Borders.Top | Borders.Left`, `Borders.All`, `Borders.None`.
  *
  * Named by `PanelElement.borders(sides)`, so an application that wants a half-framed pane has to be able to write the
  * value. It used to be reachable only through `widgets.Block`, which meant a second import for one bitset.
  *
  * The third opaque type in the library, and written as a type alias plus a value alias rather than an `export` for the
  * reason given on [[KeyModifiers]]: an exported opaque type loses its companion's extension methods, and without `|`
  * the sides could not be combined at all.
  */
type Borders = io.worxbend.tui.widgets.Borders
val Borders: io.worxbend.tui.widgets.Borders.type = io.worxbend.tui.widgets.Borders

/** `key"ctrl+s"` — a key spec the compiler checks, giving back the [[KeyEvent]] it names.
  *
  * The same value `KeyEvent.parse("ctrl+s")` produces, except that a spec the parser rejects — `ctlr+s`, a key name
  * that does not exist, a Ctrl combination no terminal can deliver — stops the build with the parser's own message
  * rather than throwing when the binding is first declared. Pass it wherever a `KeyEvent` is taken:
  * `.onKey(key"ctrl+s") { … }` on an element, or `binding(key"ctrl+s", "ctrl+s", "save") { … }`.
  *
  * Written out here rather than `export`ed for a mechanical reason: an extension method on `StringContext` cannot be
  * re-exported, so the one-import promise needs the forwarder. Its body is the same macro call `tui-core` declares, so
  * there is one implementation and not two. Only a literal can be checked; a spec assembled at run time keeps going
  * through [[io.worxbend.tui.core.KeyEvent.parse KeyEvent.parse]].
  */
extension (inline sc: StringContext)
  inline def key(inline args: Any*): KeyEvent = ${ io.worxbend.tui.core.KeySpecLiteral.expand('sc, 'args) }

/** `markup"[bold red]error[/] in [link=$url]$file[/]"` — a [[Text]] written as a literal with inline style tags, the
  * tag names and their nesting checked by the compiler.
  *
  * Forwarded here for the same mechanical reason as [[key]]: an extension method on `StringContext` cannot be
  * re-exported, and a styled message is written in every app's views. The body is the same macro call `tui-core`
  * declares, so there is one implementation and not two. Show the result with `text(markup"…")`. The tag vocabulary is
  * documented on the `markup` interpolator in `io.worxbend.tui.core`; an interpolated value is always text, never
  * markup.
  */
extension (inline sc: StringContext)
  inline def markup(inline args: Any*): Text = ${ io.worxbend.tui.core.MarkupLiteral.expand('sc, 'args) }

// `AsyncErrorHandler` and `QueuedTaskFailures` are here for the same reason as everything else in this block: they are
// named by signatures this package already exports. `Async.run`'s `onError` parameter takes an `AsyncErrorHandler`, and
// installing a `given` one is the documented way to decide where a background failure is reported;
// `RunnerError.QueuedTask(failures)` and `RunnerError.Backend(_, queuedTasks)` both carry a `QueuedTaskFailures`, so an
// app that pattern-matches the error `run()` hands back has to be able to name the payload. `CompletedFrame` is here for
// the same reason: an app that installs `RunnerConfig(onFrame = ...)` writes the type of that lambda's parameter in its
// own source.
export io.worxbend.tui.runtime.{
  A11yAudit,
  A11yFinding,
  A11yRule,
  Async,
  AsyncErrorHandler,
  Cancelable,
  CaptureStdio,
  CompletedFrame,
  Computed,
  Derived,
  Frame,
  FrameTiming,
  JulBridge,
  LatestFrameObserver,
  LogLevel,
  LogRecord,
  LogRing,
  NonInteractivePolicy,
  Persisted,
  QueuedTaskFailures,
  Reactive,
  ReactiveScope,
  RenderTaskErrorHandler,
  RenderThread,
  RunnerConfig,
  RunnerError,
  Signal,
  SignalEquality,
  Store,
  TaskScope,
  Viewport,
}
// The terminal vocabulary [[TuiApp]]'s own lifecycle seams are typed in: `runWith` takes a `Backend`, `createBackend`
// returns `Either[BackendError, Backend]`, and `colorDepth` returns a `ColorDepth`. Overriding either seam — the
// documented way to draw on something other than JLine's controlling terminal, or to pin a palette — is a supported
// thing for an application to do, so the names those overrides have to write belong here rather than behind a second
// import. `JLine3Backend` and `HeadlessBackend` are deliberately left out: neither is named by a signature this
// package exposes, and the code that constructs one (a `main` wiring a custom terminal, a test wiring `Pilot`) is
// already reaching into `tui-terminal` or `tui-test` on purpose.
export io.worxbend.tui.terminal.{
  ImageProtocol,
  Backend,
  BackendError,
  ColorDepth,
  MouseCaptureMode,
  PointerShape,
  TerminalGlyphs,
}
export io.worxbend.tui.terminal.TaskbarState

/** `light` on a light terminal, `dark` on a dark one — and on one that could not say, because dark is what every
  * terminal was assumed to be before any of them could be asked.
  *
  * The scheme is read reactively through the app's [[AppServices.colorScheme]], so a view that calls this recomputes
  * when the terminal flips its theme under the app (mode 2031). Inside a `TuiApp` the services resolve on their own; a
  * helper written elsewhere takes `(using AppServices)` as it would to raise a toast. Outside any run
  * [[AppServices.NoOp]] reports `Unknown`, so the dark colour wins.
  *
  * This picks a colour by the *terminal's* scheme, not by the app's theme: an app that pinned `Theme.HighContrast`
  * still gets the colour that reads on the background the user actually has.
  */
def lightDark(light: Color, dark: Color)(using scope: ReactiveScope, services: AppServices): Color =
  services.colorScheme.get match
    case ColorScheme.Light => light
    case _                 => dark
// The widget-level vocabulary an application names directly, in three groups:
//   * the enums and presets a call site passes by name (severities, animation presets, badge variants),
//   * every caller-owned `*State` and content value a DSL factory *requires* — `list(items, state)` cannot be called
//     without naming `ListState`, so omitting it from here would break the one-import promise above outright, and
//   * the parameter bundles and named pairs the factories forward to their widgets — `chart` cannot be spelled without
//     `Bounds`, a keyed table without `KeyedRow`, and an element's `options` field is named the moment a view copies
//     one field of it.
export io.worxbend.tui.widgets.{
  BadgeVariant,
  BlockTitle,
  BorderType,
  Bounds,
  BarChartOptions,
  BarSet,
  CalendarOptions,
  CanvasResolution,
  ChartOptions,
  AccordionState,
  ColorPickerState,
  ColorPickerMode,
  ColorPickerField,
  ColorChannel,
  InspectState,
  ToolbarState,
  WindowMode,
  WindowState,
  WindowStack,
  ContextMenuState,
  MenuBarMenu,
  MenuBarState,
  TagInputState,
  WizardState,
  ColorRamp,
  ColumnSort,
  DataTable,
  DataTableOptions,
  DataTableState,
  DatePickerState,
  Dataset,
  DirectoryEntry,
  DirectoryListing,
  DirectoryLoadRequest,
  DirectoryLoadState,
  DirectoryTreeState,
  DropdownState,
  GraphType,
  GridPhase,
  HeatmapOptions,
  HexViewerState,
  HighlightSpacing,
  Histogram,
  HistogramBucket,
  HistogramOptions,
  Image,
  IndeterminateMotion,
  KeyedRow,
  LinearAxis,
  LinearFlow,
  LinearPath,
  LinearTrail,
  Language,
  LegendConstraints,
  ListDirection,
  ListState,
  LazyListState,
  LogState,
  MapResolution,
  Marker,
  MarkdownTheme,
  MarkdownOptions,
  MarkdownSanitizer,
  MarkdownStream,
  MultiProgressOptions,
  ProgressColumn,
  ProgressTask,
  Lexer,
  LexedLine,
  LexState,
  TableOverflow,
  TextAreaOptions,
  Clipboard,
  EditBuffer,
  EditBufferMode,
  EditKeymap,
  KillRing,
  TextPosition,
  VimMode,
  MenuEntry,
  MenuState,
  MergeStrategy,
  NoticeLevel,
  OrbitPath,
  OrbitSpinnerOptions,
  OrbitTrail,
  Overflow,
  Padding,
  Paging,
  Painter,
  ProgressLabel,
  PrettyValue,
  ProgressPreset,
  QrEcc,
  RangeSliderState,
  RangeThumb,
  ScrollbarOptions,
  ScrollbarSide,
  ScrollViewState,
  SearchMatch,
  SearchState,
  Shadow,
  ShadowFill,
  Shape,
  SliderRange,
  SortDirection,
  SparkDirection,
  SpinDirection,
  SpinnerPreset,
  SyntaxHighlighter,
  SyntaxTheme,
  TableCell,
  TableRow,
  TableRows,
  TerminalViewOptions,
  TerminalViewState,
  TextAreaState,
  TextEffect,
  TextInputState,
  TextRange,
  TimeField,
  TimePickerState,
  TitlePosition,
  TreeNode,
  TreeState,
  TreeTable,
  Patch,
  PatchError,
  FilePatch,
  Hunk,
  DiffLine,
  DiffLayout,
  DiffView,
  DiffViewOptions,
  DiffViewState,
  PixelImage,
  PixelImageOptions,
  ImageBlitter,
  ImageFit,
  ImageLoader,
}

/** The shape of an app's `view` (and any sub-view helper): a computation, run under a tracking [[ReactiveScope]] *and*
  * the app's [[Theme]], that produces the current [[Element]] tree. Reading a `Signal` inside it subscribes the next
  * redraw. Mirrors terminus's `type Program[A] = Terminal ?=> A` — one named shape every view has.
  *
  * The theme is part of the shape rather than something `TuiApp` installs around the call, because a given installed
  * around the call is not in scope *inside* the body: an app that overrode `theme` and then wrote `statusBar(bindings)`
  * in its own `view` used to silently resolve against `Theme.Dark`. Carrying it in the type means the compiler hands
  * every themed helper the app's own theme, wherever the helper is written.
  */
type View = (ReactiveScope, Theme) ?=> Element

/** A styled run of text: `"OK".styled(_.withFg(Color.Green))` is the [[Span]] the [[Element.line]] factory takes.
  *
  * A plain extension method rather than an implicit `Conversion`, so no call site needs a language import — the same
  * choice `Layout.apply`'s `Int | Double | Constraint` overload makes. It lives in this package, not in `tui-core`
  * beside `Span` itself, because an extension method is only found through an `import` of the scope that defines it:
  * declared in `core` it would need a second import at every view, which is precisely the ceremony
  * `import io.worxbend.tui.dsl.*` exists to remove.
  */
extension (content: String)
  def styled(transform: Style => Style): Span = Span(content, transform(Style.Default))

  /** Shorthands for the handful of transforms that appear in nearly every view, so `line("press ", "q".bold, " to
    * quit")` reads as the sentence it is rather than as `"q".styled(_.bold)`. Anything past these — a blink, a
    * background *and* a foreground and two attributes — goes through [[styled]], which is the general form and is not
    * going anywhere.
    */
  def bold: Span       = styled(_.bold)
  def dim: Span        = styled(_.dim)
  def italic: Span     = styled(_.italic)
  def underline: Span  = styled(_.underline)
  def reverse: Span    = styled(_.reverse)
  def crossedOut: Span = styled(_.crossedOut)

  /** Foreground colour, spelled `fg`/`bg` as it is on an element and on `Style` itself. */
  def fg(color: Color): Span = styled(_.withFg(color))

  /** Background colour. */
  def bg(color: Color): Span = styled(_.withBg(color))

/** The same shorthands one step along, so a marked-up run can be marked up again: `"q".bold.fg(Color.Cyan)`.
  *
  * They are on [[Span]] rather than only on `String` because `"q".bold` is already a `Span`, and without this block the
  * second call in that chain would have nothing to attach to. Each one layers onto the style the span already carries
  * instead of starting from `Style.Default`, which is what `Span.styled` — a real member, not an extension — does.
  */
extension (span: Span)
  def bold: Span       = span.styled(_.bold)
  def dim: Span        = span.styled(_.dim)
  def italic: Span     = span.styled(_.italic)
  def underline: Span  = span.styled(_.underline)
  def reverse: Span    = span.styled(_.reverse)
  def crossedOut: Span = span.styled(_.crossedOut)

  /** Foreground colour, layered over whatever the span already had. */
  def fg(color: Color): Span = span.styled(_.withFg(color))

  /** Background colour, layered over whatever the span already had. */
  def bg(color: Color): Span = span.styled(_.withBg(color))

/** Alignment and inter-child spacing for the containers that lay children out along an axis — `row`, `column`, and
  * `panel`, which stacks its children with the same widget `column` does.
  *
  * Typed to [[FlexContainer]] rather than to every element: `text("x").center` used to compile and do nothing, which is
  * the kind of silence a fluent API should not have. Each call gives back the container's own type, so the builders
  * chain in any order.
  */
extension [E <: FlexContainer](container: E)

  /** How the space children leave over is distributed. Only bites when space is actually left over — a `.fill` child
    * takes it all, deliberately.
    */
  def flex(mode: Flex): container.Self = container.withFlex(mode)

  /** Extra blank cells inserted between neighbouring children. */
  def gap(cells: Int): container.Self = container.withSpacing(cells)

  def center: container.Self       = container.withFlex(Flex.Center)
  def spaceBetween: container.Self = container.withFlex(Flex.SpaceBetween)
  def spaceAround: container.Self  = container.withFlex(Flex.SpaceAround)
  def spaceEvenly: container.Self  = container.withFlex(Flex.SpaceEvenly)
  def flexEnd: container.Self      = container.withFlex(Flex.End)

/** Fluent styling — each call returns a new element of the same type, so the builders chain in any order. */
extension [E <: Element](element: E)

  def styled(transform: Style => Style): element.Self =
    element.withProps(element.props.copy(style = transform(element.props.style)))

  def bold: element.Self      = element.styled(_.bold)
  def dim: element.Self       = element.styled(_.dim)
  def italic: element.Self    = element.styled(_.italic)
  def underline: element.Self = element.styled(_.underline)
  def reverse: element.Self   = element.styled(_.reverse)

  /** Slow blink. Widely ignored, and disabled outright in some terminals and by some accessibility settings, so never
    * carry meaning in it alone — pair it with a colour or a word.
    */
  def blink: element.Self = element.styled(_.blink)

  /** Paints the text in the background colour, so it occupies its cells but cannot be read — a password field's
    * masking, a spoiler. It is *not* a security measure: the characters are still in the terminal's buffer and are
    * still copied by a selection.
    */
  def hidden: element.Self = element.styled(_.hidden)

  /** A line struck through the text — a removed line in a diff, a completed to-do. */
  def crossedOut: element.Self = element.styled(_.crossedOut)

  /** Turning an attribute *off*, which is not the same as never turning it on.
    *
    * A `Style` records what it was asked to clear as well as what it was asked to set, so `.notBold` on a child of a
    * bold container removes the bold rather than being ignored the way a `Style.Default` would be. Without these, an
    * element inside a styled ancestor had no way to opt out of one attribute while keeping the rest.
    */
  def notBold: element.Self       = element.styled(_.notBold)
  def notDim: element.Self        = element.styled(_.notDim)
  def notItalic: element.Self     = element.styled(_.notItalic)
  def notUnderline: element.Self  = element.styled(_.notUnderline)
  def notReverse: element.Self    = element.styled(_.notReverse)
  def notBlink: element.Self      = element.styled(_.notBlink)
  def notHidden: element.Self     = element.styled(_.notHidden)
  def notCrossedOut: element.Self = element.styled(_.notCrossedOut)

  /** Back to the terminal's own default foreground colour, whatever the surrounding elements set. The counterpart of
    * [[fg]], and the colour equivalent of the `not*` builders above.
    */
  def withoutFg: element.Self = element.styled(_.withoutFg)

  /** Back to the terminal's own default background colour. */
  def withoutBg: element.Self = element.styled(_.withoutBg)

  /** Foreground colour. Named `fg`/`bg` to match `Style.withFg`/`withBg` and the vocabulary every other terminal
    * toolkit uses; the older `.color`/`.background` pair was a fourth spelling of the same two ideas.
    */
  def fg(c: Color): element.Self = element.styled(_.withFg(c))

  /** Background colour. */
  def bg(c: Color): element.Self = element.styled(_.withBg(c))

  /** Scales the rendered opacity of this element and its subtree over whatever is drawn beneath it (`0.0` fully
    * transparent, `1.0` fully opaque). Values outside `0.0..1.0` are clamped; `NaN` is treated as `0.0`.
    */
  def opacity(alpha: Double): element.Self =
    element.withProps(element.props.copy(opacity = clampAlpha(alpha)))

  /** Composites a uniform colour tint (scrim) over this element and its subtree at `alpha` (`0.0` unchanged, `1.0`
    * solid `color`). Values outside `0.0..1.0` are clamped; `NaN` is treated as `0.0`.
    */
  def tint(color: Color, alpha: Double): element.Self =
    element.withProps(element.props.copy(tint = Some((color, clampAlpha(alpha)))))

  /** Controls paint ordering inside `layers` and among queued `portal`s. Lower values paint first; equal values keep
    * their exact declaration/render order.
    */
  def zIndex(z: Int): element.Self =
    element.withProps(element.props.copy(zIndex = z))

  /** Attaches a hover/focus tooltip to this element: once the pointer rests on it or focus stays inside it for `delay`,
    * `widgets.Tooltip` floats via `PortalQueue` with viewport-safe placement (`Popups.placeVertically`).
    */
  def tooltip(text: String, delay: FiniteDuration = 400.millis): TooltipElement =
    TooltipElement.around(element, text, delay)

  /** A handler returning `true` consumes the event; `false` lets it continue to the next candidate.
    *
    * Handlers compose rather than replace one another: the most recently added runs first, and its `false` falls
    * through to whatever was already on the element. That is what lets a helper hand back an element with a binding on
    * it and a call site add a second binding without silently erasing the first — which is what a plain overwrite did,
    * with no error and no warning to say so. `onKey` in `Grammar.scala` has always composed this way; this is the raw
    * builder catching up with it.
    */
  def onKeyEvent(handler: KeyEvent => Boolean): element.Self =
    element.withProps(element.props.copy(onKey = Some(composeHandler(element.props.onKey, handler))))

  /** Handles paste on the focused leaf before its default behavior; paste never invokes app bindings. */
  def onPaste(handler: String => Boolean): element.Self =
    element.withProps(element.props.copy(onPaste = Some(composeHandler(element.props.onPaste, handler))))

  /** A handler for a key coming back *up*, composing with any already on the element exactly as [[onKeyEvent]] does.
    *
    * Best-effort by nature. A release only exists when the application set `RunnerConfig.keyEventTypes` and the
    * terminal speaks the kitty keyboard protocol; everywhere else this handler is simply never called, so it belongs on
    * features that enrich an interaction (releasing a held key to stop a repeat, say) and never on the only path to an
    * action.
    *
    * A release is offered to the focused element and its ancestors and nowhere else: no built-in behaviour runs for it,
    * and it does not reach `TuiApp.bindings`.
    */
  def onKeyRelease(handler: KeyEvent => Boolean): element.Self =
    element.withProps(element.props.copy(onKeyUp = Some(composeHandler(element.props.onKeyUp, handler))))

  /** A mouse handler, composing with any already on the element exactly as [[onKeyEvent]] does. */
  def onMouseEvent(handler: MouseEvent => Boolean): element.Self =
    element.withProps(element.props.copy(onMouse = Some(composeHandler(element.props.onMouse, handler))))

  /** Opts a non-interactive element into the tab order (interactive elements are focusable by default). */
  def focusable: element.Self =
    element.withProps(element.props.copy(focusable = true))

  /** Disables this element and everything inside it while `condition` holds: the subtree leaves the tab order (`Tab`
    * skips it, `focusTo` refuses it), none of its handlers or built-in behaviours run — a click on a disabled button
    * neither activates it nor moves focus, though it still lands there rather than falling through to what is drawn
    * underneath — and every interactive node in it draws in the theme's `disabled` style. The pointer over it is
    * `PointerShape.NotAllowed`. A disabled node stays in the tree and keeps painting, so the layout does not shift; the
    * element-tree snapshot marks it `disabled`.
    *
    * `condition` is the usual shape: `button("Save")(save()).disabled(!form.isValid)`.
    */
  def disabled(condition: Boolean = true): element.Self =
    element.withProps(element.props.copy(disabled = condition))

  /** The style layered over this element while the pointer rests on it. Needs mouse-motion tracking, which a `TuiApp`
    * turns on by itself once a frame asks for a hover cue — see `RunnerConfig.withMouse(MouseCaptureMode.AllMotion)`
    * for an embedding host. Only the innermost target under the pointer is hovered, so a container's cue shows where
    * none of its children is.
    */
  def hoverStyle(style: Style): element.Self =
    element.withProps(element.props.copy(hoverStyle = Some(style)))

  /** The style layered over this element from a button going down on it to the release, wherever that lands. */
  def pressedStyle(style: Style): element.Self =
    element.withProps(element.props.copy(pressedStyle = Some(style)))

  /** Draws this element as `role` from the app's theme instead of its node type's own role —
    * `button("Save")(save()).variant(ButtonRole.Primary)`. The styles are looked up when the frame is painted, with the
    * hierarchical fallback [[Theme.component]] describes, so a theme with nothing for the role draws the element as it
    * would have been drawn without the call.
    */
  def variant(role: ComponentRole): element.Self =
    element.withProps(element.props.copy(variant = Some(role)))

  /** Keeps `Tab` and `Shift+Tab` inside this subtree while focus is in it — for a popover or an inline editor that is
    * not a modal layer but should still hold the keyboard until it is dismissed. Focus gets in the usual ways (a click,
    * `.autofocus`, `focusTo`); getting out is the app's call, by moving focus from code or removing the subtree. A
    * pushed modal `Screen` needs none of this: the layer below it is already out of the tab order.
    */
  def trapFocus: element.Self =
    element.withProps(element.props.copy(trapFocus = true))

  /** Asks for the keyboard when this element first appears — a search box on a screen that opens, the first field of a
    * form, the default button of a dialog. Without it, focus starts on whichever focusable happens to come first in the
    * tab order, and an app that wanted otherwise had to reach into the framework's own focus bookkeeping, which is not
    * public.
    *
    * It fires *once*, on the frame the element appears in, and never again while it stays in the tree: an element that
    * re-claimed focus every frame would make Tab useless, because the next render would take the keyboard straight
    * back. It also opts the element into the tab order, the way `.focusable` does, so it works on a non-interactive
    * element too.
    *
    * Pair it with [[key]]. "Has this element appeared?" is answered by the focus key when there is one and by the
    * element's position in the tab order otherwise, so an unkeyed autofocusing element that *moves* — because something
    * above it appeared — reads as a new element and claims focus a second time.
    *
    * If two elements ask at once, the first in the tab order wins.
    */
  def autofocus: element.Self =
    element.withProps(element.props.copy(focusable = true, autofocus = true))

  /** A stable focus identity: focus follows this key across renders even when the tree changes shape (without a key,
    * focus is positional and can jump when elements appear or disappear).
    */
  def key(name: String): element.Self =
    element.withProps(element.props.copy(focusKey = Some(name)))

  /** Assigns a stylesheet `#id` selector identity to this element. Blank names clear the id. */
  def id(name: String): element.Self =
    val trimmed = name.trim
    element.withProps(element.props.copy(styleId = Option.when(trimmed.nonEmpty)(trimmed)))

  /** Adds one or more stylesheet `.class` names to this element (whitespace-separated tokens are also split). */
  def classes(names: String*): element.Self =
    val added = names.iterator.flatMap(_.split("\\s+")).map(_.trim).filter(_.nonEmpty).toSet
    if added.isEmpty then element.withProps(element.props)
    else element.withProps(element.props.copy(styleClasses = element.props.styleClasses ++ added))

/** Layout constraints — how much space the element claims inside its container. */
extension [E <: Element](element: E)

  def length(cells: Int): element.Self = sized(element, Constraint.Length(cells))
  def percent(pct: Int): element.Self  = sized(element, Constraint.Percentage(pct))
  def fill: element.Self               = sized(element, Constraint.Fill(1))
  def fill(weight: Int): element.Self  = sized(element, Constraint.Fill(weight))

  /** Exactly as big as the content measures along the container's axis — its [[Element.intrinsicHeight]] in a `column`,
    * its [[Element.intrinsicWidth]] in a `row` — or a `.fill` when the content cannot say.
    */
  def auto: element.Self = sized(element, Constraint.Auto)

  /** A floor of `cells`. On its own it is a `Constraint.Min` — the floor plus a share of the leftover. Combined with a
    * size, before or after it — `.minSize(20).maxSize(60).fill`, `.auto.minSize(8)` — it bounds that size instead: the
    * element gets what the size gives it, but never fewer than `cells`.
    */
  def minSize(cells: Int): element.Self =
    constrained(
      element,
      element.props.constraint match
        case None | Some(Constraint.Min(_))         => Constraint.Min(cells)
        case Some(Constraint.Max(max))              => Constraint.Bounded(cells, max, Constraint.Fill(1))
        case Some(Constraint.Bounded(_, max, base)) => Constraint.Bounded(cells, max, base)
        case Some(base)                             => Constraint.Bounded(cells, Int.MaxValue, base),
    )

  /** A ceiling of `cells`; the mirror of [[minSize]]. On its own it is a `Constraint.Max` — leftover space up to the
    * cap — and combined with a size it bounds that size.
    */
  def maxSize(cells: Int): element.Self =
    constrained(
      element,
      element.props.constraint match
        case None | Some(Constraint.Max(_))         => Constraint.Max(cells)
        case Some(Constraint.Min(min))              => Constraint.Bounded(min, cells, Constraint.Fill(1))
        case Some(Constraint.Bounded(min, _, base)) => Constraint.Bounded(min, cells, base)
        case Some(base)                             => Constraint.Bounded(0, cells, base),
    )

  /** An exact fraction of the container: `.ratio(1, 3)` claims a third. The whole-number companion to [[percent]], for
    * the splits a percentage cannot say without truncating — `Layout`'s own advice for exact thirds.
    */
  def ratio(numerator: Int, denominator: Int): element.Self =
    sized(element, Constraint.Ratio(numerator, denominator))

  /** Where this element sits across its container's axis — horizontally in a `column`, vertically in a `row` — instead
    * of the container's own `.alignItems(...)`. Anything but `CrossAlign.Stretch` shrinks it to its measured size, and
    * an element that cannot measure itself stretches whatever is asked.
    */
  def alignSelf(align: CrossAlign): element.Self =
    element.withProps(element.props.copy(alignSelf = Some(align)))

  /** Asks the enclosing `scrollView` to scroll this element into view on the frame it appears or is first marked — the
    * selected row of a long list, the line a search landed on. Marking it again on later frames does not pull the view
    * back each time, so the reader can still scroll away; take the mark off and put it back to ask again.
    */
  def ensureVisible: element.Self =
    element.withProps(element.props.copy(ensureVisible = true))

  /** Pins this element at the top of an enclosing vertical `scrollView` while sibling rows scroll underneath.
    *
    * Applies to a direct child of `scrollView` or of the `column` inside it. Pinned rows stay inside the scroll view's
    * viewport (stopping left of the vertical scrollbar and above the horizontal scrollbar) and keep accurate
    * screen-space focus and hit-testing coordinates.
    */
  def sticky: element.Self =
    element.withProps(element.props.copy(sticky = true))

private def constrained(element: Element, constraint: Constraint): element.Self =
  element.withProps(element.props.copy(constraint = Some(constraint)))

/** Sets `base` as the element's size, keeping any floor or ceiling `.minSize` / `.maxSize` already put on it. */
private def sized(element: Element, base: Constraint): element.Self =
  constrained(
    element,
    element.props.constraint match
      case Some(Constraint.Bounded(min, max, _)) => Constraint.Bounded(min, max, base)
      case Some(Constraint.Min(min))             => Constraint.Bounded(min, Int.MaxValue, base)
      case Some(Constraint.Max(max))             => Constraint.Bounded(0, max, base)
      case _                                     => base,
  )

/** `handler` first, then whatever handler was already attached: handlers compose rather than replace, so the most
  * recently added runs first and its `false` falls through to the previous one.
  */
private def composeHandler[E](previous: Option[E => Boolean], handler: E => Boolean): E => Boolean =
  event => handler(event) || previous.exists(_(event))

private def clampAlpha(alpha: Double): Double =
  if alpha.isNaN then 0.0 else math.max(0.0, math.min(1.0, alpha))
