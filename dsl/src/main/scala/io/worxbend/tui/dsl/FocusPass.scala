package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Style}

private[dsl] final case class StylesheetNodeContext(
    raw: Element,
    ancestors: Vector[AncestorMeta],
    state: SelectorState,
    inherited: Style,
    theme: Theme,
)

private[dsl] object FocusPass:

  /** A copy of the tree with every element made unfocusable and marked `inert` — how a layer *below* a modal drops out
    * of the tab order *and* out of event routing while remaining visible. Suppression covers input, not merely tabbing:
    * no element in the returned tree receives a key or a mouse event, whether or not the layer above it contains a
    * focusable of its own ([[EventRouter]] refuses to descend into an inert subtree).
    */
  def suppressFocus(element: Element): Element =
    val cleared = element.withProps(
      element.props.copy(focusable = false, focusState = element.props.focusState.copy(inert = true))
    )
    cleared.withChildren(cleared.children.map(suppressFocus))

  /** Rebuilds the tree with the theme's focus cue stamped on every node, the focused element marked (`props.focused =
    * true`), and every focusable wrapped in a [[TrackedElement]] that records its rendered area; a non-focusable
    * element with user or built-in mouse behavior, or with a pointer shape of its own, is wrapped in a
    * [[PointerElement]] instead, which records its area for pointer-filtered mouse delivery and pointer-shape lookup.
    * Focus indices are assigned in depth-first pre-order — the tab order; pointer ids are a separate numbering that no
    * other pass reads.
    *
    * `focusStyle` goes onto *every* node, not only the focused one, because it is the app's theme cue and not a
    * per-element flag: a collection element paints its selected row in it whether or not it currently holds focus (see
    * [[ListElement]]), so a list sitting beside the focused one — or one in a subtree [[suppressFocus]] cleared for a
    * modal — still has to draw the app's highlight rather than the plain reverse-video default. `props.focused` is what
    * distinguishes the one element keystrokes go to, and it is set here on exactly one node.
    *
    * `bounds` is the host's node-bounds recorder when recording is on. Then every node `fullBounds` asks for — all of
    * them when it is true, else only keyed nodes, containers, input targets, nodes with a pointer role and everything
    * under a [[BoundsAwareElement]], inert ones included since they still paint — is additionally wrapped in a
    * [[BoundsElement]] carrying its pre-order id and the id of its last descendant, placed *inside* any input wrapper
    * so [[EventRouter]] still finds the `TrackedElement`/`PointerElement` where it looks for them. With `None` no
    * wrapper is built and the tree is exactly what it was before recording existed — and `onBoundsDemand` is called for
    * every [[BoundsAwareElement]] met on the way, which is how a host that is not recording learns that the tree it is
    * about to paint has a consumer and records the next frame.
    *
    * `onFocusPath` is handed the child positions, root first, that lead to the focused element in the returned tree
    * (`None` when nothing is focused) — the path key routing would otherwise search the whole tree for on every event.
    * `onTargetPath` is handed the same for every input target, innermost first (the trail as kept, not reversed, so a
    * frame allocates nothing for it): what mouse routing follows instead of searching for the target hit.
    * `onTargetNode` receives the original description before theming copies it, so capture can distinguish unkeyed
    * owners by reference and keyed owners by logical identity rather than by frame-local numbering.
    *
    * `gestures` is the host's [[PointerGestures]]. A node the gestures have a role for — selectable text — is wrapped
    * in a [[BoundsElement]] carrying its [[PointerRoles]] even when `bounds` is `None`, recording into the same
    * recorder, so a press can find it and its overlay is composed as it paints. Inert nodes take no role.
    */
  def decorate(
      root: Element,
      tracker: FocusTracker,
      focusStyle: Style,
      bounds: Option[NodeBounds] = None,
      onBoundsDemand: () => Unit = () => (),
      disabledStyle: Style = Style.Default.dim,
      onMotionDemand: () => Unit = () => (),
      onCueDemand: () => Unit = () => (),
      theme: Theme = Theme.default,
      onFocusPath: Option[Vector[Int]] => Unit = _ => (),
      gestures: Option[PointerGestures] = None,
      fullBounds: Boolean = true,
      onTargetPath: (InputTarget, List[Int]) => Unit = (_, _) => (),
      onTargetNode: (InputTarget, Element) => Unit = (_, _) => (),
      tooltips: Option[TooltipDwellTracker] = None,
      tooltipClock: () => Long = () => System.nanoTime(),
      stylesheet: Stylesheet = Stylesheet.Empty,
      onFocusContext: (Int, StylesheetNodeContext) => Unit = (_, _) => (),
  ): Element =
    val sinks = FocusPassSinks(
      onBoundsDemand,
      onMotionDemand,
      onCueDemand,
      onFocusPath,
      onTargetPath,
      onTargetNode,
      onFocusContext,
    )
    FocusWalk(
      tracker,
      focusStyle,
      disabledStyle,
      theme,
      bounds,
      gestures,
      fullBounds,
      sinks,
      tooltips,
      tooltipClock,
      stylesheet,
    ).run(root)

  /** The theme's component styles for `element`'s role: its `.variant(...)`, else the role its node type declares. */
  private def componentOf(element: Element, theme: Theme): StateStyles =
    element.props.variant.orElse(element.componentRole).fold(StateStyles.Empty)(theme.component)

  /** Layers resolved stylesheet properties beneath explicit inline fluent builders. */
  private[dsl] def applyStylesheet(element: Element, resolved: ResolvedStyle, theme: Theme): Element =
    if resolved.isEmpty then element
    else
      val nextStyle   =
        if resolved.style == Style.Default then element.props.style
        else resolved.style.patch(element.props.style)
      val nextOpacity =
        if element.props.opacity == 1.0 then resolved.opacity.getOrElse(1.0)
        else element.props.opacity
      val nextTint    = element.props.tint.orElse(resolved.tint)
      val withProps   = element.withProps(
        element.props.copy(style = nextStyle, opacity = nextOpacity, tint = nextTint)
      )
      withProps match
        case panel: PanelElement =>
          val nextFrame  =
            if resolved.frameStyle == Style.Default then panel.frameStyle
            else if panel.frameStyle == theme.border || panel.frameStyle == Style.Default then
              panel.frameStyle.patch(resolved.frameStyle)
            else resolved.frameStyle.patch(panel.frameStyle)
          val nextBorder =
            resolved.borderType match
              case Some(bt) if panel.borderType == io.worxbend.tui.widgets.BorderType.Plain => bt
              case _                                                                        => panel.borderType
          panel.copy(frameStyle = nextFrame, borderType = nextBorder)
        case win: WindowElement  =>
          val nextFrame =
            if resolved.frameStyle == Style.Default then win.frameStyle
            else if win.frameStyle == theme.border || win.frameStyle == Style.Default then
              win.frameStyle.patch(resolved.frameStyle)
            else resolved.frameStyle.patch(win.frameStyle)
          win.copy(frameStyle = nextFrame)
        case other               => other

  /** Where [[decorate]] reports what it learned on the way down; each callback is described there. */
  private final case class FocusPassSinks(
      onBoundsDemand: () => Unit,
      onMotionDemand: () => Unit,
      onCueDemand: () => Unit,
      onFocusPath: Option[Vector[Int]] => Unit,
      onTargetPath: (InputTarget, List[Int]) => Unit,
      onTargetNode: (InputTarget, Element) => Unit,
      onFocusContext: (Int, StylesheetNodeContext) => Unit,
  )

  /** One [[decorate]] walk. Owns the walk's numbering and trails; built, run once and dropped on the calling (render)
    * thread, so its mutable state is never shared.
    */
  private final class FocusWalk(
      tracker: FocusTracker,
      focusStyle: Style,
      disabledStyle: Style,
      theme: Theme,
      bounds: Option[NodeBounds],
      gestures: Option[PointerGestures],
      fullBounds: Boolean,
      sinks: FocusPassSinks,
      tooltips: Option[TooltipDwellTracker],
      tooltipClock: () => Long,
      stylesheet: Stylesheet,
  ):
    private var counter        = 0
    private var pointerCounter = 0
    private var nodeCounter    = 0
    // child positions from the root down to the node being transformed, innermost first, and the trail that led to the
    // focused node — the path key routing follows instead of searching the tree for it
    private var trail          = List.empty[Int]
    private var focusedTrail   = Option.empty[Vector[Int]]
    // the scroll views enclosing the node being transformed, innermost first, each gathering the visibility request it
    // will act on before it paints — the focused descendant's, or the first `.ensureVisible` mark's
    private var revealing      = List.empty[PendingReveal]
    private var activeToolbar  = Option.empty[Int]
    // ancestor metadata for stylesheet descendant combinators — only populated when `!stylesheet.isEmpty`
    private var ancestors      = Vector.empty[AncestorMeta]

    def run(root: Element): Element =
      tracker.clearSlidingMembers()
      val decorated = transform(
        root,
        ancestorInert = false,
        ancestorDisabled = false,
        inherited = Style.Default,
        ancestorUnselectable = false,
        ancestorAware = false,
      )
      sinks.onFocusPath(focusedTrail)
      decorated

    private def transform(
        built: Element,
        ancestorInert: Boolean,
        ancestorDisabled: Boolean,
        inherited: Style,
        ancestorUnselectable: Boolean,
        ancestorAware: Boolean,
    ): Element =
      val element      = resolved(built)
      val cascade      = cascadeOf(element, inherited)
      val inert        = ancestorInert || element.props.inert
      // a node that reads where its subtree painted — the click-outside backdrop — needs every node under it recorded
      val aware        = ancestorAware || (element match
        case _: BoundsAwareElement => true
        case _                     => false)
      // `.selectable(false)` opts the whole subtree out of text selection
      val unselectable = ancestorUnselectable || element.props.selectable.contains(false)
      val disabled     = ancestorDisabled || element.props.disabled
      val path         = trail
      val nodeId       = nodeCounter
      nodeCounter += 1
      val states       = componentOf(element, theme)
      signalDemands(element, states)
      val selectorSt   =
        if stylesheet.isEmpty then SelectorState.None
        else currentSelectorState(element, inert, disabled)
      val styled       =
        if stylesheet.isEmpty then element
        else
          applyStylesheet(
            element,
            stylesheet.resolve(
              element.debugName,
              element.props.styleId,
              element.props.styleClasses,
              ancestors,
              selectorSt,
            ),
            theme,
          )
      val childCascade =
        if styled.eq(element) then cascade
        else cascadeOf(styled, inherited)
      val current      = inputWrapped(styled, built, inert, disabled, states, inherited)
      if !stylesheet.isEmpty then
        current match
          case tracked: TrackedElement =>
            sinks.onFocusContext(
              tracked.index,
              StylesheetNodeContext(element, ancestors, selectorSt, inherited, theme),
            )
          case _                       => ()
      markVisible(element, inert, nodeId)
      val outerToolbar = activeToolbar
      if !inert then
        element match
          case _: ToolbarElement => activeToolbar = Some(nodeId)
          case _                 => ()
      val children     =
        if stylesheet.isEmpty then
          transformChildren(styled, current, inert, disabled, childCascade, unselectable, aware)
        else
          val outerAncestors = ancestors
          ancestors = outerAncestors :+ AncestorMeta(
            element.debugName,
            element.props.styleId,
            element.props.styleClasses,
            selectorSt,
          )
          val result         = transformChildren(styled, current, inert, disabled, childCascade, unselectable, aware)
          ancestors = outerAncestors
          result
      activeToolbar = outerToolbar
      val withTooltip  = updateTooltip(current, children, inert, disabled, path)
      recordWrapped(styled, withTooltip, nodeId, rolesFor(element, inert, disabled, unselectable), aware, inert, path)
        .withChildren(children)

    private def updateTooltip(
        current: Element,
        children: Seq[Element],
        inert: Boolean,
        disabled: Boolean,
        path: List[Int],
    ): Element =
      def evaluate(tip: TooltipElement, hostNode: Element): TooltipElement =
        val active = !inert && !disabled &&
          (hostNode.props.focused || hostNode.props.hovered || children.exists(tooltipActive))
        val tipId  = tip.props.focusKey.orElse(tip.inner.props.focusKey).getOrElse(path.mkString("."))
        val show   = tooltips.fold(false)(_.evaluate(tipId, active, tip.text, tip.delay, tooltipClock()))
        tip.copy(show = show)
      current match
        case tip: TooltipElement => evaluate(tip, tip)
        case ptr: PointerElement =>
          ptr.inner match
            case tip: TooltipElement => ptr.copy(inner = evaluate(tip, ptr))
            case _                   => ptr
        case other               => other

    private def tooltipActive(node: Element): Boolean =
      node.props.focused || node.props.hovered || node.children.exists(tooltipActive)

    /** A node a themed factory built against the ambient default theme takes this frame's theme instead; a `withStyle`
      * scope is marked applied, because the cascade it asks for happens right here, on the way down.
      */
    private def resolved(built: Element): Element =
      LateBinding.resolve(built, theme) match
        case scope: StyleScopeElement => scope.copy(applied = true)
        case other                    => other

    private def cascadeOf(element: Element, inherited: Style): Style =
      element match
        case scope: StyleScopeElement => inherited.patch(element.props.style).patch(scope.cascade)
        case _                        => inherited.patch(element.props.style)

    private def signalDemands(element: Element, states: StateStyles): Unit =
      if bounds.isEmpty then
        element match
          case _: BoundsAwareElement => sinks.onBoundsDemand()
          case _                     => ()
      // a hover cue, a pressed cue or a pointer shape asked for by name needs all-motion tracking; a theme component
      // with a hovered or pressed style asks for the same as an explicit `.hoverStyle`/`.pressedStyle` does
      val isTooltip = element match
        case _: TooltipElement => true
        case _                 => false
      val hoverCue  =
        element.props.hoverStyle.isDefined || states.hovered != Style.Default || isTooltip || stylesheet.hasHoverRule
      val pressCue  =
        element.props.pressedStyle.isDefined || states.pressed != Style.Default || stylesheet.hasPressedRule
      // a pressed cue asks too: once the button comes back up the control returns to hovered or plain, and only
      // motion reports say which
      if hoverCue || pressCue || element.props.pointerShape.isDefined then sinks.onMotionDemand()
      // a hover or pressed cue is what makes a change of hovered/pressed target change the next frame
      if hoverCue || pressCue then sinks.onCueDemand()

    /** Computes the interaction state that pseudo-classes observe before `inputWrapped` advances the counters. */
    private def currentSelectorState(element: Element, inert: Boolean, disabled: Boolean): SelectorState =
      val isFocusableTarget = !inert && element.props.focusable && !disabled
      val isPointerTarget   = !inert && !isFocusableTarget && isPointerCandidate(element)
      val isFocused         = isFocusableTarget && counter == tracker.focusedIndex
      val liveTarget        =
        if isFocusableTarget then Some(InputTarget.Focus(counter))
        else if isPointerTarget then Some(InputTarget.Pointer(pointerCounter))
        else None
      val isHovered         = !disabled && liveTarget.isDefined &&
        tracker.isSame(tracker.hoveredTarget, tracker.hoveredKey, liveTarget, element.props.focusKey)
      val isPressed         = !disabled && liveTarget.isDefined &&
        tracker.isSame(tracker.pressedTarget, tracker.pressedKey, liveTarget, element.props.focusKey)
      SelectorState(focused = isFocused, hovered = isHovered, pressed = isPressed, disabled = disabled)

    private def isPointerCandidate(element: Element): Boolean =
      element.props.focusable || element.props.onMouse.isDefined || element.props.onMouseContext.isDefined ||
        element.builtinMouseHandler.isDefined || element.previewMouseHandler.isDefined || element.pointerShape.isDefined

    /** The themed node, wrapped as a focus target, a pointer target, or not at all. */
    private def inputWrapped(
        element: Element,
        built: Element,
        inert: Boolean,
        disabled: Boolean,
        states: StateStyles,
        inherited: Style,
    ): Element =
      if inert then themed(element, focused = false, disabled, None, states, inherited)
      else if element.props.focusable && !disabled then focusWrapped(element, built, disabled, states, inherited)
      // a node that only asks for a pointer shape is a pointer target too: the shape is resolved by hit-testing, so a
      // `link` with no handler still has to record where it painted. A disabled control is one as well — it is out of
      // the tab order, but a press on it must land on it (and do nothing) rather than on whatever is drawn beneath.
      else if isPointerCandidate(element)
      then pointerWrapped(element, built, disabled, states, inherited)
      else themed(element, focused = false, disabled, None, states, inherited)

    private def focusWrapped(
        element: Element,
        built: Element,
        disabled: Boolean,
        states: StateStyles,
        inherited: Style,
    ): Element =
      val index  = counter
      counter += 1
      val target = InputTarget.Focus(index)
      if index == tracker.focusedIndex then
        focusedTrail = Some(trail.reverse.toVector)
        revealing.foreach(_.focus(RevealProbe.focusId(index)))
      activeToolbar.foreach(stripId => tracker.recordSlidingMember(index, stripId))
      sinks.onTargetPath(target, trail)
      sinks.onTargetNode(target, built)
      TrackedElement(
        themed(element, focused = index == tracker.focusedIndex, disabled, Some(target), states, inherited),
        index,
        tracker,
      )

    private def pointerWrapped(
        element: Element,
        built: Element,
        disabled: Boolean,
        states: StateStyles,
        inherited: Style,
    ): Element =
      val id     = pointerCounter
      pointerCounter += 1
      val target = InputTarget.Pointer(id)
      sinks.onTargetPath(target, trail)
      if !disabled then sinks.onTargetNode(target, built)
      PointerElement(themed(element, focused = false, disabled, Some(target), states, inherited), id, tracker)

    private def themed(
        element: Element,
        focused: Boolean,
        disabled: Boolean,
        target: Option[InputTarget],
        component: StateStyles,
        inherited: Style,
    ): Element =
      val live = !disabled && target.isDefined
      element.withProps(
        element.props.copy(
          style = if inherited eq Style.Default then element.props.style else inherited.patch(element.props.style),
          focusState = element.props.focusState.copy(
            focused = focused,
            focusStyle = focusStyle,
            disabled = disabled,
            disabledStyle = disabledStyle,
            hovered = live && tracker.isSame(tracker.hoveredTarget, tracker.hoveredKey, target, element.props.focusKey),
            pressed = live && tracker.isSame(tracker.pressedTarget, tracker.pressedKey, target, element.props.focusKey),
            component = component,
            theme = theme,
          ),
        )
      )

    /** Hands an `.ensureVisible` mark to the enclosing scroll views, before the node's own view starts gathering. */
    private def markVisible(element: Element, inert: Boolean, nodeId: Int): Unit =
      if element.props.ensureVisible && !inert then
        val id = RevealProbe.visibleId(element.props.focusKey.getOrElse(nodeId.toString))
        revealing.foreach(_.visible(id))

    /** Transforms `current`'s children with the trail and the gathering scroll views kept in step, then restores both
      * and hands a scroll view the reveal its subtree asked for. Inert trees still paint, including deferred portals:
      * they keep theme and coordinate wrappers, but no input records.
      */
    private def transformChildren(
        element: Element,
        current: Element,
        inert: Boolean,
        disabled: Boolean,
        cascade: Style,
        unselectable: Boolean,
        aware: Boolean,
    ): Seq[Element] =
      val enclosing = revealing
      val gathering = element match
        case scroll: ScrollViewElement if !inert => Some(PendingReveal(scroll.followsFocus))
        case _                                   => None
      gathering.foreach(pending => revealing = pending :: revealing)
      val outer     = trail
      var position  = 0
      val children  =
        viewportWrapped(
          element,
          current.children.map { child =>
            // a scroll view's content sits one level down, under the viewport wrapper `viewportWrapped` adds
            trail = element match
              case _: ScrollViewElement => 0 :: position :: outer
              case _                    => position :: outer
            position += 1
            transform(child, inert, disabled, cascade, unselectable, aware)
          },
        )
      trail = outer
      revealing = enclosing
      element match
        case scroll: ScrollViewElement => scroll.state.pendingReveal = gathering.flatMap(_.chosen)
        case _                         => ()
      children

    private def rolesFor(element: Element, inert: Boolean, disabled: Boolean, unselectable: Boolean): PointerRoles =
      gestures.fold(PointerRoles.Empty)(g =>
        if inert then PointerRoles.Empty else rolesOf(element, g, disabled, unselectable)
      )

    private def rolesOf(node: Element, g: PointerGestures, disabled: Boolean, unselectable: Boolean): PointerRoles =
      // an unfocusable leaf takes the role only while a selection may need it — see `TextSelection.recordsLeaves`
      val selectable = g.selection.enabled && !unselectable &&
        (node.props.selectable.contains(true) || TextSelection.selectableByDefault(node)) &&
        (node.props.focusable || g.leavesThisFrame)
      PointerRoles(
        selectable = selectable,
        drag = if disabled then None else node.props.dragPayload,
        drop = if disabled then None else node.props.dropTarget,
        dragSelects = selectable && TextSelection.selectsOnDrag(node),
      )

    /** `current` with its bounds record and reveal mark, both under any input wrapper. Runs after the children, so
      * `nodeCounter - 1` is the node's last descendant id.
      */
    private def recordWrapped(
        element: Element,
        current: Element,
        nodeId: Int,
        roles: PointerRoles,
        aware: Boolean,
        inert: Boolean,
        path: List[Int],
    ): Element =
      // a selection holds on to the node by its key, or else by its path of child positions — both survive nodes being
      // added elsewhere in the tree, which a pre-order id does not
      val anchor      = Option.when(roles.selectable)(TextSelection.anchorFor(element.props.focusKey, path))
      // narrow recording keeps what a reader asks for by name or by role: keyed nodes, containers, input targets, nodes
      // with a pointer role, and everything under a bounds-aware node; full recording keeps every node
      val inputTarget = current match
        case _: TrackedElement | _: PointerElement => true
        case _                                     => false
      val wanted      = fullBounds || aware || inputTarget || element.props.focusKey.isDefined ||
        element.children.nonEmpty || !roles.isEmpty
      val recorded    = bounds.filter(_ => wanted).orElse(gestures.filter(_ => !roles.isEmpty).map(_.recorder)) match
        case Some(recorder) => boundsWrapped(current, nodeId, nodeCounter - 1, recorder, roles, gestures, anchor)
        case None           => current
      val occluded    = CaretOcclusionElement.around(recorded)
      val isPortal    = element match
        case _: PortalElement => true
        case _                => false
      val composited  =
        if !isPortal && CompositeElement.needsCompositing(element.props) then
          compositeWrapped(occluded, element.props.opacity, element.props.tint)
        else occluded
      if element.props.ensureVisible && !inert then
        revealWrapped(composited, element.props.focusKey.getOrElse(nodeId.toString))
      else composited
  end FocusWalk

  /** `current` with a [[BoundsElement]] around the themed node — *under* an input wrapper, never over it, so the walks
    * in [[EventRouter]] that match on `TrackedElement`/`PointerElement` keep finding them at the node's own level.
    */
  private def boundsWrapped(
      current: Element,
      id: Int,
      lastDescendantId: Int,
      recorder: NodeBounds,
      roles: PointerRoles,
      gestures: Option[PointerGestures],
      anchor: Option[String],
  ): Element =
    def wrap(node: Element): BoundsElement =
      BoundsElement(node, id, lastDescendantId, recorder, roles, if roles.isEmpty then None else gestures, anchor)
    current match
      case tracked: TrackedElement => tracked.copy(inner = wrap(tracked.inner))
      case pointer: PointerElement => pointer.copy(inner = wrap(pointer.inner))
      case other                   => wrap(other)

  /** `current` with a [[CompositeElement]] around the node — under any input, bounds, caret or reveal wrapper, for the
    * reason [[boundsWrapped]] gives.
    */
  private def compositeWrapped(current: Element, opacity: Double, tint: Option[(Color, Double)]): Element =
    current match
      case tracked: TrackedElement      => tracked.copy(inner = compositeWrapped(tracked.inner, opacity, tint))
      case pointer: PointerElement      => pointer.copy(inner = compositeWrapped(pointer.inner, opacity, tint))
      case bounds: BoundsElement        => bounds.copy(inner = compositeWrapped(bounds.inner, opacity, tint))
      case caret: CaretOcclusionElement => caret.copy(inner = compositeWrapped(caret.inner, opacity, tint))
      case reveal: RevealElement        => reveal.copy(inner = compositeWrapped(reveal.inner, opacity, tint))
      case other                        => CompositeElement(other, opacity, tint)

  /** `current` with a [[RevealElement]] around the node — under any input or bounds wrapper, for the reason
    * [[boundsWrapped]] gives and so `ElementTreeSnapshot`/`Inspector` keep finding `BoundsElement` first.
    */
  private def revealWrapped(current: Element, id: String): Element =
    current match
      case tracked: TrackedElement      => tracked.copy(inner = revealWrapped(tracked.inner, id))
      case pointer: PointerElement      => pointer.copy(inner = revealWrapped(pointer.inner, id))
      case bounds: BoundsElement        => bounds.copy(inner = revealWrapped(bounds.inner, id))
      case caret: CaretOcclusionElement => caret.copy(inner = revealWrapped(caret.inner, id))
      case other                        => RevealElement(other, id)

  /** A scroll view renders its content into an offscreen buffer, so every rect the content subtree is handed — and
    * hence every area recorded underneath it — is in content coordinates. Wrapping the content re-anchors those records
    * onto the screen.
    */
  private def viewportWrapped(element: Element, children: Seq[Element]): Seq[Element] =
    element match
      case scroll: ScrollViewElement => children.map(child => ScrollViewportElement(child, scroll.state))
      case _                         => children

/** One scroll view's visibility request as the focus pass finds it, before anything paints: an `.ensureVisible` mark
  * wins over the focused descendant, which counts only when the view follows focus. Built and read inside one
  * [[FocusPass.decorate]] call.
  */
private[dsl] final class PendingReveal(followFocus: Boolean):
  private var marked: Option[String]  = None
  private var focused: Option[String] = None

  def visible(id: String): Unit = if marked.isEmpty then marked = Some(id)

  def focus(id: String): Unit = if followFocus && focused.isEmpty then focused = Some(id)

  def chosen: Option[String] = marked.orElse(focused)
