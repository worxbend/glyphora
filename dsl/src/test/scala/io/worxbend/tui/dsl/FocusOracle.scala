package io.worxbend.tui.dsl

/** Independent reference walks for the tab-order facts production collects in one fused walk ([[FrameCollector]] behind
  * [[FrameAnalysis.of]]). Each restates the "skip inert or disabled subtrees, count focusables" rule on its own, which
  * is the point: `FramePassSpec` holds the fused walk to their answers, and focus specs use them as a plain statement
  * of what the tab order should be.
  */
private[dsl] object FocusOracle:

  /** The focus keys of every focusable in depth-first order (`None` for unkeyed ones) — the domain of
    * [[FocusTracker.focusedIndex]], and what lets focus follow an element across renders when the tree changes shape.
    */
  def focusKeys(element: Element): Vector[Option[String]] =
    def walk(node: Element, identity: FocusIdentity): Vector[Option[String]] =
      if node.props.inert || node.props.disabled then Vector.empty
      else
        val own   = if node.props.focusable then Vector(identity.identify(node).props.focusKey) else Vector.empty
        val below = identity.beneath(node)
        own ++ node.children.zipWithIndex.flatMap((child, index) => walk(child, below.child(index)))
    walk(element, FocusIdentity())

  /** The first focusable in the tab order that asked for focus with `.autofocus`, if any.
    *
    * "First" rather than "the one", because nothing stops a tree from carrying two — a screen with an autofocusing
    * search box pushed over a form with an autofocusing first field, say. Taking the first in depth-first order makes
    * that case decided rather than arbitrary. (A modal covers the layer below it through [[FocusPass.suppressFocus]],
    * which clears `focusable` on every node underneath, so a covered element's request is not in the tab order at all
    * and cannot win.)
    */
  def autofocusRequest(root: Element): Option[AutofocusRequest] =
    def search(node: Element, index: Int, identity: FocusIdentity): (Option[AutofocusRequest], Int) =
      if node.props.inert || node.props.disabled then (None, index)
      else
        val own   = Option.when(node.props.focusable && node.props.autofocus)(
          AutofocusRequest(index, identity.identify(node).props.focusKey)
        )
        val next  = if node.props.focusable then index + 1 else index
        val below = identity.beneath(node)
        node.children.zipWithIndex.foldLeft((own, next)) { case ((found, position), (child, childIndex)) =>
          val (childFound, after) = search(child, position, below.child(childIndex))
          (found.orElse(childFound), after)
        }
    search(root, 0, FocusIdentity())._1

  /** The scope of every focusable in tab order — aligned index for index with [[focusKeys]], which skips exactly the
    * same inert and disabled subtrees.
    */
  def scopes(root: Element): Vector[FocusScope] =
    var counter                                                       = 0
    def walk(element: Element, scope: FocusScope): Vector[FocusScope] =
      val id = counter
      counter += 1
      if element.props.inert || element.props.disabled then Vector.empty
      else
        val traps  = if element.props.trapFocus then id :: scope.traps else scope.traps
        val inside = element match
          case _: FocusGroupElement => FocusScope(Some(id), traps)
          case _                    => scope.copy(traps = traps)
        val own    = if element.props.focusable then Vector(inside) else Vector.empty
        own ++ element.children.flatMap(walk(_, inside))
    walk(root, FocusScope.Unscoped)
