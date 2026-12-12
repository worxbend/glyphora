package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Position, Rect}

import scala.collection.mutable

/** An element in the tree about to render asking to be given focus: where it sits in the tab order, and what identifies
  * it across renders.
  *
  * The identity is the element's focus key when it has one and its position in the tab order otherwise, which is why
  * both fields are here and why the whole value is compared. [[FocusTracker.reconcile]] acts on a request only when it
  * differs from the one the previous frame carried, so an autofocusing element grabs focus once — when it appears — and
  * then leaves the keyboard wherever the user takes it. Without a key an element that *moves* in the tab order looks
  * like a different request and grabs focus again, which is why `.autofocus` reads better with a `.key(...)` beside it.
  */
private[dsl] final case class AutofocusRequest(index: Int, key: Option[String])

/** Where focus stands: a position in the depth-first tab order, and the focus key of the element that was at that
  * position when focus landed there.
  *
  * The two travel together because they are only ever written together — moving focus sets both, and a key without the
  * index it was resolved from says nothing about which element renders focused. Also what [[FocusTracker.pushLayer]]
  * remembers: focus as it stood before a layer covered it, to put the cursor back when that layer goes away.
  */
private final case class FocusAnchor(index: Int, key: Option[String])

private object FocusAnchor:

  /** Nothing focused — see the `-1` note on [[FocusTracker.focusedIndex]]. Named `Cleared` rather than `None` so it
    * cannot be misread as `Option.None` in a file whose focus keys are themselves `Option[String]`.
    */
  val Cleared: FocusAnchor = FocusAnchor(-1, scala.None)

/** Focus and the autofocus request already handled by one covered layer; both must survive its absence. */
private final case class CoveredFocus(anchor: FocusAnchor, autofocus: Option[AutofocusRequest])

/** Per-app focus bookkeeping, owned by a single `TuiApp.runWith` invocation and touched only on the render thread:
  * which focusable (by depth-first order index) has focus, how many exist, and where each rendered last frame (for
  * click-to-focus hit-testing).
  *
  * Where things rendered is [[NodeBounds]]' job — the host's one recorder, handed in — and this class forwards to it:
  * this class decides where focus *is*, that one remembers where the frame *put* everything.
  */
private[dsl] final class FocusTracker(private[dsl] val bounds: NodeBounds = NodeBounds()):

  private var anchor: FocusAnchor = FocusAnchor(0, scala.None)

  var focusableCount: Int = 0

  /** Which focusable holds focus, as a position in the depth-first tab order — or `-1`, meaning nothing does.
    *
    * `-1` is a real state, not an "uninitialised" marker: [[clearFocus]] puts the tracker there deliberately, and while
    * it lasts no element renders focused and every key goes straight past the tree to the app's bindings. `Tab` from
    * there lands on the first focusable and `Shift+Tab` on the last.
    */
  def focusedIndex: Int = anchor.index

  /** The focus key of the element focus is anchored to, if it declared one. */
  def focusedKey: Option[String] = anchor.key

  def focusedKey_=(key: Option[String]): Unit = anchor = anchor.copy(key = key)

  /** The focus keys of the tree the last [[reconcile]] saw, in tab order (`None` for an unkeyed focusable). Kept so
    * [[focusToKey]] can answer "which index is the element named `email`?" without walking the tree again.
    */
  private var focusKeysSeen = Vector.empty[Option[String]]

  /** The focus scope of every focusable in the last reconciled tree, aligned with [[focusKeysSeen]]; empty means "every
    * focusable is its own tab stop", which is what a caller that passes no scopes gets.
    */
  private var scopes = Vector.empty[FocusScope]

  /** The member each focus group was last left on, by group id — where the next `Tab` into the group lands. */
  private val groupEntry    = mutable.Map.empty[Int, Int]
  private var lastAutofocus = Option.empty[AutofocusRequest]

  /** Records where focusable `index` rendered — see [[NodeBounds.recordTarget]]. */
  def record(index: Int, area: Rect, key: Option[String] = None, painted: Option[Rect] = None): Unit =
    if !area.isEmpty then rendered += index
    bounds.recordTarget(InputTarget.Focus(index), area, key = key, painted = painted)

  // Render invocation, not clipped hit area: offscreen scroll content remains reachable so Tab can reveal it.
  private val rendered         = mutable.Set.empty[Int]
  private val renderedPointers = mutable.Set.empty[Int]
  private val slidingStrips    = mutable.Map.empty[Int, Int]
  private var placementsKnown  = false

  private def eligibleIndex(index: Int): Boolean = !placementsKnown || rendered.contains(index)

  // Off-window controls inside a rendered sliding strip (ToolbarElement) stay reachable via group arrows so the strip
  // can slide to reveal them, whereas an unrendered member of a non-sliding layout or unplaced strip stays skipped.
  private def slidingMemberEligible(index: Int): Boolean =
    eligibleIndex(index) || slidingStrips.get(index).exists { stripId =>
      slidingStrips.exists { (memberIndex, owner) => owner == stripId && eligibleIndex(memberIndex) }
    }

  private[dsl] def clearSlidingMembers(): Unit = slidingStrips.clear()

  private[dsl] def recordSlidingMember(index: Int, stripId: Int): Unit = slidingStrips(index) = stripId

  def isPlaced(target: InputTarget): Boolean = target match
    case InputTarget.Focus(index) => eligibleIndex(index)
    case InputTarget.Pointer(id)  => !placementsKnown || renderedPointers.contains(id)

  /** Enables placement filtering, while still admitting portals an embedding caller paints after renderTree returns. */
  def afterPaint(): Unit = placementsKnown = true

  def acceptsFocusedInput: Boolean = focusableCount == 0 || focusedIndex < 0 || eligibleIndex(focusedIndex)

  /** Records where the non-focusable node with mouse behaviour numbered `id` rendered. */
  def recordPointer(
      id: Int,
      area: Rect,
      passThrough: Boolean = false,
      key: Option[String] = None,
      painted: Option[Rect] = None,
      wheelPassThrough: Boolean = false,
  ): Unit =
    if !area.isEmpty then renderedPointers += id
    bounds.recordTarget(InputTarget.Pointer(id), area, passThrough, key, painted, wheelPassThrough)

  /** Published by a scroll view for exactly the duration of its content render, and paired with [[popViewport]] in a
    * `finally` so an exception mid-render cannot leak a translation into a sibling subtree.
    */
  def pushViewport(viewport: ViewportTransform): Unit = FrameCoordinates.push(viewport)

  def popViewport(): Unit = FrameCoordinates.pop()

  /** Drops the input targets the previous frame recorded — see [[NodeBounds.clearTargets]]. */
  def clearAreas(): Unit =
    bounds.clearTargets()
    rendered.clear()
    renderedPointers.clear()
    slidingStrips.clear()
    placementsKnown = false

  /** Re-anchors focus against the focus keys of the tree that is about to render (depth-first order, `None` for unkeyed
    * focusables): a keyed element keeps focus even when its position moved, and the index is clamped into the new
    * range. Areas recorded for the previous frame are dropped — this frame's render re-records them.
    *
    * A remembered key outlives frames its element is missing from. While it is gone no element receives focus or keys;
    * the key is not overwritten from a neighbouring index, so its element reclaims focus when it returns.
    *
    * The deliberately cleared state survives this. A tracker at `-1` with no remembered key — where [[clearFocus]]
    * leaves it — stays at `-1` however the tree changed shape, because the clamp is what an *existing* focus needs and
    * re-anchoring a deliberately dropped one would put the cursor back where the app asked it not to be.
    *
    * `autofocus` is the element asking to be focused, if the tree contains one. It is honoured only when it differs
    * from the request the previous frame carried — that is, when the asking element has just appeared. Honouring it on
    * every frame instead would pin the keyboard to that one element forever: Tab would move focus and the next render
    * would take it straight back.
    */
  def reconcile(
      keys: Seq[Option[String]],
      autofocus: Option[AutofocusRequest],
      focusScopes: Seq[FocusScope] = Seq.empty,
  ): Unit =
    focusKeysSeen = keys.toVector
    scopes = focusScopes.toVector
    focusableCount = keys.size
    if anchor.index < 0 && anchor.key.isEmpty then anchor = FocusAnchor.Cleared
    else
      val reanchored = anchor.key.map(key => keys.indexOf(Some(key)))
      val index      = reanchored.getOrElse(clampedIndex(anchor.index))
      // A remembered key is *kept* while its element is missing, and only an anchor that never had one adopts the key
      // of whatever now sits at the index. A collapsed section or an untaken `if` branch takes its element out of the
      // tree for a frame; rewriting the key from the index there would hand the memory to a neighbouring element, and
      // the field coming back could never reclaim focus. An explicit move (`focusTo`, a click, Tab) clears the key
      // itself, so this only preserves a key nobody asked to give up.
      anchor = FocusAnchor(index, anchor.key.orElse(keys.lift(index).flatten))
    val appeared = autofocus.filterNot(request => lastAutofocus.contains(request))
    lastAutofocus = autofocus
    // an element that has just appeared takes focus even from the cleared state: asking for it is the whole point
    appeared.foreach { request =>
      val index = clampedIndex(request.index)
      anchor = FocusAnchor(index, keys.lift(index).flatten)
    }
    scopeOf(anchor.index).group.foreach(group => groupEntry(group) = anchor.index)
    clearAreas()

  /** An index pulled back inside the tab order, or zero when there is nothing focusable to point at. */
  private def clampedIndex(index: Int): Int =
    if focusableCount > 0 then math.max(0, math.min(index, focusableCount - 1)) else 0

  /** Moves focus to the focusable declared with `.key(name)` in the last reconciled tree; `false` — and nothing changed
    * — when no focusable carries that key, which is what happens when the element sits in a branch the view did not
    * render this frame.
    *
    * Unlike [[focusTo]] the key is *remembered*, so focus then follows that element across later renders even when the
    * tree changes shape: this is a lasting "the cursor belongs on the email field", not a one-off jump to a position.
    */
  def focusToKey(key: String): Boolean =
    val index = focusKeysSeen.indexOf(Some(key))
    if index < 0 || !eligibleIndex(index) then false
    else
      anchor = FocusAnchor(index, Some(key))
      true

  /** Drops focus entirely: no element renders focused, and keys go past the tree straight to the app's bindings until
    * `Tab`, a mouse press or [[focusToKey]] puts focus back.
    */
  def clearFocus(): Unit = anchor = FocusAnchor.Cleared

  /** Focus and autofocus history as each covering layer found them; innermost layer first. */
  private var covered = List.empty[CoveredFocus]

  /** Every layer transition retires pointer ownership, even when both layers declare the same public key. */
  private[dsl] var layerRevision: Long = 0L

  /** Called when a layer goes over the current tree — a modal or full screen is pushed, the command palette opens.
    *
    * Remembers where focus was and anchors it at the top of the tab order, so the incoming layer starts on its *first*
    * control. Without this the old index is merely clamped into the new layer's range, which is why opening a
    * three-field dialog while the app's fifth control was focused used to land the cursor on the dialog's last field.
    * Autofocus starts fresh too: equal keys and indices on distinct layers are distinct requests.
    */
  def pushLayer(): Unit =
    layerRevision += 1
    covered = CoveredFocus(anchor, lastAutofocus) :: covered
    anchor = FocusAnchor(0, scala.None)
    lastAutofocus = None

  /** Called when that layer goes away. Puts focus back where the layer found it, including autofocus history so an
    * unchanged request underneath does not steal the restored focus. A genuinely changed request still runs normally.
    *
    * `reconcile` still runs afterwards, so a tree that changed shape underneath the layer cannot restore an index that
    * is now out of range: the restored key re-anchors when it is still there, and the index is clamped when it is not.
    * Popping more layers than were pushed anchors at the top rather than failing — the two calls are driven by a depth
    * comparison and are balanced by construction, and guessing at the tab order is a better failure than an exception
    * in the render pass.
    */
  def popLayer(): Unit =
    layerRevision += 1
    covered match
      case frame :: rest =>
        anchor = frame.anchor
        lastAutofocus = frame.autofocus
        covered = rest
      case Nil           =>
        anchor = FocusAnchor(0, scala.None)
        lastAutofocus = None

  private def scopeOf(index: Int): FocusScope = scopes.lift(index).getOrElse(FocusScope.Unscoped)

  private def membersOf(group: Int): Vector[Int] =
    (0 until focusableCount).filter(scopeOf(_).group.contains(group)).toVector

  /** The tab stops from where focus stands: every ungrouped focusable, one member per focus group (the focused one,
    * else the one the group was last left on, else its first), and — while focus is inside a `.trapFocus` subtree —
    * only those inside the innermost such subtree.
    */
  private def tabStops: Vector[Int] =
    val current = scopeOf(focusedIndex)
    val trapped = Option.when(focusedIndex >= 0)(current.traps.headOption).flatten
    (0 until focusableCount).filter { index =>
      val scope = scopeOf(index)
      eligibleIndex(index) && trapped.forall(scope.traps.contains) && scope.group.forall { group =>
        val members = membersOf(group).filter(eligibleIndex)
        val entry   =
          if members.contains(focusedIndex) then focusedIndex
          else groupEntry.get(group).filter(members.contains).getOrElse(members.head)
        index == entry
      }
    }.toVector

  /** Steps through [[tabStops]] from the focused index, wrapping; `false` when there is nowhere else to go. */
  private def stepStops(forward: Boolean): Boolean =
    val stops = tabStops
    if stops.isEmpty then false
    else if focusedIndex < 0 then
      focusTo(if forward then stops.head else stops.last)
      true
    else
      val next =
        if forward then stops.find(_ > focusedIndex).getOrElse(stops.head)
        else stops.findLast(_ < focusedIndex).getOrElse(stops.last)
      if next == focusedIndex then false
      else
        focusTo(next)
        true

  /** An arrow inside a focus group: the next (`forward`) or previous member, wrapping. `false` when focus is in no
    * group or the group has a single member, so the arrow keeps bubbling.
    */
  def moveInGroup(forward: Boolean): Boolean =
    scopeOf(focusedIndex).group.map(group => membersOf(group).filter(slidingMemberEligible)).filter(_.size > 1) match
      case Some(members) =>
        val at = members.indexOf(focusedIndex)
        if at < 0 then false
        else
          focusTo(members((at + (if forward then 1 else members.size - 1)) % members.size))
          true
      case None          => false

  /** Spatial navigation: the nearest focusable painted in `direction` from the focused one, by the hit areas the last
    * frame recorded — see [[SpatialNavigation]]. Stays inside a `.trapFocus` subtree; `false` when nothing lies that
    * way or the focused element was not painted.
    */
  def focusInDirection(direction: SpatialDirection): Boolean =
    val trapped = scopeOf(focusedIndex).traps.headOption
    areaOf(focusedIndex) match
      case None       => false
      case Some(from) =>
        val candidates = (0 until focusableCount)
          .filter(index => index != focusedIndex && trapped.forall(scopeOf(index).traps.contains))
          .flatMap(index => areaOf(index).map(index -> _))
        SpatialNavigation.nearest(from, candidates, direction) match
          case Some(index) =>
            focusTo(index)
            true
          case None        => false

  /** `Tab`. From the no-focus state this lands on the *first* focusable rather than the second one. A focus group
    * counts once, and a `.trapFocus` subtree holding focus keeps it — see [[tabStops]].
    */
  def focusNext(): Boolean =
    stepStops(forward = true)

  /** `Shift+Tab`. From the no-focus state this lands on the *last* focusable — stepping backwards out of "nothing"
    * arrives at the end of the tab order, the same way it wraps from the first element.
    */
  def focusPrevious(): Boolean =
    stepStops(forward = false)

  /** Moves focus to `index` deliberately (Tab, a click), forgetting the remembered [[focusedKey]].
    *
    * The key exists so focus can *follow* an element whose position changed between renders. Keeping the old key here
    * would instead pull focus straight back to where it was on the next render, which is what an explicit move is
    * asking not to happen; the render pass re-derives the key from the new index.
    */
  def focusTo(index: Int): Unit =
    // clamped here as well as in `reconcile`, so the class holds its own invariant no matter which caller moves focus:
    // an index outside the range would render a frame with nothing focused at all
    anchor = FocusAnchor(clampedIndex(index), scala.None)

  /** The input target the pointer last rested over, as of the last mouse event — what the next focus pass marks
    * `hovered`. A target painted by a node with a `.key` is remembered by that key ([[hoveredKey]]), so the mark
    * follows the node when the tree reshapes before the next frame; an unkeyed one by this frame's numbering, stable as
    * long as the tree's shape is — the same bargain an unkeyed focus index makes.
    */
  var hoveredTarget: Option[InputTarget] = None

  /** The `.key` of the node behind [[hoveredTarget]], when it has one. */
  var hoveredKey: Option[String] = None

  /** The input target a button went down on, until it comes back up — what the next focus pass marks `pressed`, and
    * where pointer capture keeps delivering the drag. Remembered by key like [[hoveredTarget]].
    */
  var pressedTarget: Option[InputTarget] = None

  /** The `.key` of the node behind [[pressedTarget]], when it has one. */
  var pressedKey: Option[String] = None

  /** Whether the node with `key` painted as `target` this frame is the one remembered as `remembered` /
    * `rememberedKey`: by key when the remembered one had a key, by numbering otherwise.
    */
  def isSame(
      remembered: Option[InputTarget],
      rememberedKey: Option[String],
      target: Option[InputTarget],
      key: Option[String],
  ): Boolean =
    rememberedKey match
      case Some(name) => key.contains(name)
      case None       => remembered.isDefined && remembered == target

  /** The visible, clipped screen rect focusable `index` rendered into — for hit eligibility and spatial navigation. */
  def areaOf(index: Int): Option[Rect] = bounds.targetBounds(InputTarget.Focus(index)).map(_.hitArea)

  /** The visible screen rect the pointer-only target `id` rendered into. */
  def pointerAreaOf(id: Int): Option[Rect] = bounds.targetBounds(InputTarget.Pointer(id)).map(_.hitArea)

  /** The focus index of the target painted last at `pos`, if it has one. Never looks through a pointer-only target. */
  def hitTest(pos: Position): Option[Int] = mouseHit(pos).flatMap(_.target.focusIndex)

  /** One resolution shared by mouse routing and click-to-focus. */
  def mouseHit(pos: Position, wheel: Boolean = false): Option[MouseHit] = bounds.targetAt(pos, wheel)
