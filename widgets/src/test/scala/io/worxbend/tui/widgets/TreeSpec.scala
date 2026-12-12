package io.worxbend.tui.widgets

import io.worxbend.tui.testsupport.BufferAssertions.{rendered, trimmedLines}

import org.scalatest.funsuite.AnyFunSuite

final class TreeSpec extends AnyFunSuite:

  private val nodes = Seq(
    TreeNode("src", Seq(TreeNode("main.scala"), TreeNode("util", Seq(TreeNode("io.scala"))))),
    TreeNode("README.md"),
  )

  private val tree = Tree(nodes)

  test("collapsed branches show only their roots"):
    val buffer = rendered(tree, TreeState(), 20, 5)
    assert(trimmedLines(buffer).take(2) == Seq("▸ src", "  README.md"))

  test("expanding a branch reveals children with indentation"):
    val state  = TreeState()
    state.expanded += Seq(0)
    val buffer = rendered(tree, state, 20, 5)
    assert(trimmedLines(buffer).take(4) == Seq("▾ src", "    main.scala", "  ▸ util", "  README.md"))

  test("selection navigates visible nodes in order"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.selectNext(nodes)
    assert(state.selected.contains(Seq(0)))
    state.selectNext(nodes)
    assert(state.selected.contains(Seq(0, 0)))
    state.selectNext(nodes)
    assert(state.selected.contains(Seq(0, 1)))
    state.selectPrevious(nodes)
    assert(state.selected.contains(Seq(0, 0)))

  test("toggle expands and collapses the selected branch"):
    val state = TreeState()
    state.selectNext(nodes)
    state.toggle(nodes)
    assert(state.expanded.contains(Seq(0)))
    state.toggle(nodes)
    assert(!state.expanded.contains(Seq(0)))

  test("toggle on a leaf is a no-op"):
    val state = TreeState()
    state.selected = Some(Seq(1))
    state.toggle(nodes)
    assert(state.expanded.isEmpty)

  test("the selected row is highlighted"):
    val state  = TreeState()
    state.selected = Some(Seq(1))
    val buffer = rendered(tree, state, 20, 5)
    assert(buffer.get(0, 1).style.modifiers.hasAny(io.worxbend.tui.core.Modifiers.Reverse))

  test("selection below the viewport scrolls the tree"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.expanded += Seq(0, 1)
    state.selected = Some(Seq(1)) // last visible path
    val buffer = rendered(tree, state, 20, 2)
    assert(trimmedLines(buffer) == Seq("      io.scala", "  README.md"))

  test("selectFirst and selectLast are no-ops on an empty tree"):
    val state = TreeState()
    state.selectFirst(Seq.empty)
    state.selectLast(Seq.empty)
    assert(state.selected.isEmpty)

  test("selectFirst selects the first visible row"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.selectLast(nodes)
    state.selectFirst(nodes)
    assert(state.selected == Some(Seq(0)))

  test("selectLast selects the last visible row of an expanded tree"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.selectLast(nodes)
    assert(state.selected == Some(Seq(1)))

  test("selectBy past the end clamps to the last visible row"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.selectFirst(nodes)
    state.selectBy(nodes, 100)
    assert(state.selected == Some(Seq(1)))

  test("selectBy with a negative delta clamps to the first visible row"):
    val state = TreeState()
    state.expanded += Seq(0)
    state.selectLast(nodes)
    state.selectBy(nodes, -100)
    assert(state.selected == Some(Seq(0)))

  test("steady rendering leaves TreeState.version unchanged on both populated and empty trees"):
    val state   = TreeState()
    val _       = rendered(Tree(nodes), state, 20, 4)
    val settled = state.version
    val _       = rendered(Tree(nodes), state, 20, 4)
    assert(state.version == settled)

    val emptyState = TreeState()
    val emptyVer   = emptyState.version
    val _          = rendered(Tree(Seq.empty), emptyState, 20, 4)
    assert(emptyState.version == emptyVer)
