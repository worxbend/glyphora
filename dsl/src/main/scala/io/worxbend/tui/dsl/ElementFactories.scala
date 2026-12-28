package io.worxbend.tui.dsl

// First on purpose, and named by no exported factory's signature: resolving this import's `io` is what completes the
// package's `export Element.{…}`, which needs every signature below. Were it an import those signatures use, an
// incremental compile of this file with dsl.scala would fail with "Cyclic reference involving val <import>" —
// FactoryImportOrderSpec explains the cycle and keeps it from coming back.
import io.worxbend.tui.terminal.PointerShape

import io.worxbend.tui.core.{Constraint, Direction, Line, Rect, RgbaImage, Size, Span, Style, Text, Widget}
import io.worxbend.tui.runtime.{LogRing, ReactiveScope, Signal}
import io.worxbend.tui.widgets.TableRow
import io.worxbend.tui.widgets as w

import scala.concurrent.duration.FiniteDuration

/** The factory set behind `object Element`, which mixes it in and adds nothing else.
  *
  * It is a trait rather than the object itself for one mechanical reason: a companion object has to share a file with
  * its trait, and `trait Element` plus 350 lines of factories in one file is what this split exists to undo. Call
  * everything here as `Element.text(...)`, or unqualified after `import io.worxbend.tui.dsl.*` — the package re-exports
  * every factory.
  *
  * A factory that takes a `Signal` also takes a [[ReactiveScope]] and reads the signal *through* it, so the view that
  * built the element is subscribed to the value the control draws. The node then holds a plain value plus a writer,
  * which is why a background task setting that signal repaints the control instead of leaving it stale until the next
  * unrelated keystroke.
  */
private[dsl] trait ElementFactories:

  /** A block of plain text; one row per newline-separated line, clipped at the area's edges. Style it with the usual
    * extensions: `text("hi").bold.fg(Color.Cyan)`. For a single row assembled from differently-styled runs, use
    * [[line]] instead — it measures in display columns rather than needing hand-counted widths.
    *
    * `.wrapped` breaks over-long lines onto further rows instead of cutting them off, and `.centered` / `.rightAligned`
    * / `.aligned(...)` position each line inside the area — see [[TextElement]]. For text taller than the space it is
    * given, put it in a [[scrollView]]: this node paints what fits and nothing more.
    */
  def text(content: String): TextElement = TextElement(content)

  /** A block of text that already carries its own styles — a `markup"…"` literal, the output of `Text.fromAnsi`, or a
    * [[Text]] assembled from spans — laid out exactly as [[text]] lays out a plain string: one row per line, clipped at
    * the area's edges unless `.wrapped`, positioned with `.centered` / `.rightAligned`, and claiming the box its rows
    * measure so it sits in a `column` beside plain text without taking the leftover rows.
    *
    * The element's own style (`.dim`, `.fg(...)`) goes *underneath* the text's: a span that chose a colour keeps it and
    * picks up only what it left unset, which is the direction a theme colour travels. See [[RichTextElement]].
    */
  def text(content: Text): RichTextElement = RichTextElement(content)

  /** One terminal row assembled from differently-styled runs:
    *
    * {{{
    * line("Status: ", "OK".styled(_.withFg(Color.Green)))
    * }}}
    *
    * A part is either a plain `String`, drawn in the element's own style, or a [[Span]] built with the
    * `"...".styled(...)` extension this package adds to `String`; the two mix freely in one call, the same shape
    * `listView` takes for its items. Before the `String` case existed an unstyled run had to be spelled
    * `"Status: ".styled(identity)`, which is ceremony on the commonest part of any row.
    *
    * Use this instead of a `row` of `text` elements with hand-counted `.length(n)` widths: the row is measured in
    * display columns, so it stays correct when the text is translated or contains CJK or emoji characters that occupy
    * two columns each.
    */
  def line(parts: (String | Span)*): LineElement =
    LineElement(parts.map {
      case content: String => Span.raw(content)
      case span: Span      => span
    })

  /** A bordered box around `children`, captioned `title`.
    *
    * The frame is drawn in the ambient [[Theme]]'s `border` style and the caption in its `primary` style, so a panel
    * looks like the rest of the app without being told to. `.frameStyle(...)` recolours the frame, `.titleStyle(...)`
    * only the caption, and `.fg(...)`/`.styled(...)` the content — the style the children are drawn over.
    */
  def panel(title: String)(children: Element*)(using theme: Theme): PanelElement =
    LateBinding.themed(theme) { theme =>
      PanelElement(
        Some(title),
        children,
        titleStyle = Some(theme.primary),
        frameStyle = theme.border,
        props = ElementProps(glyphs = theme.glyphs),
      )
    }

  /** An untitled bordered box — see [[panel(title:String)*]] for the styling. */
  def panel(children: Element*)(using theme: Theme): PanelElement =
    LateBinding.themed(theme) { theme =>
      PanelElement(None, children, frameStyle = theme.border, props = ElementProps(glyphs = theme.glyphs))
    }

  /** Lays `children` out left to right, splitting the width between them.
    *
    * Each child's share comes from the layout extension it carries — `.length(n)`, `.percent(n)`, `.fill`,
    * `.minSize(n)`, `.maxSize(n)` — and a child that carries none claims its natural width. `.gap(n)` inserts blank
    * columns between neighbours and `.center` / `.spaceBetween` / `.spaceEvenly` decide where leftover space goes (see
    * [[io.worxbend.tui.core.Flex]]: leftover only exists when no child is greedily filling).
    */
  def row(children: Element*): RowElement = RowElement(children)

  /** Lays `children` out top to bottom, splitting the height between them. The same constraint and flex vocabulary as
    * [[row]], one axis over.
    */
  def column(children: Element*): ColumnElement = ColumnElement(children)

  /** Children on a grid of `columns` x `rows` tracks with `gap` blank cells between neighbouring tracks:
    *
    * {{{
    * grid(cols = Seq(Constraint.Fill(1), Constraint.Length(30)), rows = Seq(Constraint.Length(3), Constraint.Fill(1)), gap = 1)(
    *   topBar.span(cols = 2), main.at(1, 0), sidebar.at(1, 1))
    * }}}
    *
    * Children say where they go with `.at(row, col)` and `.span(rows, cols)`, or fill a named area of
    * `.areas("top top", "main side")` with `.area("top")`; the rest are auto-flowed into the next free cells. See
    * [[GridElement]].
    */
  def grid(cols: Seq[Constraint], rows: Seq[Constraint], gap: Int = 0)(children: Element*): GridElement =
    GridElement(cols, rows, children, gap, gap)

  /** Children laid out left to right at their natural widths, wrapping onto further lines — tags, chips, button bars.
    * `gap` blank columns between neighbours, `rowGap` blank rows between lines. See [[FlowElement]].
    */
  def flow(gap: Int = 1, rowGap: Int = 0)(children: Element*): FlowElement =
    FlowElement(children, gap, rowGap)

  /** `center` with panes docked to its edges: `top` and `bottom` across the full width, then `left` and `right` beside
    * the centre, which takes whatever is left. Sugar over a `column` holding a `row` — the result is that `column`.
    *
    * A docked pane with no constraint of its own is `.auto`, sized to what it measures (and a fill when it cannot say);
    * give it `.length(n)` to fix it. An edge left out is a zero-size spacer and costs nothing.
    */
  def dock(
      top: Element = SpacerElement(ElementProps(constraint = Some(Constraint.Length(0)))),
      bottom: Element = SpacerElement(ElementProps(constraint = Some(Constraint.Length(0)))),
      left: Element = SpacerElement(ElementProps(constraint = Some(Constraint.Length(0)))),
      right: Element = SpacerElement(ElementProps(constraint = Some(Constraint.Length(0)))),
  )(center: Element): ColumnElement =
    // the constraint is written through `withProps` rather than the `.auto` / `.fill` extensions: those live beside
    // the `export Element.{…}` block, and reaching them from here is a cyclic reference
    def sized(pane: Element, constraint: Constraint): Element =
      pane.withProps(pane.props.copy(constraint = Some(constraint)))
    def docked(pane: Element): Element                        =
      if pane.props.constraint.isEmpty then sized(pane, Constraint.Auto) else pane
    val middle = RowElement(Seq(docked(left), sized(center, Constraint.Fill(1)), docked(right)))
    ColumnElement(Seq(docked(top), sized(middle, Constraint.Fill(1)), docked(bottom)))

  /** A container with a layout of your own: `place` answers one `Rect` per child from the container's area and a
    * [[ChildInfo]] per child (key, constraint, measured size), and `chrome` is painted under the children first.
    * `measure` answers rows needed at a width; `measureWidth` answers columns needed at a height (`None` fills). Focus
    * order, click hit-testing and `boundsOf` keep working for the children. See [[ContainerElement]].
    */
  def container(children: Element*)(
      place: (Rect, Seq[ChildInfo]) => Seq[Rect],
      chrome: Option[Widget] = None,
      measure: (Int, Seq[ChildInfo]) => Option[Int] = (_, _) => None,
      measureWidth: (Int, Seq[ChildInfo]) => Option[Int] = (_, _) => None,
  ): ContainerElement =
    ContainerElement(children, place, chrome, measure = measure, measureWidth = measureWidth)

  /** One element per item, each stamped with a `.key` derived from the item itself, so focus follows the *item* across
    * insertions and reorders rather than the screen position it happened to occupy.
    *
    * `column(processes.map(processRow)*)` is positional. The framework remembers "focus is on the third focusable";
    * insert a process at the top and the third focusable is now a different process, so the highlight appears to jump
    * to the row that moved into that slot. `column(each(processes)(_.pid.toString)(processRow)*)` gives every child a
    * stable identity, which the focus pass collects and the tracker re-anchors focus against, so the highlight stays on
    * the process it was on.
    *
    * It returns a `Seq[Element]`, not a container, so it splices into whichever container the call site wants:
    * `column(each(…)*)`, `row(each(…)*)`, `panel("Processes")(each(…)*)`.
    *
    * The same key is also the identity of the hooks `render` calls: `render` runs inside `keyed(key)`, so a row that
    * declares `useSignal`/`useState` keeps its own state across insertions and reorders without a second `keyed` of its
    * own. One key, one identity, for focus and for state alike — the two used to be separate mechanisms that could
    * disagree. (Before 0.20.0 the hooks under `each` were positional; see the 0.20.0 migration notes.)
    *
    * Keys must be unique within one frame — use something that identifies the item (a database id, a process id, a file
    * path), not its index, which is the positional identity this exists to replace. Two children sharing a key
    * re-anchor focus to the first of them and share hook state.
    */
  def each[A](items: Seq[A])(keyOf: A => String)(render: A => Element): Seq[Element] =
    ViewState.collectionIfActive {
      items.map { item =>
        val itemKey: String = keyOf(item)
        ViewState.scopeIfActive(itemKey)(render(item)).key(itemKey)
      }
    }

  /** [[each]] with a `prefix` on every key, for two keyed lists in one view whose key functions would otherwise collide
    * — two panes both keyed by a row number, say. The prefix and the key are joined with a colon, for the focus key and
    * the hook scope alike.
    */
  def each[A](items: Seq[A], prefix: String)(keyOf: A => String)(render: A => Element): Seq[Element] =
    ViewState.collectionIfActive {
      items.map { item =>
        val itemKey: String = s"$prefix:${keyOf(item)}"
        ViewState.scopeIfActive(itemKey)(render(item)).key(itemKey)
      }
    }

  /** A subtree built once and handed back unchanged on every later frame whose `deps` are `==` to the ones it was built
    * with — for a part of the view that is expensive to *compose* (a large table, a tree with thousands of nodes, a
    * markdown document) and changes less often than the frames around it.
    *
    * {{{
    * memo(rows.get, sortColumn.get)(dataTable(columns, rows.peek, widths))
    * }}}
    *
    * The deps are the whole contract. The cached subtree is not re-evaluated on a frame whose deps are unchanged, so a
    * `Signal` read *inside* `subtree` does not subscribe that frame to the signal: read every signal the subtree
    * depends on in the deps list, where the comparison sees it, and `peek` it inside. For the same reason the subtree
    * must not own hooks — a `useSignal` or `useState` inside it is reached only on frames that rebuild, and a slot not
    * reached is swept at the end of the frame — so state the subtree needs lives beside the `memo` call and is passed
    * in as a dep. Children of the cached subtree keep their focus keys and handlers exactly as built, which is what
    * makes the cache transparent to focus and events.
    *
    * Deps compare with `==`: an immutable collection or a case class compares structurally and a mutable object
    * compares by identity, so a mutable `ListState` as a dep never triggers a rebuild on its own. The cache is a hook
    * slot and follows the hook rules on [[ViewState]]: it belongs to its call site (scope it with `each` or `keyed` in
    * a loop) and is released one frame after the call stops being reached. Outside a view evaluation `memo` simply
    * builds the subtree.
    */
  def memo(deps: Any*)(subtree: => Element): Element =
    ViewState.memoIfActive(deps)(() => subtree)

  /** Flexible blank space (fills what siblings leave over). */
  def spacer: SpacerElement = SpacerElement()

  /** Fixed blank space of exactly `cells` rows/columns. */
  def spacer(cells: Int): SpacerElement =
    SpacerElement(ElementProps(constraint = Some(Constraint.Length(cells))))

  /** A one-row filled bar with a caption written across it, filling the whole area height.
    *
    * `ratio` is a fraction in `[0, 1]` — 0 empty, 1 full — and is clamped, so an out-of-range value is a visual bug
    * rather than a crash. `NaN` reads as no progress at all. For counts rather than a fraction, divide, or reach for
    * `progressBar(current, total)`.
    *
    * The caption defaults to the percentage; `.label("…")`, `.labelled("…")` and `.bare` change it, and `.ramp(...)`
    * colours the fill by how far along it is. See [[io.worxbend.tui.widgets.Gauge w.Gauge]].
    */
  def gauge(ratio: Double)(using theme: Theme): GaugeElement =
    LateBinding.themed(theme) { theme =>
      GaugeElement(
        ratio,
        w.ProgressLabel.Percentage,
        theme.loading.track,
        theme.loading.fill,
        theme.loading.fillRamp,
      )
    }

  /** A one-row dense chart: one column per data point, oldest on the left, drawn with the eight block glyphs.
    *
    * The scale runs from zero to the largest value present, so a series is always drawn using the full row height and
    * two sparklines side by side are *not* comparable unless you pin the ceiling with `.max(n)`. Points that do not fit
    * the width are clipped on the right — call `.rightToLeft` to anchor the series to the other edge instead, so the
    * newest reading stays in the last column and the history scrolls off the left. See
    * [[io.worxbend.tui.widgets.Sparkline w.Sparkline]].
    */
  def sparkline(data: Seq[Long]): SparklineElement = SparklineElement(data)

  /** A one-row tab strip with `selected` highlighted. Purely presentational — it draws the titles and nothing else. For
    * tabs that actually switch content, use [[tabbedContent]].
    */
  def tabs(titles: Seq[String], selected: Int = 0): TabsElement = TabsElement(titles, selected)

  /** A static table: one element of `rows` per line, one `widths` constraint per column.
    *
    * Columns are solved by the same [[io.worxbend.tui.core.Constraint]] vocabulary as [[row]], and cells are clipped,
    * never wrapped. Only the visible rows are rendered, so handing it ten thousand rows costs the height of the area,
    * not the length of the list. Add a header with `.header(...)`.
    *
    * The widths are varargs, so `table(rows)` with none of them is a legal call: it means "equal columns", and the
    * table divides the area between as many columns as the widest visible row has. It used to draw a blank rectangle.
    *
    * This one is a picture. For sorting, filtering, paging and a selection, use [[dataTable]].
    */
  def table(rows: Seq[Seq[String]], widths: Constraint*): TableElement =
    TableElement(rows, widths)

  /** A static table whose cells carry their own styles: one element of `rows` per line, one `widths` constraint per
    * column, and every cell a [[io.worxbend.tui.core.Line]] rather than a `String`.
    *
    * This is [[table]] for the case where one cell has to look different from its neighbours — a red "failed", a dim
    * timestamp — which a grid of plain strings cannot say. Build a cell with `Line.raw("ok")` or
    * `Line.styled("ok", theme.success)`. A cell that must cover several columns is a
    * [[io.worxbend.tui.widgets.TableCell]], and a row that needs more than one line of room, margins around it, or a
    * style of its own is a [[io.worxbend.tui.widgets.TableRow]]; plain cell sequences and both of those may be mixed
    * freely in one call.
    *
    * Everything [[table]] does it does too: varargs widths, so no widths at all means equal columns; only the visible
    * rows are rendered; `.header(...)` and `.footer(...)` add the caption and the bottom-pinned summary. For a grid of
    * plain text prefer [[table]] — it says less and reads better. For sorting, filtering and a selection use
    * [[dataTable]].
    */
  def styledTable(rows: Seq[TableRow.Source], widths: Constraint*): StyledTableElement =
    StyledTableElement(rows, widths)

  /** Any `tui-core` [[Widget]] as a leaf element — the escape hatch down a level when a widget knob has no DSL builder
    * yet, or when the widget is your own.
    *
    * `Widget` is a SAM type, so a lambda is enough: `widget((area, buffer) => …)`. The element's own style is *not*
    * applied — the wrapped widget draws exactly what it draws.
    *
    * '''Say how big it is.''' A wrapped widget claims *all* the space its container has left over, because a bare
    * `Widget` has no way to say otherwise. So `column(text("a"), widget(oneRowThing), text("b"))` gives the custom
    * widget every row the two captions did not take. A widget that implements [[io.worxbend.tui.core.Measured]] can be
    * sized to what it measures with `.auto`; otherwise say the height with `.rows(n)`: `widget(oneRowThing).rows(1)` is
    * one row tall and full width in a `column` *and* in a `row`. Reach for `.length(n)` only when the number really is
    * the container'''s decision, because that extension applies along whichever axis the container runs — in a `row`,
    * `.length(1)` is one column wide.
    */
  def widget(wrapped: Widget): WidgetElement = WidgetElement(wrapped)

  /** A focusable custom leaf with caller-owned state and the standard key, paste and mouse routing. */
  def interactiveWidget[S](state: S, handlers: InteractiveHandlers[S] = InteractiveHandlers[S]())(
      build: (S, InteractiveContext) => Widget
  ): InteractiveWidgetElement[S] = InteractiveWidgetElement(state, handlers, build)

  /** A single-line text field over caller-owned [[io.worxbend.tui.widgets.TextInputState w.TextInputState]], showing
    * `placeholder` while empty.
    *
    * Create the state once, outside `view` — a `TextInputState()` built inside the view is a new empty editor on every
    * frame, which is the "my input keeps resetting" bug. It is render-thread-only; a write made on that thread outside
    * an event handler is drawn on the next loop iteration, because the node watches its version: see
    * [[io.worxbend.tui.widgets.TextInputState w.TextInputState]].
    *
    * Editing keys (typing, arrows, Home/End, Backspace/Delete) are handled while focused; `Enter` is left unconsumed so
    * the enclosing app can decide what submitting means.
    */
  def input(state: w.TextInputState, placeholder: String = ""): InputElement =
    InputElement(state, placeholder)

  /** The query field of a search over a caller-owned [[io.worxbend.tui.widgets.SearchState w.SearchState]] — create the
    * state once outside `view` and hand the same one to the view it searches with `.searchable(state)`. Typing updates
    * the search live, Enter / Shift+Enter step to the next / previous match, Esc clears. See [[SearchBarElement]].
    */
  def searchBar(state: w.SearchState, placeholder: String = Messages.active.searchPlaceholder): SearchBarElement =
    SearchBarElement(state, placeholder)

  /** A labelled checkbox over a caller-owned `Signal`. The signal is read tracked, so any writer repaints it. */
  def checkbox(label: String, checked: Signal[Boolean])(using ReactiveScope): CheckboxElement =
    CheckboxElement(label, checked.get, checked.set)

  /** A labelled on/off switch over a caller-owned `Signal`. */
  def toggle(label: String, on: Signal[Boolean])(using ReactiveScope): ToggleElement =
    ToggleElement(label, on.get, on.set)

  /** A one-row option cycler over a caller-owned selection index. */
  def select(options: Seq[String], selected: Signal[Int])(using ReactiveScope): SelectElement =
    SelectElement(options, selected.get, selected.set)

  /** A scrollable single-selection list over caller-owned [[io.worxbend.tui.widgets.ListState w.ListState]].
    *
    * The state must be created once, outside `view` — a `ListState` built inside the view would be a fresh one every
    * frame and the selection would never move. It is read and written on the render thread only, and a mutation made
    * there outside an event handler is drawn on the next loop iteration: see
    * [[io.worxbend.tui.widgets.ListState w.ListState]].
    *
    * The selected row is drawn in the app [[Theme]]'s `focus` style, which the focus pass stamps onto every element —
    * focused or not — so a list keeps the app's highlight even while the keyboard is somewhere else.
    *
    * An item is either a plain `String` or a styled [[Line]], and the two may be mixed in one call, so a single row can
    * be red or dimmed without splitting the list. Call `.highlightSymbol("→ ")` to replace the `> ` selection marker.
    */
  def list(items: Seq[String | Line | Text], state: w.ListState): ListElement =
    ListElement(items, state)

  /** A virtual list of `count` items, `itemHeight` rows each, over caller-owned
    * [[io.worxbend.tui.widgets.LazyListState w.LazyListState]]: `item(i)` is called only for the items on screen plus
    * one either side, so `lazyList(100000, 1, state)(row)` costs a screenful per frame, not a hundred thousand
    * elements.
    *
    * {{{
    * val rows = LazyListState()
    * def view(using ReactiveScope, Theme): Element =
    *   lazyList(log.size, 1, rows)(i => text(log(i)))
    * }}}
    *
    * Unlike `scrollView(column(items*))`, nothing outside the window is built, measured, decorated or painted. Items
    * are real elements — key the focusable ones (`.key(s"row-\$id")`) so focus follows them as the window moves. Each
    * item's hooks are scoped by its index. The state follows the same ownership rules as [[list]]'s; see
    * [[LazyListElement]] for scrolling, selection and how it behaves inside a `scrollView`.
    */
  def lazyList(count: Int, itemHeight: Int, state: w.LazyListState)(item: Int => Element): LazyListElement =
    val build = ViewState.deferred((range: Range) => range.map(i => ViewState.scopeIfActive(s"lazyList:$i")(item(i))))
    LazyListElement(math.max(0, count), math.max(1, itemHeight), build, state)

  /** A collapsible tree over caller-owned [[io.worxbend.tui.widgets.TreeState w.TreeState]] — same state ownership
    * rules as [[list]].
    */
  def tree(nodes: Seq[w.TreeNode], state: w.TreeState[?]): TreeElement =
    TreeElement(nodes, state)

  /** Vertical bars, one per `(label, value)`, each `barWidth` columns wide with the label underneath.
    *
    * Bars are scaled against the largest value in `data`, so the tallest always reaches the top of the area; the top of
    * each bar uses a partial block glyph for sub-cell precision. `showValues = true` writes each bar's number on the
    * row above it, so a reader gets the magnitude and not only the comparison; a number with no room there, or wider
    * than its own bar, is left out rather than truncated. The overload taking a
    * [[io.worxbend.tui.widgets.BarChartOptions w.BarChartOptions]] reaches the styling, gap and number-format knobs.
    */
  def barChart(data: Seq[(String, Long)], barWidth: Int = 3, showValues: Boolean = false): WidgetElement =
    WidgetElement(w.BarChart(data, w.BarChartOptions(barWidth = barWidth, showValues = showValues)))

  /** [[barChart(data:Seq*]] with every knob of [[io.worxbend.tui.widgets.BarChartOptions w.BarChartOptions]] in reach —
    * gap, scale, number format, styles and glyph set. `BarChartOptions()` draws exactly what the bare call draws.
    */
  def barChart(data: Seq[(String, Long)], options: w.BarChartOptions): WidgetElement =
    WidgetElement(w.BarChart(data, options))

  /** [[barChart(data:Seq*]] with one bar allowed to look different from the rest.
    *
    * `barStyleFor` is asked about each bar in turn — its index in `data` and its value — and answers `Some(style)` for
    * a bar that should stand out, `None` for one that should not. The style is patched over the chart's own, so an
    * override that sets only a colour keeps everything else:
    *
    * {{{
    * barChart(load, barWidth = 3, (_, value) => Option.when(value > limit)(Style.Default.withFg(Color.Red)))
    * }}}
    *
    * A separate overload rather than a further defaulted parameter on the one above, because `barChart` returns a bare
    * `WidgetElement` with no fluent builders of its own to hang it on. Only the bars are restyled; the labels
    * underneath keep the chart's label style, so they stay readable whatever a bar is doing.
    *
    * Every parameter is spelled out here, `showValues` included: Scala allows default arguments on only one of a set of
    * overloads, and they belong to the shorter call above.
    */
  def barChart(
      data: Seq[(String, Long)],
      barWidth: Int,
      barStyleFor: (Int, Long) => Option[Style],
      showValues: Boolean,
  ): WidgetElement =
    WidgetElement(
      w.BarChart(data, w.BarChartOptions(barWidth = barWidth, showValues = showValues, barStyleFor = barStyleFor))
    )

  /** The same bars laid on their side: one per `(label, value)`, growing rightwards, `barHeight` rows thick, with the
    * labels right-aligned in a gutter down the left edge.
    *
    * This is the layout for long category names. In a vertical [[barChart]] a label has only its own bar's columns, so
    * "authentication" under a three-column bar becomes "aut"; here the names get a strip of their own — up to half the
    * width — and the bars take the rest. A name still too long for the gutter keeps its beginning, which is the part
    * that identifies the category. `showValues = true` writes each bar's number in the track just past the bar's end.
    * See [[io.worxbend.tui.widgets.BarChartOptions w.BarChartOptions]] for the scale, gap and styling knobs.
    */
  def horizontalBarChart(
      data: Seq[(String, Long)],
      barHeight: Int = 1,
      showValues: Boolean = false,
  ): WidgetElement =
    WidgetElement(
      w.BarChart(
        data,
        w.BarChartOptions(direction = Direction.Horizontal, barHeight = barHeight, showValues = showValues),
      )
    )

  /** An x/y plot of one or more [[io.worxbend.tui.widgets.Dataset w.Dataset]]s with axes, over an explicit world
    * window.
    *
    * `xBounds` and `yBounds` are the `(min, max)` of each axis in the data's own units — they are *not* derived from
    * the points, so a series outside the window is simply not drawn. A `GraphType.Line` dataset joins its points in the
    * order they are listed rather than sorting by x, so an unsorted series draws as a zig-zag.
    *
    * Everything past the data and the window — axis styling, bound labels and their alignment, the legend, axis titles
    * and axis labels — rides in the `options` bundle rather than a parameter list: `chart(series, Bounds(0, 24),
    * Bounds(0, 100), ChartOptions(showLegend = true, xTitle = Some("hour")))`. The defaults draw no labels and no
    * legend, exactly the chart a call that passes nothing has always drawn; see
    * [[io.worxbend.tui.widgets.ChartOptions ChartOptions]] for what each knob does and
    * [[io.worxbend.tui.widgets.Chart Chart]] for how labels, titles and the legend take rows from the plot rather than
    * covering it.
    */
  def chart(
      datasets: Seq[w.Dataset],
      xBounds: w.Bounds,
      yBounds: w.Bounds,
      options: w.ChartOptions = w.ChartOptions(),
  ): WidgetElement =
    WidgetElement(w.Chart(datasets, xBounds, yBounds, options))

  /** A free-form drawing surface: shapes describe themselves in world coordinates (`xBounds` increasing rightward,
    * `yBounds` increasing *upward*, unlike buffer coordinates) and the canvas maps them onto the cell grid.
    *
    * Draws one marker glyph per hit cell unless told otherwise. `.halfBlocks` and `.braille` pack two and eight
    * sub-pixels into each cell respectively, which is how a canvas draws a smooth line rather than a dotted one; see
    * [[CanvasElement]].
    */
  def canvas(xBounds: w.Bounds, yBounds: w.Bounds)(shapes: w.Shape*): CanvasElement =
    CanvasElement(xBounds, yBounds, shapes)

  /** A scrollbar strip showing how far through `contentLength` units of content the viewport at `position` sits.
    *
    * Vertical by default: the bar is drawn down the *right* edge of the area it is given, so give it a one-column slice
    * beside the content rather than laying it over the content. `.horizontal` runs it along the bottom edge instead,
    * and `.thumbAt(offset)` moves the thumb.
    *
    * A [[scrollView]] draws its own scrollbar and needs none of this. Reach for this factory when the application owns
    * the scroll offset itself — a hand-scrolled list, a tailing log, a table with more rows than fit. The track takes
    * the ambient [[Theme]]'s `border` style and the thumb its `primary` style, so a scrollbar matches the frame it sits
    * next to without being told to; `.thumbStyle(...)` overrides the moving part on its own.
    */
  def scrollbar(contentLength: Int, position: Int = 0)(using theme: Theme): ScrollbarElement =
    LateBinding.themed(theme) { theme =>
      ScrollbarElement(
        contentLength,
        position,
        w.ScrollbarOptions(
          style = theme.border,
          thumbStyle = theme.primary,
          trackSymbol = w.ScrollbarSymbols.Plain.track,
          thumbSymbol = w.ScrollbarSymbols.Plain.thumb,
        ),
      )
    }

  /** A month grid for `month` (1–12) of `year`, weeks starting Monday, with `selected` (a day of the month)
    * highlighted. Needs 20 columns and up to 8 rows; anything smaller clips. See
    * [[io.worxbend.tui.widgets.Calendar w.Calendar]], and the overload taking
    * [[io.worxbend.tui.widgets.CalendarOptions CalendarOptions]] for the header, week-start, locale and styling knobs.
    */
  def calendar(year: Int, month: Int, selected: Option[Int] = None): WidgetElement =
    WidgetElement(w.Calendar(year, month, selected))

  /** [[calendar(year:Int*]] with the header, week-start, locale, surrounding-day and styling knobs of
    * [[io.worxbend.tui.widgets.CalendarOptions CalendarOptions]]. `CalendarOptions()` draws exactly what the bare call
    * draws. Every parameter is spelled out: Scala allows default arguments on only one overload.
    */
  def calendar(year: Int, month: Int, selected: Option[Int], options: w.CalendarOptions): WidgetElement =
    WidgetElement(w.Calendar(year, month, selected, options))

  /** A filled pie with a legend: each `(label, value)` gets a sector proportional to its share of the total, so the
    * values are read as parts of a whole and need no normalising. Non-positive values are ignored. The disc corrects
    * for the cell aspect ratio so it looks round rather than oval. See [[io.worxbend.tui.widgets.PieChart w.PieChart]].
    */
  def pieChart(data: Seq[(String, Double)]): WidgetElement =
    WidgetElement(w.PieChart(data))

  /** [[barChart]] with each column split into one segment per series: `(label, values)` stacks `values` bottom-up.
    * Columns are scaled against the tallest *stack*, so the columns are comparable to each other. See
    * [[io.worxbend.tui.widgets.StackedBarChart w.StackedBarChart]].
    *
    * `max` pins that scale instead of letting it float to the tallest stack present. Two of these charts side by side,
    * or the same chart across two frames, are only comparable when both are pinned to the same ceiling — otherwise a
    * stack that has not changed appears to shrink as soon as a taller one arrives.
    */
  def stackedBarChart(
      data: Seq[(String, Seq[Long])],
      barWidth: Int = 3,
      max: Option[Long] = None,
  ): WidgetElement =
    WidgetElement(w.StackedBarChart(data, barWidth, max = max))

  /** A value grid drawn as shade intensity — outer sequence is rows (top first), inner is columns.
    *
    * Each cell is shaded by its value *relative to the largest value in the whole grid*, so the scale is per-heatmap
    * and two heatmaps are not comparable to each other. An all-zero (or empty) grid renders nothing. Pass
    * `options = HeatmapOptions(colorRamp = Some(ColorRamp.Heat), showLegend = true)` for multi-color rendering, axis
    * labels, and a legend. See [[io.worxbend.tui.widgets.Heatmap w.Heatmap]].
    */
  def heatmap(
      values: Seq[Seq[Double]],
      options: w.HeatmapOptions = w.HeatmapOptions(),
  ): WidgetElement =
    WidgetElement(w.Heatmap(values, options))

  /** A distribution bar chart over pre-binned [[io.worxbend.tui.widgets.HistogramBucket]]s. Build buckets from raw
    * samples with `Histogram.fromValues(samples, bucketCount)`. See [[io.worxbend.tui.widgets.Histogram w.Histogram]].
    */
  def histogram(
      buckets: Seq[w.HistogramBucket],
      options: w.HistogramOptions = w.HistogramOptions(),
  ): WidgetElement =
    WidgetElement(w.Histogram(buckets, options))

  /** An animation frame indicator. Needs a tick to animate — its own `config.tickRate` or the ambient one — and nothing
    * else to declare: it reads the ambient [[AnimationClock]], so there is no counter to advance or thread through.
    *
    * Colors come from the ambient [[Theme]]'s [[LoadingTheme]]; the animation from
    * [[io.worxbend.tui.widgets.SpinnerPreset w.SpinnerPreset]], swappable with `.preset(...)`.
    */
  def spinner(label: String = "")(using theme: Theme, scope: ReactiveScope): SpinnerElement =
    spinnerAt(AnimationClock.elapsed, label)

  /** A spinner on a clock the caller drives, for a progress animation tied to something other than wall time. */
  def spinnerAt(elapsed: FiniteDuration, label: String = "")(using theme: Theme): SpinnerElement =
    LateBinding.themed(theme) { theme =>
      SpinnerElement(
        elapsed,
        label,
        w.SpinnerPreset.Dots,
        theme.loading.spinner,
        theme.loading.label,
        props = ElementProps(glyphs = theme.glyphs),
      )
    }

  /** Text carrying a time-based effect, on the ambient [[AnimationClock]].
    *
    * Defaults to a travelling highlight; `.effect(...)` swaps in a typewriter, a scrolling gradient, a shimmer, or a
    * bounce. Colors come from the ambient [[Theme]].
    */
  def animatedText(content: String)(using theme: Theme, scope: ReactiveScope): AnimatedTextElement =
    animatedTextAt(content, AnimationClock.elapsed)

  /** Animated text on a clock the caller drives. */
  def animatedTextAt(content: String, elapsed: FiniteDuration)(using theme: Theme): AnimatedTextElement =
    LateBinding.themed(theme) { theme =>
      AnimatedTextElement(content, elapsed, w.TextEffect.Wave(), theme.muted, theme.accent)
    }

  /** One styled message line: an icon, an optional timestamp, and the message. Colors follow the level. */
  def notice(message: String, level: w.NoticeLevel = w.NoticeLevel.Info)(using theme: Theme): NoticeElement =
    LateBinding.themed(theme) { theme =>
      NoticeElement(message, level, None, theme.primary, noticeLevelStyle(level)(using theme), theme.muted)
    }

  /** A short inline label. Defaults to a solid badge in the theme's accent; `.outline` and `.dot` are quieter. */
  def badge(label: String)(using theme: Theme): BadgeElement =
    LateBinding.themed(theme) { theme =>
      BadgeElement(label, w.BadgeVariant.Solid, theme.accent)
    }

  /** A badge carrying a severity's own tag and color — `badge(NoticeLevel.Error)` reads `FAIL`, or the tag the active
    * [[Messages]] table gives the level.
    */
  def badge(level: w.NoticeLevel)(using theme: Theme): BadgeElement =
    LateBinding.themed(theme) { theme =>
      BadgeElement(Messages.active.tag(level), w.BadgeVariant.Solid, noticeLevelStyle(level)(using theme))
    }

  /** Blanks its area so a popup drawn over it starts from a clean background.
    *
    * The overlay recipe is `layers(page, positioned(x, y, w, h)(layers(clear(), menu(items, state)(onPick))))`: without
    * the `clear()` the page underneath stays visible wherever the popup does not paint — to the right of a short menu
    * row, or in the gap between two of them. Pass a style with a background colour to paint an opaque panel instead of
    * erasing to the terminal's own background. See [[io.worxbend.tui.widgets.Clear w.Clear]].
    */
  def clear(style: Style = Style.Default): WidgetElement =
    WidgetElement(w.Clear(style))

  /** A centered modal box: a title, a message, and a row of buttons with `selected` highlighted.
    *
    * A picture of a dialog, not a controller — it has no keys and no callbacks of its own. Drive `selected` from the
    * app's own state and overlay it with [[layers]] (or push it as a modal [[Screen]]). Colours come from the ambient
    * [[Theme]]: the frame and text in `primary` with the theme's `"dialog"` component ([[DialogRole]]) over it, the
    * selected button in `"dialog.selected"` or, when the theme has none, in `focus`.
    */
  def dialog(title: String, message: String, buttons: Seq[String] = Seq(Messages.active.dialogOk), selected: Int = 0)(
      using theme: Theme
  ): DialogElement =
    LateBinding.themed(theme)(theme => DialogElement(title, message, buttons, selected, theme.primary, theme.focus))

  /** A dialog that answers its own keys: Left/Right (and Tab) move between the buttons, Space or Enter presses the
    * selected one, Esc cancels.
    *
    * The controller counterpart of [[dialog]], which paints the same picture and answers nothing. Selection is
    * caller-owned like every other control here — pass the index the view read and an `onSelect` to carry a new one
    * back — and `onPress` is handed the index of the button that was pressed, button 0 being the confirming one because
    * that is the order the labels are given in.
    *
    * For the common "really quit?" there is no need to own even that much: [[Screen.confirm]] wraps this node with its
    * own selection state and gives back a modal screen to push.
    */
  def confirmDialog(title: String, message: String, buttons: Seq[String], selected: Int)(
      onSelect: Int => Unit,
      onPress: Int => Unit,
      onCancel: () => Unit,
  )(using theme: Theme): ConfirmDialogElement =
    LateBinding.themed(theme) { theme =>
      ConfirmDialogElement(
        title,
        message,
        buttons,
        selected,
        onSelect,
        onPress,
        onCancel,
        ElementProps(focusable = true, focusState = FocusState(focusStyle = theme.focus)),
        bodyStyle = theme.primary,
      )
    }

  /** Two sparklines sharing one area — `upper` in the top half, `lower` in the bottom — for comparing a pair of series
    * such as ingress against egress. Each series is scaled independently, so the shapes are comparable but the heights
    * are not. `direction` anchors both halves to the same edge — pass `SparkDirection.RightToLeft` for a live pair, so
    * the newest reading of each series sits in the last column. See
    * [[io.worxbend.tui.widgets.DualSparkline w.DualSparkline]].
    */
  def dualSparkline(
      upper: Seq[Long],
      lower: Seq[Long],
      direction: w.SparkDirection = w.SparkDirection.LeftToRight,
  ): WidgetElement =
    WidgetElement(w.DualSparkline(upper, lower, direction = direction))

  /** A pulsing placeholder for content that has not arrived yet, on the ambient [[AnimationClock]]. */
  def skeleton()(using theme: Theme, scope: ReactiveScope): SkeletonElement =
    skeletonAt(AnimationClock.elapsed)

  /** A skeleton on a clock the caller drives. */
  def skeletonAt(elapsed: FiniteDuration)(using theme: Theme): SkeletonElement =
    LateBinding.themed(theme) { theme =>
      SkeletonElement(elapsed, theme.loading.track, theme.loading.band)
    }

  /** A figure with an arc chasing round it — a spinner big enough to fill a pane. Needs a tick to animate — its own
    * `config.tickRate` or the ambient one — and nothing else: it reads the ambient [[AnimationClock]], so there is no
    * counter to declare or thread through.
    *
    * Defaults to a circle fitted to its area with a quarter of it lit as a fading comet; `.radius(n)` pins the size,
    * `.path(OrbitPath.Square)` squares it off, `.markers("*")` drops it to an ASCII-safe cell grid. Colors come from
    * the ambient [[Theme]]'s [[LoadingTheme]]: the resting path is the track, the arc is the spinner.
    */
  def orbitSpinner()(using theme: Theme, scope: ReactiveScope): OrbitSpinnerElement =
    orbitSpinnerAt(AnimationClock.elapsed)

  /** An orbit spinner on a clock the caller drives. */
  def orbitSpinnerAt(elapsed: FiniteDuration)(using theme: Theme): OrbitSpinnerElement =
    LateBinding.themed(theme) { theme =>
      OrbitSpinnerElement(
        elapsed,
        w.OrbitSpinnerOptions(style = theme.loading.track, arcStyle = theme.loading.spinner),
      )
    }

  /** A head travelling a one-cell track, on the ambient [[AnimationClock]] — the row-or-column-shaped member of the
    * family, for a status line under a log pane or a column beside one.
    */
  def linearSpinner()(using theme: Theme, scope: ReactiveScope): LinearSpinnerElement =
    linearSpinnerAt(AnimationClock.elapsed)

  /** A linear spinner on a clock the caller drives. */
  def linearSpinnerAt(elapsed: FiniteDuration)(using theme: Theme): LinearSpinnerElement =
    LateBinding.themed(theme) { theme =>
      LinearSpinnerElement(elapsed, theme.loading.track, theme.loading.spinner)
    }

  /** A block of phase-offset spinners, on the ambient [[AnimationClock]]. `.preset(...)` picks the per-slot animation
    * from the ordinary spinner catalogue — including the ASCII ones — and `.phase(...)` decides whether the block
    * pulses, waves, or ripples.
    */
  def spinnerGrid()(using theme: Theme, scope: ReactiveScope): SpinnerGridElement =
    spinnerGridAt(AnimationClock.elapsed)

  /** A spinner grid on a clock the caller drives. */
  def spinnerGridAt(elapsed: FiniteDuration)(using theme: Theme): SpinnerGridElement =
    LateBinding.themed(theme) { theme =>
      SpinnerGridElement(
        elapsed,
        w.SpinnerPreset.DotsRing,
        w.GridPhase.Diagonal(),
        theme.loading.spinner,
        props = ElementProps(glyphs = theme.glyphs),
      )
    }

  /** A progress bar for work of unknown length, on the ambient [[AnimationClock]].
    *
    * Defaults to a bouncing segment — `.motion(...)` swaps in sweep, comet, or the quieter in-place pulse.
    */
  def indeterminateBar()(using theme: Theme, scope: ReactiveScope): IndeterminateElement =
    indeterminateBarAt(AnimationClock.elapsed)

  /** An indeterminate bar on a clock the caller drives. */
  def indeterminateBarAt(elapsed: FiniteDuration)(using theme: Theme): IndeterminateElement =
    LateBinding.themed(theme) { theme =>
      IndeterminateElement(
        elapsed,
        w.IndeterminateMotion.Bounce,
        w.ProgressPreset.Line,
        theme.loading.track,
        theme.loading.fill,
        props = ElementProps(glyphs = theme.glyphs),
      )
    }

  /** A one-row determinate progress bar: a caption then a filled track.
    *
    * `ratio` is clamped to `[0, 1]`. The glyphs come from [[io.worxbend.tui.widgets.ProgressPreset w.ProgressPreset]] —
    * the default steps whole cells, and `.preset(ProgressPreset.Blocks)` moves smoothly with sub-cell partials.
    */
  def progressBar(ratio: Double)(using theme: Theme): ProgressBarElement =
    LateBinding.themed(theme) { theme =>
      ProgressBarElement(
        ratio,
        w.ProgressLabel.Percentage,
        w.ProgressPreset.Line,
        theme.loading.track,
        theme.loading.fill,
        theme.loading.fillRamp,
        props = ElementProps(glyphs = theme.glyphs),
      )
    }

  /** `progressBar` for counts rather than a fraction: `progressBar(3, 10)` is a 30% bar. */
  def progressBar(current: Int, total: Int)(using Theme): ProgressBarElement =
    progressBar(if total <= 0 then 0.0 else current.toDouble / total)

  /** Rich-style multi-task progress: one row per caller-owned [[io.worxbend.tui.widgets.ProgressTask w.ProgressTask]],
    * each the same `columns` ([[io.worxbend.tui.widgets.ProgressColumn.Default ProgressColumn.Default]] is label, bar,
    * percentage, ETA). Times come from each task's own clock; while a task is unfinished the node requests animation
    * ticks so the spinner, elapsed and ETA columns move.
    */
  def multiProgress(tasks: Seq[w.ProgressTask], columns: Seq[w.ProgressColumn] = w.ProgressColumn.Default)(using
      theme: Theme,
      scope: ReactiveScope,
  ): MultiProgressElement =
    if tasks.exists(task => task.isStarted && !task.isFinished) then
      val _ = AnimationClock.elapsed // subscribes this view to the animation clock, which is what asks for ticks
    LateBinding.themed(theme) { theme =>
      MultiProgressElement(
        tasks,
        columns,
        w.MultiProgressOptions(
          descriptionStyle = Some(theme.loading.label),
          fillStyle = theme.loading.fill,
          trackStyle = theme.loading.track,
        ),
      )
    }

  /** A text field with a filtered suggestion list under it; `onAccept` fires with the chosen suggestion.
    *
    * `suggestions` is the full candidate list — the element filters it against what has been typed, so the caller does
    * not have to. The [[AutocompleteState]] is caller-owned and must be created once outside `view`; the content-then-
    * state order is the one every list-like factory here uses (`list(items, state)`, `menu(items, state)`).
    */
  def autocomplete(
      suggestions: Seq[String],
      state: AutocompleteState,
      onAccept: String => Unit = _ => (),
  ): AutocompleteElement =
    AutocompleteElement(state, suggestions, onAccept)

  /** A file chooser over an app-owned [[FilePickerState]]. The accepted path is read tracked, so accepting one — or
    * setting `state.chosen` from anywhere else — repaints the footer line. Load `state.tree.loadVisible()` explicitly
    * before showing the picker (outside `view`). Enter loads newly expanded branches synchronously in its event
    * handler, never while painting. For slow filesystems use [[directoryTree]] with worker-acquired snapshots.
    */
  def filePicker(state: FilePickerState)(using ReactiveScope): FilePickerElement =
    FilePickerElement(state, state.chosen.get)

  /** Mutually exclusive options over a caller-owned selection index. */
  def radioGroup(options: Seq[String], selected: Signal[Int])(using ReactiveScope): RadioGroupElement =
    RadioGroupElement(options, selected.get, selected.set)

  /** A value slider over a caller-owned `Signal`; `range` carries the bounds and the per-press step together — build
    * one with `SliderRange.of(min, max, step)`.
    */
  def slider(value: Signal[Int], range: w.SliderRange = w.SliderRange.Percent)(using
      ReactiveScope
  ): SliderElement =
    SliderElement(value.get, value.set, range, ElementProps(focusable = true, captureOwner = Some(value)))

  /** A multi-select list: `selected` holds the chosen row indices. */
  def selectionList(
      items: Seq[String],
      selected: Signal[Set[Int]],
      state: w.ListState,
  )(using ReactiveScope): SelectionListElement =
    SelectionListElement(
      items,
      selected.get,
      row => selected.update(current => if current.contains(row) then current - row else current + row),
      state,
    )

  /** A text input restricted to whole numbers; `.decimal` also accepts a single decimal point. */
  def numberInput(state: w.TextInputState): NumberInputElement =
    NumberInputElement(state)

  /** A template-driven field: `#` accepts a digit, `A` a letter, and any other character in `template` is a literal
    * that inserts itself (`templateInput(state, "##/##/####")`). It does not hide anything; for a secret shown on
    * screen use [[io.worxbend.tui.core.Masked]]. Caller-owned state, created once outside `view`, as for [[input]].
    */
  def templateInput(state: w.TextInputState, template: String): TemplateInputElement =
    TemplateInputElement(state, template)

  /** A page indicator over a caller-owned page index. */
  def paginator(current: Signal[Int], total: Int)(using ReactiveScope): PaginatorElement =
    PaginatorElement(current.get, total, current.set)

  /** Scrolling ticker text, on the ambient [[AnimationClock]] — one row, wrapping round with a run of blanks between
    * repetitions.
    *
    * `.speed(n)` sets the reading rate in cells per second (`.period(d)` says the same thing as a lap time) and
    * `.gap(n)` widens the run of blanks between laps.
    */
  def marquee(content: String)(using scope: ReactiveScope): MarqueeElement =
    marqueeAt(content, AnimationClock.elapsed)

  /** A marquee on a clock the caller drives. */
  def marqueeAt(content: String, elapsed: FiniteDuration): MarqueeElement =
    MarqueeElement(content, elapsed)

  /** A raster image drawn with half-block cells, so one cell shows two vertical pixels. Scaled to the area by
    * nearest-neighbour sampling — pre-scale the pixels if quality matters. See
    * [[io.worxbend.tui.widgets.Image w.Image]] for how to build one.
    */
  def image(source: w.Image): WidgetElement =
    WidgetElement(source)

  /** A picture the terminal draws itself — kitty graphics or iTerm2 inline images, whichever the terminal answered for
    * at start-up — with a half-block rendering in its cells for every terminal that can do neither. Build the
    * [[RgbaImage]] once and keep it: an unchanged picture sends nothing, and a covered one (a popup over it) is taken
    * down and put back by the backend. Load one from a file with [[io.worxbend.tui.widgets.ImageLoader w.ImageLoader]].
    * The node measures itself, so in a column it claims the rows that keep the picture's shape. See
    * [[io.worxbend.tui.widgets.PixelImage PixelImage]].
    */
  def pixelImage(image: RgbaImage, options: w.PixelImageOptions = w.PixelImageOptions()): WidgetElement =
    WidgetElement(PicturePainter(w.PixelImage(image, options)))

  /** A one-row clickable hyperlink (OSC 8): `label` underlined with `url` attached. Terminals without OSC 8 support
    * show the styled text and nothing is lost.
    */
  def link(label: String, url: String): WidgetElement =
    WidgetElement(w.Link(label, url), rows = Some(1)).pointer(PointerShape.Pointer)

  /** Renders a pragmatic Markdown subset — headings, bullets, quotes, fenced (and syntax-highlighted) code, inline
    * emphasis and links. Prose always wraps at the available width; the node reports its own wrapped height, so it
    * measures correctly inside a [[scrollView]].
    *
    * Styling comes from the ambient [[Theme]]'s `markdown` palette, which is why `Theme.Light` renders a document in
    * dark-on-white rather than the widget-level defaults' cyan-on-black. See
    * [[io.worxbend.tui.widgets.Markdown w.Markdown]] for exactly which constructs are supported.
    */
  def markdown(source: String)(using theme: Theme): WidgetElement =
    LateBinding.themed(theme) { theme =>
      // markdown is text to read, so it is selectable like `text` (see `.selectable`)
      WidgetElement(w.Markdown(source, theme.markdown), props = ElementProps(selectable = Some(true)))
    }

  /** Markdown that is still arriving, read from a caller-owned
    * [[io.worxbend.tui.widgets.MarkdownStream w.MarkdownStream]] — `stream.append(chunk)` as tokens come in.
    * Half-written syntax (`**bold`, a link, an open fence) renders as it will once complete. A measured leaf, like
    * [[markdown]]; see [[MarkdownStreamElement]].
    */
  def markdownStream(stream: w.MarkdownStream)(using theme: Theme): MarkdownStreamElement =
    LateBinding.themed(theme) { theme =>
      MarkdownStreamElement(stream, theme.markdown, w.MarkdownOptions(), follow = None)
    }

  /** The same stream as its own scroll view, pinned to the newest row while content arrives until the user scrolls up;
    * End rejoins the tail. `scroll` is caller-owned like any
    * [[io.worxbend.tui.widgets.ScrollViewState w.ScrollViewState]]: create it once outside `view`. Focusable;
    * Up/Down/PageUp/PageDown/Home/End and the wheel scroll it.
    */
  def markdownStream(stream: w.MarkdownStream, scroll: w.ScrollViewState)(using theme: Theme): MarkdownStreamElement =
    LateBinding.themed(theme) { theme =>
      MarkdownStreamElement(stream, theme.markdown, w.MarkdownOptions(), Some(scroll), ElementProps(focusable = true))
    }

  /** A diff pane over `patch` — `Patch.parse(gitDiffOutput)` or `Patch.of(before, after)` — with file and hunk headers,
    * line numbers on both sides and the changed words of a replaced line emphasised. `state` is caller-owned like any
    * scroll state: create it once outside `view`. Focusable; `n`/`]` and `p`/`[` step through hunks, the arrows, Page
    * keys, Home/End and the wheel scroll. Added lines draw in the theme's `success` style, removed ones in `error`,
    * hunk headers in `accent` and line numbers in `muted`; `.split`, `.contextLines(n)` and `.lexer(…)` adjust the
    * view. See [[DiffViewElement]].
    */
  def diffView(patch: w.Patch, state: w.DiffViewState)(using theme: Theme): DiffViewElement =
    LateBinding.themed(theme) { theme =>
      DiffViewElement(
        patch,
        state,
        w.DiffViewOptions(
          insertedStyle = theme.success,
          deletedStyle = theme.error,
          fileHeaderStyle = theme.primary.bold,
          hunkHeaderStyle = theme.accent,
          lineNumberStyle = theme.muted,
          collapsedStyle = theme.muted.italic,
          syntaxTheme = theme.syntax,
        ),
        ElementProps(focusable = true),
      )
    }

  /** A sortable, filterable, pageable table: `table` is the data and column definitions, `state` is the view over it.
    *
    * The state must be created once outside `view` — it holds the sort, the substring filter, the selection and the
    * scroll offset, and rebuilding it every frame would reset all four. It is render-thread-only and writing to it does
    * not by itself schedule a frame: see [[io.worxbend.tui.widgets.DataTableState w.DataTableState]].
    *
    * Up/Down move the selection while focused, and PageUp/PageDown turn the page once `state.paging` is set. Sorting
    * and filtering have no built-in keys on purpose — drive `state.sortBy` / `state.setFilter` from the app's own
    * bindings, so the keys appear in the status bar and the palette.
    *
    * Each row is a [[io.worxbend.tui.widgets.KeyedRow KeyedRow]], so the selection follows the record across re-sorts
    * and data refreshes rather than the screen position it happened to occupy; `table.selectedKey(state)` reads back
    * which record that is without parsing its own formatted cells.
    * [[io.worxbend.tui.widgets.DataTable.fromStrings DataTable.fromStrings]] builds the table from plain text rows when
    * the records have no identity of their own.
    *
    * This is the one selection element whose highlight the theme does not reach: `table` is a widget value the caller
    * built, so its `highlightStyle` is the caller's to set and overriding it here would silently discard an explicit
    * choice. Pass `options = DataTableOptions(highlightStyle = theme.focus)` when building the
    * [[io.worxbend.tui.widgets.DataTable DataTable]] to line it up with `list` and the rest.
    */
  def dataTable[K](
      table: w.DataTable[K],
      state: w.DataTableState[K],
  ): DataTableElement[K] =
    DataTableElement(table, state)

  /** A filesystem browser rooted at the state's path, expanding branches on demand.
    *
    * Caller-owned state, created once outside `view`, render-thread-only and initially unloaded. Painting and
    * navigation never access the filesystem. Acquire immutable
    * [[io.worxbend.tui.widgets.DirectoryListing w.DirectoryListing]] values on a worker, then install them on the owner
    * and request a redraw; [[io.worxbend.tui.widgets.DirectoryTreeState DirectoryTreeState]] describes the generation
    * protocol. For small local directories call `state.loadVisible()` explicitly outside `view`, initially and after
    * expanding.
    */
  def directoryTree(state: w.DirectoryTreeState): DirectoryTreeElement =
    DirectoryTreeElement(state)

  /** A multi-line editor over caller-owned [[io.worxbend.tui.widgets.TextAreaState w.TextAreaState]]: selection, word
    * motion, clipboard, kill ring, undo (`Ctrl+Z`) and redo (`Ctrl+Shift+Z`), and incremental search (`Ctrl+F`).
    * `options` carries the widget's knobs — `lexer`, soft `wrap`, `lineNumbers` — which the `.lexer(…)`, `.wrap` and
    * `.lineNumbers` builders also set.
    *
    * Create the state once outside `view`, as for [[input]]; it is render-thread-only, and a write made on that thread
    * outside an event handler is drawn on the next loop iteration.
    */
  def textArea(state: w.TextAreaState, options: w.TextAreaOptions = w.TextAreaOptions()): TextAreaElement =
    TextAreaElement(state, options)

  /** The LLM-CLI prompt over caller-owned [[PromptComposerState]]: a soft-wrapping multi-line draft where `Enter`
    * submits — `onSubmit` receives the text with paste placeholders expanded — and `Shift+Enter` / `Alt+Enter` insert a
    * newline. `Up`/`Down` at the first/last line recall history, `Ctrl+R` searches it, a dim suggestion from history is
    * accepted with `Tab` or `Right`, and `/` (at the start) or `@` (at a word start) open a popup fed by the state's
    * async, debounced completion provider. A large paste shows as `[Pasted N lines]`.
    */
  def promptComposer(state: PromptComposerState)(onSubmit: String => Unit)(using ReactiveScope): PromptComposerElement =
    PromptComposerElement.tracked(state, onSubmit)

  /** A focusable button; `action` runs on Enter or Space while focused, or on a click. The body is by-name, so it is
    * evaluated when the button is pressed rather than when the view is built.
    */
  def button(label: String)(action: => Unit): ButtonElement =
    ButtonElement(label, () => action)

  /** One tab stop for `children`, laid out as a `row`, with the arrow keys moving focus between them — a toolbar, a row
    * of choices, a menu bar. See [[FocusGroupElement]]; for a vertical group pass a single `column(...)`.
    */
  def focusGroup(children: Element*): FocusGroupElement =
    children match
      case Seq(single) => FocusGroupElement(single)
      case many        => FocusGroupElement(RowElement(many))

  /** Later layers paint over earlier ones across the full area. */
  def layers(base: Element, overlays: Element*): LayersElement =
    LayersElement(base +: overlays)

  /** Picks a subtree from the terminal's size, re-evaluated on every resize.
    *
    * {{{
    * responsive {
    *   case size if size.width < 60 => column(header, tabbedContent(pages, active))
    *   case _                       => row(sidebar.percent(25), detail.fill)
    * }
    * }}}
    *
    * The size is the whole terminal's, the same one [[TuiApp.terminalSize]] reports — nesting this inside a `panel` or
    * a `splitPane` does not narrow what `build` sees; `responsive.local` is the one that sees its own area. Branch on
    * [[Breakpoint.of]] instead of raw columns when the named bands say what you mean.
    */
  object responsive:

    /** Picks a subtree from the terminal's size — see [[responsive]]. */
    def apply(build: Size => Element): ResponsiveElement = ResponsiveElement(build)

    /** A container query: picks a subtree from *this node's own* area rather than the terminal's.
      *
      * {{{
      * panel("Sidebar")(
      *   responsive.local {
      *     case size if size.width < 30 => column(icons*)
      *     case _                       => column(labelledEntries*)
      *   }
      * ).length(28)
      * }}}
      *
      * The area is found by a layout pre-pass before the focus pass, so the branch's focusables take Tab stops on the
      * first frame. The node's size cannot depend on the branch it is about to pick, so it takes what its own
      * constraint says — `.length(n)`, `.percent(p)` — or fills, and never sizes itself to its branch.
      */
    def local(build: Size => Element): ResponsiveElement = ResponsiveElement(build, local = true)

  /** A scrollable viewport over `content`, whose full height you state yourself as `contentHeight` rows.
    *
    * Use this overload when the content's height is known but not measurable — a list of `n` rows you generated, a
    * fixed-height diagram. The other overload measures the content itself. Getting `contentHeight` wrong does not
    * corrupt anything: too small and the tail is unreachable, too large and the view scrolls past the end into blanks.
    *
    * The [[io.worxbend.tui.widgets.ScrollViewState w.ScrollViewState]] holds the offset and is caller-owned: create it
    * once outside `view`. It is render-thread-only; a write made on that thread is drawn on the next loop iteration.
    */
  def scrollView(
      content: Element,
      contentHeight: Int,
      state: w.ScrollViewState,
  ): ScrollViewElement =
    ScrollViewElement(content, Some(contentHeight), state)

  /** Scroll view that measures its content's height itself (falls back to the viewport height when the content is
    * unmeasurable — fill-sized children).
    */
  def scrollView(content: Element, state: w.ScrollViewState): ScrollViewElement =
    ScrollViewElement(content, contentHeight = None, state)

  /** `tabbedContent("One" -> pageOne, "Two" -> pageTwo)(selected)` — the selected page is picked at view construction,
    * so the tree always holds exactly the visible page.
    */
  def tabbedContent(pages: (String, Element)*)(selected: Signal[Int])(using ReactiveScope): TabbedContentElement =
    val index  = math.max(0, math.min(selected.get, pages.size - 1))
    val active = if pages.isEmpty then Element.text("") else pages(index)._2
    TabbedContentElement(pages.map(_._1), active, index, selected.set, pages.size)

  /** A section that folds away; `expanded` is caller-owned so the app can open or close it itself. */
  def collapsible(title: String, expanded: Signal[Boolean])(body: Element)(using
      ReactiveScope
  ): CollapsibleElement =
    CollapsibleElement(title, body, expanded.get, expanded.set)

  /** Two panes divided by a draggable split. `axis` is the axis the panes are laid out along:
    * [[io.worxbend.tui.core.Direction.Horizontal Direction.Horizontal]] puts them side by side,
    * [[io.worxbend.tui.core.Direction.Vertical Direction.Vertical]] stacks them.
    */
  def splitPane(
      first: Element,
      second: Element,
      splitPercent: Signal[Int],
      axis: Direction = Direction.Horizontal,
  )(using ReactiveScope): SplitPaneElement =
    SplitPaneElement(
      first,
      second,
      splitPercent.get,
      splitPercent.set,
      axis,
      ElementProps(focusable = true, captureOwner = Some(splitPercent)),
    )

  /** An append-only scrolling panel for build output, chat, or a live log, over caller-owned
    * [[io.worxbend.tui.widgets.LogState w.LogState]].
    *
    * The state holds a bounded ring of lines and follows the tail by default; scrolling up detaches, scrolling back to
    * the bottom re-attaches. Create it once outside `view`. Appending a line to it on the render thread is drawn on the
    * next loop iteration with no `Signal` write: the state is versioned and the node watches it.
    *
    * Up/Down and PageUp/PageDown scroll while focused; the wheel scrolls on hover.
    */
  def log(state: w.LogState): LogElement =
    LogElement(state)

  /** The tail of a [[LogRing]] — records from `JulBridge.attach(ring)`, a `CaptureStdio.Console(ring)` or the app's own
    * `ring.log(...)` — one per row, newest at the bottom; see [[LogConsoleElement]] for the row format.
    *
    * Filter with `.minLevel(LogLevel.Warning)` and `.loggerPrefix("app.net")`. There is no state to own and no scroll:
    * the console follows the tail, so it is built in the view like any other node, typically behind a `Signal[Boolean]`
    * the app flips from a key binding. Themed at construction: the level column takes the ambient [[Theme]]'s `warning`
    * and `error`, the timestamp and logger its `muted`.
    */
  def logConsole(ring: LogRing)(using theme: Theme): LogConsoleElement =
    LateBinding.themed(theme) { theme =>
      LogConsoleElement(
        ring,
        minimumLevel = io.worxbend.tui.runtime.LogLevel.Trace,
        prefix = "",
        zone = java.time.ZoneId.systemDefault(),
        warningStyle = theme.warning,
        errorStyle = theme.error,
        mutedStyle = theme.muted,
      )
    }

  /** [[logConsole]] that scrolls: `state` is the caller-owned [[LogConsoleState]] — scroll back, detach from the tail
    * and follow it again (`state.toggleFollow()` for a key of the app's own). Focusable; while focused Up/Down and
    * PageUp/PageDown scroll, `Home` jumps to the oldest record and `End` follows the tail, and the wheel scrolls on
    * hover. Create the state once, outside `view`.
    */
  def logConsole(ring: LogRing, state: LogConsoleState)(using theme: Theme): LogConsoleElement =
    val console = logConsole(ring)
    console.copy(scroll = Some(state), props = console.props.copy(focusable = true))

  /** Keeps a failing `subtree` from ending the run: a non-fatal throwable while it is built or painted paints
    * `fallback(error)` in its area instead, logs the failure, and the next frame tries the subtree again. See
    * [[ErrorBoundaryElement]].
    *
    * {{{
    * errorBoundary(error => text(s"chart unavailable: \${error.getMessage}").dim) {
    *   chart(datasets, xBounds, yBounds)
    * }
    * }}}
    */
  def errorBoundary(fallback: Throwable => Element)(subtree: => Element): ErrorBoundaryElement =
    ErrorBoundaryElement(() => subtree, fallback)

  /** [[errorBoundary]] that records the failure in `ring` — at `Error`, under the `io.worxbend.tui.dsl` logger — rather
    * than through `java.util.logging`, so the `logConsole(ring)` showing it needs no `JulBridge`.
    */
  def errorBoundary(fallback: Throwable => Element, ring: LogRing)(subtree: => Element): ErrorBoundaryElement =
    ErrorBoundaryElement(() => subtree, fallback, Some(ring))

  /** A one-row horizontal divider, optionally captioned. Drawn in the ambient [[Theme]]'s `border` style, with the
    * caption in `muted`, so it matches the frames around it.
    *
    * `borderType` picks the weight of the line from the same set panels frame themselves with, so a divider inside a
    * `panel(...).borderType(BorderType.Thick)` can be given the same weight and read as part of the same frame.
    */
  def rule(label: String = "", borderType: w.BorderType = w.BorderType.Plain)(using theme: Theme): WidgetElement =
    LateBinding.themed(theme) { theme =>
      WidgetElement(
        w.Rule(
          Option(label).filter(_.nonEmpty),
          style = theme.border,
          labelStyle = theme.muted,
          borderType = borderType.degraded(theme.glyphs),
        ),
        rows = Some(1),
      )
    }

  /** Banner text drawn from a built-in 3x5 block font — the splash-screen and header building block.
    *
    * Covers A–Z, 0–9 and common punctuation; lowercase is folded to uppercase and anything unknown renders blank. The
    * node claims exactly the font's glyph height, so it does not need a `.length(...)`.
    */
  def bigText(content: String): WidgetElement =
    WidgetElement(w.BigText(content), rows = Some(w.BigText.GlyphHeight))

  /** A menu / dropdown / context-menu popup over `items`; `onSelect` fires with the index chosen by Enter or a click.
    */
  def menu(items: Seq[w.MenuEntry], state: w.MenuState)(onSelect: Int => Unit): MenuElement =
    MenuElement(items, state, onSelect)

  /** A collapsed option chooser: one row showing the option in force, and, while open, the whole option list beneath it
    * as a bordered popup. Enter, Space or Down (or a click) opens it; Enter or a click on an option commits it through
    * `onSelect`; Escape closes it without changing anything.
    *
    * Reach for this rather than [[select]] when the list is long enough that stepping through it one option per
    * keystroke is work, or when the user needs to see the options to choose between them. `state` is caller-owned, like
    * every other widget state: it holds whether the list is showing and where the highlight sits, and it must outlive a
    * single frame, so keep it in a field rather than building one inside `view`.
    */
  def dropdown(options: Seq[String], selected: Int, state: w.DropdownState, maxVisibleRows: Int = 8)(
      onSelect: Int => Unit
  ): DropdownElement =
    DropdownElement(options, selected, state, onSelect, maxVisibleRows)

  /** [[dropdown(options:Seq*]] bound to a caller-owned `Signal`, the way [[select]] and [[radioGroup]] take theirs: the
    * selected index is read tracked, and a committed option is written straight back. Shows the default eight rows at
    * most; the overload above takes `maxVisibleRows`, since Scala allows default arguments on only one overload.
    */
  def dropdown(options: Seq[String], selected: Signal[Int], state: w.DropdownState)(using
      ReactiveScope
  ): DropdownElement =
    DropdownElement(options, selected.get, state, selected.set)

  /** A bordered popup of help text sized to its content — overlay it near what it describes (see [[positioned]]). */
  def tooltip(text: String): WidgetElement =
    val tip = w.Tooltip(text)
    // the row claim is what makes a container hand the tooltip exactly its own height rather than a share of the area
    WidgetElement(tip, rows = tip.heightAt(0))

  /** An anchored floating overlay attached to `trigger`. While `open`, floats `content` via [[PortalQueue]] (escaping
    * enclosing `panel` and `scrollView` clipping), places it via [[Popups.placeVertically]] according to `placement`,
    * traps focus inside `content`, and dismisses on outside click or unmodified `Esc`.
    */
  def popover(
      open: Boolean,
      placement: PopoverPlacement = PopoverPlacement.Auto,
      onDismiss: () => Unit = () => (),
  )(trigger: Element)(content: Element): Element =
    PopoverElement(open, placement, onDismiss, trigger, content)

  /** A slide-in drawer docked to `side` over a translucent tinted scrim. While `open`, `body` is suppressed from focus
    * and input, `Tab`/`Shift+Tab` stay inside `panelContent`, and `Esc` or clicking the scrim calls `onDismiss`.
    */
  def drawer(
      side: DrawerSide,
      open: Boolean,
      size: Constraint = Constraint.Length(32),
      onDismiss: () => Unit = () => (),
  )(panelContent: Element)(body: Element): Element =
    DrawerElement(side, open, size, onDismiss, panelContent, body)

  /** Places `content` at an absolute `(dx, dy)` offset inside its area, sized `width` x `height`. */
  def positioned(dx: Int, dy: Int, width: Int, height: Int)(content: Element): PositionedElement =
    PositionedElement(dx, dy, width, height, content)

  /** An overlay anchored `dx`/`dy` from this point in the tree that is **not** clipped by its container: the frame root
    * draws it last, over everything else, clipped only by the terminal.
    *
    * Reach for it when the overlay is opened from inside a bordered [[panel]] or a [[scrollView]] and has to spill past
    * that pane — a dropdown, a context menu, a tooltip on a table row. Reach for [[positioned]] instead when the
    * overlay belongs to its pane and should be trimmed at its edge, and for [[layers]] when the overlay covers the
    * whole screen anyway.
    *
    * Only takes effect inside a running [[TuiApp]]; rendering the element by hand falls back to [[positioned]].
    */
  def portal(dx: Int, dy: Int, width: Int, height: Int)(content: Element): PortalElement =
    PortalElement(dx, dy, width, height, content)

  /** A sized, labelled stand-in for content that does not exist yet: a dashed box with `label` centred in it and the
    * box's own size — `40×12` — written underneath, so the layout can be tuned before the real panels are written. It
    * fills whatever its container hands out. The frame and size line draw in the theme's muted style, the label in its
    * accent. See [[io.worxbend.tui.widgets.Placeholder w.Placeholder]].
    */
  def placeholder(label: String)(using theme: Theme): PlaceholderElement =
    LateBinding.themed(theme)(theme => PlaceholderElement(label, theme.accent, ElementProps(style = theme.muted)))

  /** An interactive month grid over a caller-owned cursor: arrows move a day or a week, PageUp/PageDown a month, `t`
    * jumps to today, and Enter chooses the cursor's date, recording it in `state.selected` and handing it to
    * `onSelect`. Keep the state in a field: it holds the cursor between frames. See
    * [[io.worxbend.tui.widgets.DatePicker w.DatePicker]].
    */
  def datePicker(state: w.DatePickerState, onSelect: java.time.LocalDate => Unit = _ => ()): DatePickerElement =
    DatePickerElement(state, onSelect)

  /** A one-row `hh:mm:ss` field over a caller-owned time: Left/Right pick the field, Up/Down step the time by it and
    * wrap past midnight. Read the value back from `state.time`. See
    * [[io.worxbend.tui.widgets.TimePicker w.TimePicker]].
    */
  def timePicker(state: w.TimePickerState): TimePickerElement = TimePickerElement(state)

  /** A slider with two thumbs selecting a sub-range of `state.range`: Left/Right move the focused thumb, Tab and
    * Shift+Tab switch thumbs, and the thumbs never cross or come closer than the state's `minGap`. `onChange` hears the
    * `(low, high)` pair after each move. See [[io.worxbend.tui.widgets.RangeSlider w.RangeSlider]].
    */
  def rangeSlider(state: w.RangeSliderState, onChange: (Int, Int) => Unit = (_, _) => ()): RangeSliderElement =
    RangeSliderElement(state, onChange)

  /** A grid of the 256 xterm colours — the system sixteen, the 6×6×6 cube and the grey ramp — with a caption naming the
    * cursor's index and RGB value. Arrows move, Enter (or a click) chooses: the `Color.Indexed` lands in `state.chosen`
    * and in `onSelect`. With `mode = ColorPickerMode.Rgb` three R/G/B fields sit beside the grid: Tab walks from the
    * grid through them, digits fill the focused one, and Enter chooses their `Color.Rgb` once all three are in
    * `0..255`. See [[io.worxbend.tui.widgets.ColorPicker w.ColorPicker]].
    */
  def colorPicker(
      state: w.ColorPickerState,
      onSelect: io.worxbend.tui.core.Color => Unit = _ => (),
      mode: w.ColorPickerMode = w.ColorPickerMode.Palette,
  ): ColorPickerElement =
    ColorPickerElement(state, onSelect, mode)

  /** A scrollable `offset | hex | ASCII` dump of `bytes` with a selected byte the arrows move — a row per 16 bytes, the
    * selection kept on screen. `ArraySeq.unsafeWrapArray(array)` views an `Array[Byte]` without copying. See
    * [[io.worxbend.tui.widgets.HexViewer w.HexViewer]].
    */
  def hexViewer(bytes: IndexedSeq[Byte], state: w.HexViewerState): HexViewerElement = HexViewerElement(bytes, state)

  /** A collapsible tree whose rows carry columns — build the [[io.worxbend.tui.widgets.TreeTable w.TreeTable]] with the
    * nodes, the column titles, a `cells` lookup by row key and the column widths. Up/Down select, Enter toggles,
    * Right/Left expand/collapse. The state is the same [[io.worxbend.tui.widgets.TreeState w.TreeState]] a [[tree]]
    * takes; key it with `TreeState.keyed` so the `cells` lookup and the expansion follow a node across a refresh.
    */
  def treeTable[K](table: w.TreeTable[K], state: w.TreeState[K]): TreeTableElement[K] = TreeTableElement(table, state)

  /** A tree view of any value, for debugging: `inspect(config)` draws a case class, enum, collection or map with
    * `├─`/`└─` guides, field names in the theme's accent, short all-atom nodes on one row. The description comes from a
    * `Pretty[A]`, which any case class, enum or sealed hierarchy derives through its `Mirror` — declare a `given
    * Pretty[A]` beside a type to change (or redact) how it is shown. See [[io.worxbend.tui.widgets.Inspect w.Inspect]].
    */
  def inspect[A](value: A)(using pretty: io.worxbend.tui.macros.Pretty[A], theme: Theme): InspectElement =
    val described = pretty.describe(value, PrettyValueShape)
    LateBinding.themed(theme)(theme => InspectElement(described, theme.accent, theme.muted))

  /** The collapsible form of `inspect(value)`: a focusable tree over a caller-owned
    * [[io.worxbend.tui.widgets.InspectState w.InspectState]] that remembers which nodes are folded and which row is
    * selected. Up/Down move, Enter/Space (or a click) fold and unfold the selected node, Right unfolds, Left folds or
    * climbs to the parent. Keep the state in a field: it holds the folds between frames. See
    * [[io.worxbend.tui.widgets.Inspect w.Inspect]].
    */
  def inspect[A](value: A, state: w.InspectState)(using
      pretty: io.worxbend.tui.macros.Pretty[A],
      theme: Theme,
  ): InspectElement =
    val described = pretty.describe(value, PrettyValueShape)
    LateBinding.themed(theme) { theme =>
      InspectElement(
        described,
        theme.accent,
        theme.muted,
        Some(state),
        ElementProps(focusable = true),
      )
    }

  /** A scannable QR code for `text` — a URL, a pairing token — drawn two modules per cell in half blocks, dark on light
    * whatever the terminal's own background. Byte mode, the smallest version from 1 to 10 that fits at `ecc`; longer
    * text draws `QR: too long`. See [[io.worxbend.tui.widgets.QrCode w.QrCode]].
    */
  def qrCode(text: String, ecc: w.QrEcc = w.QrEcc.Medium): QrCodeElement = QrCodeElement(w.QrCode(text, ecc))

  /** A one-row navigation trail — `breadcrumb("Home" +: screenLabels, index => …)` inside a [[TuiApp]] — whose middle
    * items fold into `…` when the row is too narrow, by display width. A click on a visible item hands its index to
    * `onSelect`. The separators draw in the theme's muted style, the last item (where the user is) in its accent. See
    * [[io.worxbend.tui.widgets.Breadcrumb w.Breadcrumb]].
    */
  def breadcrumb(items: Seq[String], onSelect: Int => Unit = _ => ())(using theme: Theme): BreadcrumbElement =
    LateBinding.themed(theme) { theme =>
      BreadcrumbElement(items, onSelect, separatorStyle = theme.muted, currentStyle = theme.accent.bold)
    }

  /** Titled sections of which at most one is open:
    * `accordion(state)(AccordionSection("General", general), AccordionSection("Network", network))`. Each header is a
    * [[collapsible]] — Enter or Space toggles it — and opening one closes the other; the open body fills the rows the
    * headers leave. `state` is caller-owned: keep it in a field. See
    * [[io.worxbend.tui.widgets.AccordionState w.AccordionState]].
    */
  def accordion(state: w.AccordionState)(sections: AccordionSection*): AccordionElement =
    AccordionElement.of(state, sections)

  /** An ordered multi-step flow: a progress header (`✓ Account ─ ● Profile ─ ○ Confirm`), the current step's content,
    * and `Back` / `Next` buttons. `Next` runs the step's `validate` first and stays put, showing the message in the
    * theme's error style, when it refuses; on the last step it reads `Finish` and runs `onFinish`. `state` is
    * caller-owned and holds the step on screen — keep it in a field. See [[WizardStep]] and
    * [[io.worxbend.tui.widgets.WizardState w.WizardState]].
    *
    * {{{
    * wizard(signup)(
    *   WizardStep("Account", input(email), () => Option.when(email.value.isEmpty)("email is required")),
    *   WizardStep("Confirm", summary),
    * )(submit())
    * }}}
    */
  def wizard(state: w.WizardState)(steps: WizardStep*)(onFinish: => Unit)(using theme: Theme): WizardElement =
    LateBinding.themed(theme)(theme => WizardElement.of(state, steps, () => onFinish, theme.error))

  /** A row of controls that is one tab stop: `Tab` enters on the control last used, `Left`/`Right` move between them
    * (see [[focusGroup]]). Controls sit at their natural widths a column apart; when the row is too narrow it shows the
    * ones that fit, marked `«`/`»`, and slides to keep the focused one on screen. See
    * [[io.worxbend.tui.widgets.Toolbar w.Toolbar]].
    */
  def toolbar(buttons: Element*): FocusGroupElement =
    FocusGroupElement(ToolbarElement(buttons, gap = 1, divider = None))

  /** [[toolbar]] with an overflow menu: when the row is too narrow, a click on the trailing `»` opens a popup — floated
    * over everything through the frame root — holding the controls that did not fit; a click on one presses it and
    * closes the popup, and a click outside or Esc closes it too. `state` is caller-owned and only remembers whether the
    * popup is open. See [[io.worxbend.tui.widgets.ToolbarState w.ToolbarState]].
    */
  def toolbar(state: w.ToolbarState)(buttons: Element*): FocusGroupElement =
    FocusGroupElement(ToolbarElement(buttons, gap = 1, divider = None, overflow = Some(state)))

  /** [[toolbar]] drawn as one segmented control — `[ Left ]│[ Center ]│[ Right ]` — for a set of related actions. */
  def buttonGroup(buttons: Element*): FocusGroupElement =
    FocusGroupElement(ToolbarElement(buttons, gap = 0, divider = Some("│")))

  /** A tag (chip) field over caller-owned [[io.worxbend.tui.widgets.TagInputState w.TagInputState]]: committed tags
    * draw as chips that wrap onto more rows, followed by the text being typed. Enter or a comma commits the text as a
    * tag, Backspace on an empty field removes the last tag, Tab accepts the dim suggestion from `state.suggestions`.
    * `onChange` hears the tags after each commit or removal; `state.tags` holds them. See
    * [[io.worxbend.tui.widgets.TagInput TagInput]].
    */
  def tagInput(
      state: w.TagInputState,
      onChange: Seq[String] => Unit = _ => (),
      placeholder: String = "",
  ): TagInputElement =
    TagInputElement(state, onChange, placeholder)

  /** A one-row menu bar whose menus drop down over everything else: `Alt+<mnemonic>` (the title's first letter unless
    * the [[io.worxbend.tui.widgets.MenuBarMenu w.MenuBarMenu]] names another) opens a menu and `F10` (the `menu-bar`
    * framework key) the first, whatever holds focus. While a menu is open the arrows move between menus and items,
    * Enter runs the item — `onSelect` receives the menu's and the item's index — and Esc closes it. `state` is
    * caller-owned: keep it in a field.
    *
    * {{{
    * menuBar(Seq(MenuBarMenu("File", Seq(MenuEntry.Item("Open", Some("^O")), MenuEntry.Item("Quit")))), bar) {
    *   case (0, 1) => quit()
    *   case _      => ()
    * }
    * }}}
    */
  def menuBar(menus: Seq[w.MenuBarMenu], state: w.MenuBarState)(onSelect: (Int, Int) => Unit): MenuBarElement =
    MenuBarElement(menus, state, onSelect)

  /** `target` with a right-click menu: a right-button press inside it opens the [[menu]] over `items` at the pointer,
    * flipped away from the frame's edges. Up/Down/Enter work while it is open whatever holds focus; Enter or a click
    * hands the item's index to `onSelect`; Esc or a click elsewhere closes it. `state` is caller-owned.
    */
  def contextMenu(items: Seq[w.MenuEntry], state: w.ContextMenuState)(onSelect: Int => Unit)(
      target: Element
  ): ContextMenuElement =
    ContextMenuElement(target, items, state, onSelect)

  /** A movable, resizable floating window titled `title` around `content`, at the rectangle in caller-owned
    * [[io.worxbend.tui.widgets.WindowState w.WindowState]]. Put windows in a [[windowStack]]: a press raises a window,
    * dragging its title moves it and dragging its `◢` grip resizes it; with focus inside, `Alt+M` / `Alt+R` (the
    * `window-move` / `window-resize` framework keys) enter a keyboard mode where the arrows move or resize it and Enter
    * or Esc leave. See [[io.worxbend.tui.widgets.Window Window]].
    *
    * The frame is drawn in the ambient [[Theme]]'s `border` style; `.frameStyle(...)` recolours it and
    * `.fg(...)`/`.styled(...)` the content, as on a panel.
    */
  def window(title: String, state: w.WindowState)(content: Element)(using theme: Theme): WindowElement =
    LateBinding.themed(theme)(theme =>
      val window = WindowElement.of(title, state, content, theme.border)
      window.copy(props = window.props.copy(glyphs = theme.glyphs))
    )

  /** Draws `windows` at their states' rectangles in stacking order — the window raised last on top — over the area it
    * is given; usually the overlay of `layers(base, windowStack(...))`. Paints nothing between the windows.
    */
  def windowStack(windows: Element*): WindowStackElement = WindowStackElement(windows)

  /** A VT100/xterm virtual terminal view over caller-owned
    * [[io.worxbend.tui.widgets.TerminalViewState w.TerminalViewState]].
    *
    * Create the state once outside `view`. Key presses and pasted text while focused are encoded with
    * [[io.worxbend.tui.core.TerminalEmulator.encodeKey TerminalEmulator.encodeKey]] and
    * [[io.worxbend.tui.core.TerminalEmulator.encodePaste TerminalEmulator.encodePaste]] and handed to `onInput`; mouse
    * wheel events scroll the scrollback buffer.
    */
  def terminalView(
      state: w.TerminalViewState,
      options: w.TerminalViewOptions = w.TerminalViewOptions(),
      onInput: String => Unit = _ => (),
  ): TerminalViewElement =
    TerminalViewElement(state, options, onInput)
