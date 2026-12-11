package io.worxbend.tui.dsl

/** Which focus scopes one focusable sits in: the innermost [[FocusGroupElement]] around it, and every `.trapFocus`
  * subtree around it, innermost first. Ids are pre-order positions in the tree, so they are stable while the tree's
  * shape is — the same bargain an unkeyed focus index makes.
  */
private[dsl] final case class FocusScope(group: Option[Int], traps: List[Int])

private[dsl] object FocusScope:

  val Unscoped: FocusScope = FocusScope(None, Nil)
