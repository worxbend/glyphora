package io.worxbend.tui.macros

import org.scalatest.funsuite.AnyFunSuite

/** Security hardening regressions for `tui-macros`: bounded recursion depth in `Codec.decode`. */
final class MacrosSecuritySpec extends AnyFunSuite:

  enum Nested:
    case Leaf
    case Wrap(inner: Nested)

  test("Codec.decode rejects deeply nested recursive inputs with Left instead of StackOverflowError"):
    given Codec[Nested] = deriveCodec[Nested]
    val hostile         = "@1;" + ("4:Wrap" * 1000) + "4:Leaf"
    val decoded         = summon[Codec[Nested]].decode(hostile)
    assert(decoded.isLeft)
    assert(decoded.left.exists(_.contains("nesting depth")))
