package io.worxbend.tui.dsl

import io.worxbend.tui.core.{KeyEvent, MouseEvent, MouseEventKind, Position, Rect}
import io.worxbend.tui.terminal.PointerShape

/** Event routing.
  *
  * With a focused element present, a key event starts at the focused element and bubbles up its ancestor chain — at
  * each node the user's `onKeyEvent` runs first, then the framework's built-in behavior (editing, toggling); a `true`
  * result consumes the event. With no focusable elements the tree is walked depth-first, leaves before ancestors, with
  * the same stop-propagation contract.
  *
  * A mouse event starts at the last-painted input target under the pointer, whether focusable or pointer-only, and
  * bubbles along that target's ancestor chain, innermost first. At each node the user's `onMouseEvent` runs first and
  * the element's built-in behavior second. Each handler sees a given event at most once — `false` means keep bubbling
  * outward, never deliver again or fall through to covered siblings.
  *
  * A built-in that declines only reaches an enclosing control's built-in for the wheel ([[reachesOuterBuiltin]]), so a
  * wheel over a button inside a scroll view still scrolls it while a drag stays with the element it landed on.
  *
  * [[FocusTracker]] resolves the target once using the shared paint sequence for both kinds of input node. Deferred
  * portal painting participates in the same sequence; routing looks up that typed identity, not a second geometric
  * search in tree order, and reaches it by the child positions the focus pass recorded for it rather than by searching
  * the tree. Click-to-focus derives from the very same resolution.
  *
  * A subtree marked `props.inert` — every layer a modal or the command palette covers — is skipped by every walk: it
  * receives no event and supplies neither a focus path nor a hit-test path.
  */
private[dsl] object EventRouter:

  /** Routes a key press.
    *
    * With a focused element the event starts there and bubbles to its ancestors. Without one there are two different
    * states, and they are told apart deliberately:
    *   - the tree contains no focusable at all — a dashboard of plain text, say. There is no chain to bubble along, so
    *     the event is offered to every element depth-first; that is the only way a handler on a non-focusable element
    *     can ever see a key.
    *   - the tree *has* focusables and the app took focus off them (`clearFocus`). Then nothing is meant to receive the
    *     key: the documented contract is that it comes straight back out unconsumed, on its way to the app's bindings.
    *     Walking the tree here would fire the `onKeyEvent` of elements the person at the terminal is not pointing at.
    */
  def dispatchKey(root: Element, event: KeyEvent, focusPath: Option[Vector[Int]] = None): Boolean =
    focusedPath(root, focusPath) match
      case Some(leafToRoot)           =>
        leafToRoot.zipWithIndex.exists((element, index) => handlesKey(element, event, bubbling = index > 0))
      case None if hasFocusable(root) => false
      case None                       => dispatchKeyDepthFirst(root, event)

  /** Offers a key press to every live node's [[Element.captureKeyHandler]], in tree pre-order, before anything else
    * sees it — `true` when one consumed it. Inert subtrees and disabled nodes are skipped. A decorator delegates its
    * handler to the node it wraps, so each real node is offered the key once, however many wrappers it carries.
    */
  def dispatchCapture(root: Element, event: KeyEvent, focusPath: Option[Vector[Int]] = None): Boolean =
    val context = FrameContext.current
    val saved   = context.textEntryFocused
    context.textEntryFocused = focusedPath(root, focusPath).flatMap(_.headOption).exists(_.editsText)
    try captureWalk(root, event)
    finally context.textEntryFocused = saved

  private def captureWalk(root: Element, event: KeyEvent): Boolean =
    val offered = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Element, java.lang.Boolean])
    def unwrapped(element: Element): Element =
      element match
        case decorator: DecoratingElement => unwrapped(decorator.inner)
        case other                        => other
    def walk(element: Element): Boolean      =
      if element.props.inert || element.props.isDisabled then false
      else
        val own = element.captureKeyHandler.isDefined && offered.add(unwrapped(element)) &&
          element.captureKeyHandler.exists(_(event))
        own || element.children.exists(walk)
    walk(root)

  /** Whether this tree offers anything to focus, ignoring subtrees a layer above has made inert — those are exactly the
    * elements that are out of the tab order, so a modal's focusables are what counts while it is open.
    */
  private def hasFocusable(element: Element): Boolean =
    !element.props.inert && (element.props.focusable || element.children.exists(hasFocusable))

  /** Routes the resolved [[MouseHit]] along its own ancestor path. There is no second hit test or covered-sibling
    * fallback: a declining overlay bubbles outward, not through to the control it hides. No hit means no delivery.
    */
  def dispatchMouse(
      root: Element,
      event: MouseEvent,
      hit: Option[MouseHit],
      paths: InputTarget => Option[List[Int]] = _ => None,
  ): Boolean =
    val path      = hit.flatMap(found => targetPath(root, found.target, paths)).getOrElse(Nil)
    val previewed =
      path.reverseIterator.exists(element => !element.props.isDisabled && element.previewMouseHandler.exists(_(event)))
    if previewed then true
    else
      path match
        // non-wheel events on a disabled control land on it and stop there;
        // wheel events still reach enabled scrollables
        case target :: _ if target.props.isDisabled && !reachesOuterBuiltin(event.kind) =>
          false
        case _ => path.exists(handlesMouse(_, event, hit))

  /** Whether the captured input node itself is draggable, rather than only one of its ancestors. */
  def targetDraggable(root: Element, target: InputTarget, paths: InputTarget => Option[List[Int]]): Boolean =
    targetPath(root, target, paths).flatMap(_.headOption).exists(_.props.dragPayload.isDefined)

  /** The mouse pointer to show at `position`, given the input target under it.
    *
    * Resolved along the same path a mouse event travels, innermost first: an explicit `.pointer(shape)` anywhere on the
    * path wins — it is the author's word and covers the subtree — and failing that the hit node itself is asked through
    * `pointerShapeAt`, with its own painted area so a node such as a split pane can answer differently for its divider
    * than for its panes. Nothing under the pointer, or a node with no opinion, is [[PointerShape.Default]].
    */
  def pointerShapeAt(
      root: Element,
      position: Position,
      hit: Option[MouseHit],
      paths: InputTarget => Option[List[Int]] = _ => None,
  ): PointerShape =
    val path     = hit.flatMap(found => targetPath(root, found.target, paths)).getOrElse(Nil)
    val disabled = path.headOption.filter(_.props.isDisabled).map(_ => PointerShape.NotAllowed)
    val explicit = path.iterator.flatMap(_.props.pointerShape).nextOption()
    disabled
      .orElse(explicit)
      .orElse(hit.flatMap(found => path.headOption.flatMap(_.pointerShapeAt(position, found.layoutArea))))
      .getOrElse(PointerShape.Default)

  /** Identity of a decorated input node. Focus and pointer numbering occupy distinct typed namespaces. */
  private def targetOf(element: Element): Option[InputTarget] =
    element match
      case tracked: TrackedElement => Some(InputTarget.Focus(tracked.index))
      case pointer: PointerElement => Some(InputTarget.Pointer(pointer.pointerId))
      case _                       => None

  /** The translated layout area of an input target on the path — the hit's own area for the hit target (which, under
    * pointer capture, is the area it had when it was pressed), the recorded one for an enclosing target.
    */
  private def layoutArea(element: Element, hit: Option[MouseHit]): Option[Rect] =
    targetOf(element).flatMap { target =>
      hit.collect { case MouseHit(`target`, area) => area }.orElse {
        element match
          case tracked: TrackedElement => tracked.tracker.bounds.targetBounds(target).map(_.layoutArea)
          case pointer: PointerElement => pointer.tracker.bounds.targetBounds(target).map(_.layoutArea)
          case _                       => scala.None
      }
    }

  /** Original layout bounds, only while the pointer is inside the control's visible portion. */
  private def coveredArea(element: TrackedElement, event: MouseEvent): Option[Rect] =
    element.tracker.bounds
      .targetBounds(InputTarget.Focus(element.index))
      .filter(_.hitArea.contains(event.position))
      .map(_.layoutArea)

  /** The user's `onMouseEvent` first, then the framework's own behavior for this element. */
  private def handlesMouse(element: Element, event: MouseEvent, hit: Option[MouseHit]): Boolean =
    !element.props.isDisabled && (
      element.props.onMouse.exists(_(event)) ||
        element.props.onMouseContext.exists(handler =>
          layoutArea(element, hit).exists(area => handler(MouseContext.of(event, area)))
        ) ||
        builtinArea(element, event, hit).exists(area => element.builtinMouseHandler.exists(_(event, area)))
    )

  /** The area a built-in behavior runs against, and the gate on whether it runs at all.
    *
    * On the hit element that is its translated layout area, not the clipped bounds used to resolve the hit. On an
    * *outer* tracked element it is that element's own layout area, only while the pointer is inside its visible bounds,
    * and only for a wheel event — see [[reachesOuterBuiltin]].
    */
  private def builtinArea(element: Element, event: MouseEvent, hit: Option[MouseHit]): Option[Rect] =
    element match
      case tracked: TrackedElement =>
        hit
          .collect { case MouseHit(InputTarget.Focus(index), area) if index == tracked.index => area }
          .orElse(if reachesOuterBuiltin(event.kind) then coveredArea(tracked, event) else scala.None)
      case pointer: PointerElement =>
        hit.collect { case MouseHit(InputTarget.Pointer(id), area) if id == pointer.pointerId => area }
      case _                       => scala.None

  /** Whether a built-in that declined this event may hand it to an enclosing control's built-in.
    *
    * Only the wheel does. Scrolling is the one gesture whose target is the nearest *scrollable* ancestor rather than
    * the innermost thing under the pointer, so a wheel over a button inside a scroll view has to reach the scroll view
    * — that is the whole reason this fallback exists.
    *
    * A press or a drag must not: an outer control's built-in reads the pointer against its own whole area, so
    * `SplitPaneElement` would move its divider for a drag anywhere in either pane. That was harmless only while
    * built-ins ran on the hit element alone, which for a splitPane meant the pointer was over no smaller focusable —
    * effectively the divider or dead space. Drag-selecting inside a `textInput` in a pane must not yank the divider.
    */
  private def reachesOuterBuiltin(kind: MouseEventKind): Boolean =
    kind match
      case MouseEventKind.ScrollUp | MouseEventKind.ScrollDown | MouseEventKind.ScrollLeft |
          MouseEventKind.ScrollRight =>
        true
      case _ => false

  /** The path to the nearest element satisfying `matches` in this subtree, innermost first and including every ancestor
    * up to `element` — the shared walk behind the input-target and focused-element lookups, inert guard included.
    */
  private def pathWhere(element: Element, matches: Element => Boolean): Option[List[Element]] =
    if element.props.inert then None
    else if matches(element) then Some(List(element))
    else
      element.children
        .to(LazyList)
        .map(pathWhere(_, matches))
        .collectFirst { case Some(path) => path :+ element }

  private def pathToTarget(element: Element, target: InputTarget): Option[List[Element]] =
    pathWhere(element, node => targetOf(node).contains(target))

  /** The path to `target`, innermost first, by the child positions the focus pass recorded for it (`paths`, innermost
    * first as well) when they still lead to that target through no inert node — always, for the tree that pass
    * decorated — else by searching the tree, which is the answer for any other tree.
    */
  private def targetPath(
      root: Element,
      target: InputTarget,
      paths: InputTarget => Option[List[Int]],
  ): Option[List[Element]] =
    paths(target)
      .flatMap(
        _.foldRight(Option(List(root)))((position, path) =>
          path.flatMap(nodes => nodes.head.children.lift(position).map(_ :: nodes))
        )
      )
      .filter(path => targetOf(path.head).contains(target) && path.forall(!_.props.inert))
      .orElse(pathToTarget(root, target))

  /** Routes a key *release* to the focused element and its ancestors, innermost first.
    *
    * Three deliberate differences from [[dispatchKey]], all of them the same decision: a release is not a press.
    *   - Only the user's own `.onKeyRelease` handler is offered. No built-in behaviour fires, because every built-in in
    *     the library is written against a press and would run twice for one keystroke.
    *   - There is no depth-first fallback for a tree with nothing focusable. A release with no focused element has
    *     nowhere sensible to go, and offering it to every node would fire a handler for a key the user pressed while
    *     something else entirely had the keyboard.
    *   - The caller does not fall back to the application's bindings — see `TuiApp`. A binding is a press vocabulary,
    *     and firing it on the way up would run every chord twice.
    */
  def dispatchKeyRelease(root: Element, event: KeyEvent, focusPath: Option[Vector[Int]] = None): Boolean =
    focusedPath(root, focusPath) match
      case Some(leafToRoot) => leafToRoot.exists(_.props.onKeyUp.exists(_(event)))
      case None             => false

  /** Delivers a bracketed paste to the focused element's paste behavior. */
  def dispatchPaste(root: Element, text: String, focusPath: Option[Vector[Int]] = None): Boolean =
    focusedPath(root, focusPath) match
      case Some(leafToRoot) =>
        val leaf = leafToRoot.head
        leaf.props.onPaste.exists(_(text)) || leaf.builtinPasteHandler.exists(_(text))
      case None             => false

  /** The user's `onKeyEvent` first, then the framework's own behavior for this element.
    *
    * A built-in only runs on the *focused* element. Both key walks offer the event to elements that are not focused —
    * the ancestors an unconsumed key bubbles through, and every node of the depth-first walk when nothing is focusable
    * at all — and a built-in firing there would mean typing into an unfocused text input, or one arrow key moving two
    * nested lists. The user's own handler is deliberately not gated: `onKeyEvent` on a container is how an app takes
    * keys that no focused descendant wanted. A container can explicitly opt its navigation into the same bubbling phase
    * through `bubbledKeyHandler`; ordinary editing built-ins remain focused-only.
    */
  private def handlesKey(element: Element, event: KeyEvent, bubbling: Boolean = false): Boolean =
    !element.props.isDisabled &&
      (element.props.onKey.exists(_(event)) || (element.props.focused && element.builtinKeyHandler.exists(_(event))) ||
        (bubbling && !element.props.focused && element.bubbledKeyHandler.exists(_(event))))

  private def dispatchKeyDepthFirst(element: Element, event: KeyEvent): Boolean =
    !element.props.inert &&
      (element.children.exists(dispatchKeyDepthFirst(_, event)) || handlesKey(element, event))

  /** The focused element and its ancestors, innermost first. */
  private def pathToFocused(element: Element): Option[List[Element]] =
    pathWhere(element, isFocused)

  private def isFocused(node: Element): Boolean = node.props.focused && node.props.focusable

  /** [[pathToFocused]], following `retained` — the child positions the focus pass recorded on its way to the focused
    * element — instead of searching, when they still lead to a focused element through no inert node. They always do
    * for the tree the same pass decorated; the search is the answer for any other tree, and for none recorded.
    */
  private def focusedPath(root: Element, retained: Option[Vector[Int]]): Option[List[Element]] =
    retained
      .flatMap(
        _.foldLeft(Option(List(root)))((path, position) =>
          path.flatMap(nodes => nodes.head.children.lift(position).map(_ :: nodes))
        )
      )
      .filter(path => isFocused(path.head) && path.forall(!_.props.inert))
      .orElse(pathToFocused(root))
