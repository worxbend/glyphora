package io.worxbend.tui.dsl

import io.worxbend.tui.core.Versioned

/** What the focus pass and the version watch need from a resolved tree, collected by the very walk that resolved it.
  *
  * Each field is what one of the separate walks the frame used to make answers — the focus keys, the autofocus request
  * and the focus scopes, whose reference walks now live test-side in `FocusOracle`, and [[StateWatch.collect]] — and
  * `FramePassSpec` holds the fused walk to exactly their answers. `states` are the versioned states the tree paints,
  * each once, in pre-order; their versions are read after the paint, not here, because a render may itself adjust a
  * state.
  */
private[dsl] final case class FrameAnalysis(
    focusKeys: Vector[Option[String]],
    autofocus: Option[AutofocusRequest],
    scopes: Vector[FocusScope],
    states: Vector[Versioned],
)

private[dsl] object FrameAnalysis:

  /** The analysis of a tree that needs no resolving — one walk, collecting only. */
  def of(tree: Element): FrameAnalysis =
    val collector                                                                     = FrameCollector()
    def walk(node: Element, scope: Option[FocusScope], identity: FocusIdentity): Unit =
      val inside = collector.visit(identity.identify(node), scope)
      val below  = identity.beneath(node)
      node.children.zipWithIndex.foreach((child, index) => walk(child, inside, below.child(index)))
    walk(tree, Some(FocusScope.Unscoped), FocusIdentity())
    collector.result

/** A resolved tree with its [[FrameAnalysis]] — what [[ResponsivePass.resolveFrame]] hands the focus pass. */
private[dsl] final case class ResolvedFrame(tree: Element, analysis: FrameAnalysis)

/** The accumulators of one fused walk. A node is *visited* by the focus walks unless an inert or disabled ancestor cut
  * it off, which `visit` expresses by handing its children `None` for their scope — exactly where the separate walks
  * stopped descending. The version watch, unlike them, sees every node.
  */
private[dsl] final class FrameCollector:
  private val keys      = Vector.newBuilder[Option[String]]
  private var focusable = 0
  private var autofocus = Option.empty[AutofocusRequest]
  private val scopes    = Vector.newBuilder[FocusScope]
  private var nodeId    = 0
  private val seen      = java.util.IdentityHashMap[Versioned, java.lang.Boolean]()
  private val states    = Vector.newBuilder[Versioned]

  /** Collects `node`, reached under `scope` (`None` once a cut-off ancestor stopped the focus walks), and answers the
    * scope its children are reached under.
    */
  def visit(node: Element, scope: Option[FocusScope]): Option[FocusScope] =
    node.watchedStates.foreach { state =>
      if !seen.containsKey(state) then
        val _ = seen.put(state, java.lang.Boolean.TRUE)
        states += state
    }
    scope.flatMap { outer =>
      val props = node.props
      val id    = nodeId
      nodeId += 1
      if props.inert || props.disabled then None
      else
        val traps  = if props.trapFocus then id :: outer.traps else outer.traps
        val inside = node match
          case _: FocusGroupElement => FocusScope(Some(id), traps)
          case _                    => outer.copy(traps = traps)
        if props.focusable then
          if autofocus.isEmpty && props.autofocus then autofocus = Some(AutofocusRequest(focusable, props.focusKey))
          keys += props.focusKey
          scopes += inside
          focusable += 1
        Some(inside)
    }

  def result: FrameAnalysis = FrameAnalysis(keys.result(), autofocus, scopes.result(), states.result())
