package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Constraint, Direction, KeyEvent, MouseEvent, Position, Rect, Style, Widget}
import io.worxbend.tui.terminal.PointerShape
import io.worxbend.tui.widgets as w

/** Framework key behavior an element performs while focused, `true` when the event is consumed. */
private[dsl] type BuiltinKeyHandler = KeyEvent => Boolean

/** Framework mouse behavior: the event plus the element's rendered area, `true` when the event is consumed. */
private[dsl] type BuiltinMouseHandler = (MouseEvent, Rect) => Boolean

/** Framework paste behavior: the pasted text, `true` when this element took it. */
private[dsl] type BuiltinPasteHandler = String => Boolean

/** A node of the retained-mode UI tree.
  *
  * Every element ultimately renders through a `tui-core` [[Widget]] — the DSL is a declarative layer over
  * `tui-widgets`, never a parallel rendering path. The hierarchy is plain data: construction tests can inspect `props`,
  * `children` and `widget`, and styling extensions rebuild nodes instead of mutating them.
  *
  * The node types' constructors, `copy` methods and pattern extractors are not part of the compatibility contract — the
  * factories (`text`, `panel`, `list`, …) and the fluent builders on them are. A node gains a field whenever its
  * factory gains an option, and before 1.0 a node may become a `final class` behind its factory with no user-visible
  * change, so application code names a node type at most as a result type and never destructures one.
  *
  * The node types themselves live one family per file (`LayoutElements`, `DisplayElements`, …). What closes the
  * hierarchy to outside implementors is the `private[dsl]` on [[withProps]]: no class outside this package can
  * implement a package-private member, so no class outside this package can extend `Element`. That is why the trait is
  * deliberately *not* `sealed` — sealing would add nothing but a rule that all 53 node types share one file.
  */
trait Element:

  /** This node's own type, so a fluent extension gives back what it was handed: `progressBar(0.5).fill.bare`
    * type-checks because `.fill` returns a `ProgressBarElement`, not an abstract `Element`. Every concrete node fixes
    * it to itself with one line, `type Self = ThatNodeType`.
    */
  type Self >: this.type <: Element

  def props: ElementProps
  def style: Style = props.style

  /** This element with `style` as its own — the *content* style on every node: a text's text, a list's body, a panel's
    * children and inner area. A container's border is `frameStyle` instead. The fluent builders (`.fg`, `.bold`,
    * `.styled(...)`) edit the same style rather than replacing it.
    */
  def style(style: Style): Self = withProps(props.copy(style = style))
  def widget: Widget
  def children: Seq[Element]    = Seq.empty

  /** This node rebuilt with different props — the single write path behind every styling and layout extension. */
  private[dsl] def withProps(props: ElementProps): Self

  /** Containers rebuild with transformed children during the focus pass; leaves ignore it. */
  private[dsl] def withChildren(children: Seq[Element]): Element = this

  /** Framework behavior an interactive element performs when focused (editing, toggling, cycling) — runs after the
    * user's own `onKeyEvent` handler declined the event.
    */
  private[dsl] def builtinKeyHandler: Option[BuiltinKeyHandler] = None

  /** Navigation explicitly delegated by a descendant that declined a key; never used by the no-focus tree walk. */
  private[dsl] def bubbledKeyHandler: Option[BuiltinKeyHandler] = None

  /** Framework mouse behavior (click-to-activate, wheel scrolling, drags), given the event and the element's rendered
    * area. Runs after the user's `onMouseEvent` declined; only ever called on the hit element.
    */
  private[dsl] def builtinMouseHandler: Option[BuiltinMouseHandler] = None

  /** Framework mouse preview hook offered root-to-leaf along the hit target's ancestor path before the target's
    * disabled guard and innermost-first dispatch. A `true` return consumes the event immediately; a `false` return
    * observes it (for example raising an enclosing window) and lets normal dispatch proceed. Skipped on disabled nodes.
    */
  private[dsl] def previewMouseHandler: Option[MouseEvent => Boolean] = None

  /** Framework paste behavior: how a bracketed paste lands in this element while focused. */
  private[dsl] def builtinPasteHandler: Option[BuiltinPasteHandler] = None

  /** Framework key behavior offered *before* the focused element sees the key, on every live node of the tree whether
    * or not it holds focus — the capture phase. For the few nodes whose keys belong to the whole screen while they are
    * in a certain state: a `menuBar` taking its `Alt+<mnemonic>` keys and, while a menu is open, the arrows; a `window`
    * in its keyboard arrange mode; an open `contextMenu`. A handler must decline everything outside that state, or it
    * would take keys from the focused control. Not run on a disabled node or under an inert one.
    */
  private[dsl] def captureKeyHandler: Option[BuiltinKeyHandler] = None

  /** Whether this node, focused, edits text with the `Alt+<letter>` chords of [[TextEntryAltChords]] (word motion,
    * delete-word, yank-pop). A `menuBar`'s capture phase reads it through [[FrameContext]] and lets those chords reach
    * the field instead of opening a menu — see [[MenuBarElement]].
    */
  private[dsl] def editsText: Boolean = false

  /** The mouse pointer this node wants shown over it, when it wants one: the hand over a `button` or a `link`, the
    * I-beam over a text field. `None` leaves the pointer as it is. An explicit `.pointer(shape)` on the node lands in
    * `props.pointerShape` and takes precedence; the interactive nodes override this with their own default.
    */
  def pointerShape: Option[PointerShape] = props.pointerShape

  /** [[pointerShape]] for one cell of this node's painted `area` — the hook for a node whose pointer depends on *where*
    * inside it the mouse is, such as a split pane that is draggable only on its divider. The default is the same answer
    * everywhere.
    */
  private[dsl] def pointerShapeAt(position: Position, area: Rect): Option[PointerShape] =
    val _ = (position, area)
    pointerShape

  /** Whether this node paints nothing of its own and only arranges, spaces or stacks its children — a `row`, a
    * `column`, a `spacer`, a `layers`. The click-outside backdrop uses it to tell a press on a dialog's border or
    * caption (drawn by something) from a press on the blank cells a placement row leaves around the dialog (drawn by
    * nothing): see `dismissibleOverlay`. Every node that draws a glyph, a border or a fill keeps the default.
    */
  private[dsl] def layoutOnly: Boolean = false

  /** The painted portion of an allocation, used for outside dismissal and pointer eligibility. */
  private[dsl] def paintedRect(area: Rect): Rect = area

  /** The caller-owned widget states this node paints — what the host watches for mutations made between frames (see
    * [[ElementHost.pollStates]]). Every node that is handed a [[io.worxbend.tui.core.Versioned]] state answers it here;
    * the walk reaches children by itself, so a node lists only its own.
    */
  private[dsl] def watchedStates: Seq[io.worxbend.tui.core.Versioned] = Nil

  /** Stable caller-owned references that establish an unkeyed built-in's gesture lifetime across rebuilding. Factories
    * bind signal-backed controls through props; stateful controls already declare their caller-owned watched states.
    * Props copies and decorators preserve both. Empty identity is unknown, never evidence of the same owner; neither
    * value equality nor a callback's reference establishes ownership.
    */
  private def captureOwners: Seq[AnyRef] = props.captureOwner.toSeq ++ watchedStates

  private[dsl] final def hasSameCaptureOwner(other: Element): Boolean =
    val original = captureOwners
    val current  = other.captureOwners
    original.nonEmpty && original.size == current.size && original.zip(current).forall((a, b) => a eq b)

  /** The factory-style name of this node — `panel`, `button`, `scrollView` — for the element-tree snapshot and any
    * other diagnostic that has to say what a node *is* without reflecting over its class. Every node type declares its
    * own; a decorator answers with the name of the node it wraps. The default is only there so a node added without one
    * still renders — `ElementTreeSnapshotSpec` fails the build until the override is written.
    */
  def debugName: String = "element"

  /** What this node is called when it is announced — `button Save`, `checkbox agree` — before the interaction states
    * [[ElementHost.accessibleLabel]] appends. Defaults to [[debugName]]; a node with a label of its own says it.
    */
  def accessibleName: String = debugName

  /** The component role this node type draws as when no `.variant(...)` says otherwise — `ButtonRole.Default` for a
    * `button`, `InputRole` for the text fields. `None`, the default, takes no component styles from the theme.
    */
  private[dsl] def componentRole: Option[ComponentRole] = None

  /** True for a node whose focus cue is its selection highlight or scroll position rather than a whole-body restyle —
    * the scrollable collections, which by design paint the same focused and unfocused. The accessibility lint's
    * `NoFocusCue` rule exempts such a node because it cannot judge that cue. Defaults to the list role; a new
    * scrollable node with the same convention overrides it rather than joining a list kept somewhere else.
    */
  private[dsl] def selectionIsFocusCue: Boolean = componentRole.contains(ListRole)

  /** True for a layer that hears a press on its way through rather than taking it: its built-in mouse handler runs, and
    * the press then goes on to the input target painted beneath it as if the layer were not there. A
    * `.passThroughOutside` dropdown's scrim is one. Default `false`.
    */
  private[dsl] def passesPointerThrough: Boolean = false

  /** An invisible press scrim can leave wheel targeting to the content underneath without forwarding presses. */
  private[dsl] def passesWheelThrough: Boolean = false

  /** The space this element claims inside a container when the user set nothing explicit — one-row widgets claim one
    * row vertically but their natural width (or a fill) horizontally.
    */
  private[dsl] def claim: SizeClaim = SizeClaim.Fill

  /** The rows this element needs at `width`, when knowable — the measurement pass scroll views and auto-sizing
    * containers use. `None` means "unmeasurable", never "zero rows".
    *
    * Three sources are consulted, most authoritative first:
    *
    *   1. an explicit `.length(n)` the caller put on this node — the caller's own answer always wins, and any other
    *      explicit constraint (`.fill`, a percentage) is by definition the container's decision, so it measures as
    *      unmeasurable (that first step is [[constrainedHeight]], which every override below shares);
    *   1. the widget itself, when it implements [[io.worxbend.tui.core.Measured Measured]] — a wrapped paragraph, a
    *      markdown document, an animated text that needs room to bounce all know their own content;
    *   1. this node's default [[claim]], for the many one-row controls whose widget has nothing to add.
    *
    * Delegating to the widget is what stops every node type from hand-wiring a bespoke measurement method for its own
    * widget: a leaf whose widget can measure itself needs no override here at all. Containers still override, because
    * the arithmetic over their children is knowledge no single widget has.
    */
  private[dsl] def intrinsicHeight(width: Int): Option[Int] =
    constrainedHeight(measuredHeight(width).orElse(claimedHeight))

  /** The height an explicit constraint on this node fixes, or `fallback` when the caller set none.
    *
    * The policy every `intrinsicHeight` shares: an explicit `.length(n)` is the caller's own answer and always wins;
    * any other explicit constraint (`.fill`, a percentage) is by definition the container's decision, so the node
    * measures as unmeasurable. Only what to do with *no* constraint differs per node, and that is `fallback`.
    */
  private[dsl] final def constrainedHeight(fallback: => Option[Int]): Option[Int] =
    Element.constrainedSize(props.constraint, fallback)

  /** The columns this element needs at `height`, when knowable — what a `flow` lays its children out by, what an
    * `.auto` child of a `row` is sized to, and what `.alignSelf` centres by. `None` means "unmeasurable", never "zero
    * columns".
    *
    * The same three sources [[intrinsicHeight]] consults, one axis over: an explicit `.length(n)` (see
    * [[constrainedWidth]]), then the widget's own [[io.worxbend.tui.core.Measured.widthAt Measured.widthAt]] — which
    * for text is its display width through `CharWidth` — then this node's default [[claim]]. Containers override with
    * the arithmetic over their children.
    */
  private[dsl] def intrinsicWidth(height: Int): Option[Int] =
    constrainedWidth(measuredWidth(height).orElse(claimedWidth))

  /** [[constrainedHeight]] for the horizontal axis: the same policy, so a node answers both questions alike. */
  private[dsl] final def constrainedWidth(fallback: => Option[Int]): Option[Int] =
    Element.constrainedSize(props.constraint, fallback)

  /** What the widget says about its own width, or nothing when it cannot say. */
  private def measuredWidth(height: Int): Option[Int] =
    MeasuredOf.widthAt(widget, height)

  /** The columns this node's default claim fixes, when the claim fixes one at all. */
  private def claimedWidth: Option[Int] =
    claim.horizontal match
      case Constraint.Length(cells) => Some(cells)
      case _                        => None

  /** What the widget says about its own content, or nothing when it cannot say. */
  private def measuredHeight(width: Int): Option[Int] =
    MeasuredOf.heightAt(widget, width)

  /** The rows this node's default claim fixes, when the claim fixes one at all. */
  private def claimedHeight: Option[Int] =
    claim.vertical match
      case Constraint.Length(cells) => Some(cells)
      case _                        => None

  private[dsl] final def layoutItem(direction: Direction): w.LayoutItem =
    w.LayoutItem(props.constraint.getOrElse(claim.along(direction)), widget, props.alignSelf)

/** Every element factory, in one place: `Element.text(...)`, `Element.panel(...)`, and so on. The methods themselves
  * live in [[ElementFactories]] — see there for why — and the package re-exports all of them, so an application that
  * wrote `import io.worxbend.tui.dsl.*` just writes `text(...)`.
  */
object Element extends ElementFactories:

  /** The measurement policy behind [[Element.constrainedHeight]] and [[Element.constrainedWidth]].
    *
    * `.length(n)` is the caller's own answer. `.auto` asks for the content's size, so it measures as the content does
    * (`fallback`). A `Bounded` constraint measures as its base, clamped into its bounds — `.auto.maxSize(30)` is the
    * content's size but no more than 30, and `.fill.minSize(5)` stays unmeasurable because its base is. Every other
    * explicit constraint is the container's decision and measures as unmeasurable. No constraint at all is `fallback`.
    */
  private[dsl] def constrainedSize(constraint: Option[Constraint], fallback: => Option[Int]): Option[Int] =
    constraint match
      case Some(Constraint.Length(cells))           => Some(cells)
      case Some(Constraint.Auto)                    => fallback
      case Some(Constraint.Bounded(min, max, base)) =>
        val floor = math.max(0, min)
        constrainedSize(Some(base), fallback).map(size => math.max(floor, math.min(math.max(floor, max), size)))
      case Some(_)                                  => None
      case None                                     => fallback
