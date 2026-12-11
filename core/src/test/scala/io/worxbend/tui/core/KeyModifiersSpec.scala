package io.worxbend.tui.core

import org.scalatest.funsuite.AnyFunSuite

/** The bitset carried by every [[KeyEvent]] and [[MouseEvent]]. It is the sibling of [[Modifiers]] and is expected to
  * offer the same operations, which is what these cases pin.
  */
final class KeyModifiersSpec extends AnyFunSuite:

  test("without clears the requested modifier and keeps the rest"):
    val held = KeyModifiers.Ctrl | KeyModifiers.Shift | KeyModifiers.Alt
    val kept = held.without(KeyModifiers.Shift)
    assert(!kept.hasAny(KeyModifiers.Shift))
    assert(kept.hasAll(KeyModifiers.Ctrl | KeyModifiers.Alt))

  test("without a modifier that is not held changes nothing"):
    val held = KeyModifiers.Ctrl
    assert(held.without(KeyModifiers.Alt) == held)

  test("without every held modifier empties the set"):
    val held = KeyModifiers.Ctrl | KeyModifiers.Alt
    assert(held.without(KeyModifiers.Ctrl | KeyModifiers.Alt).isEmpty)

  test("& keeps only the modifiers held in both sets"):
    val both = (KeyModifiers.Ctrl | KeyModifiers.Alt) & (KeyModifiers.Alt | KeyModifiers.Shift)
    assert(both == KeyModifiers.Alt)

  test("All holds every defined modifier"):
    assert(KeyModifiers.All.hasAll(KeyModifiers.Shift | KeyModifiers.Ctrl | KeyModifiers.Alt))
    assert(KeyModifiers.All.show == "Shift|Ctrl|Alt")

  test("show reads None for an empty set"):
    assert(KeyModifiers.None.show == "None")

  test("show lists held modifiers in declaration order, not the order they were ORed"):
    assert((KeyModifiers.Ctrl | KeyModifiers.Shift).show == "Shift|Ctrl")

  test("names lists held modifiers in declaration order"):
    assert((KeyModifiers.Alt | KeyModifiers.Shift).names == Seq("Shift", "Alt"))

  test("names is empty when no modifier is held"):
    assert(KeyModifiers.None.names.isEmpty)

  test("hasAny with several flags is an any-of test"):
    assert(KeyModifiers.Ctrl.hasAny(KeyModifiers.Ctrl | KeyModifiers.Alt))

  test("hasAll with several flags is an every-of test"):
    assert(!KeyModifiers.Ctrl.hasAll(KeyModifiers.Ctrl | KeyModifiers.Alt))

  test("hasAll of the empty set holds vacuously"):
    assert(KeyModifiers.None.hasAll(KeyModifiers.None))
