package io.worxbend.tui.dsl

import io.worxbend.tui.macros.{Pretty, PrettyEntry, PrettyField, PrettyShape}

import org.scalatest.funsuite.AnyFunSuite

/** A user type holding a [[Masked]] secret, top level so the compiler synthesises its mirror. */
final case class MaskedAccount(name: String, password: Masked)

/** The derived `Pretty` that `inspect` uses walks a product positionally; a `Masked` field must print as its mask. */
final class MaskedPrettySpec extends AnyFunSuite:

  private object Spelled extends PrettyShape[String]:
    def atom(text: String): String                                      = text
    def sequence(name: String, items: Seq[String]): String              = items.mkString(s"$name[", ",", "]")
    def map(name: String, entries: Seq[PrettyEntry[String]]): String    =
      entries.map(entry => s"${entry.key}=>${entry.value}").mkString(s"$name{", ",", "}")
    def product(name: String, fields: Seq[PrettyField[String]]): String =
      fields.map(field => s"${field.name}:${field.value}").mkString(s"$name(", ",", ")")

  test("a derived description of a case class holding a Masked shows the mask, never the plaintext"):
    val spelled = summon[Pretty[MaskedAccount]].describe(MaskedAccount("ada", Masked("hunter2", "*")), Spelled)
    assert(!spelled.contains("hunter2"), spelled)
    assert(spelled == """MaskedAccount(name:"ada",password:Masked(content:"*******",maskChar:"*"))""")
