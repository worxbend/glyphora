package io.worxbend.tui.dsl

/** A binding's stable name, which a user keymap rebinds it by (see [[Keymap]]).
  *
  * Unless a binding names one with `withId`, its id is its description slugged — lower case, every run of anything but
  * letters and digits turned into one `-` — so `binding("ctrl+s", "save")` is `save` and `"go to top"` is `go-to-top`.
  * A description with no letter or digit in it would slug to the empty id, which a keymap cannot name, so it is spelled
  * by code point instead: `"+"` is `u002b`, `"<-"` is `u003c-u002d`. A blank description is `unnamed`.
  */
final case class BindingId(value: String):
  override def toString: String = value

object BindingId:

  /** The default id for a description: see [[BindingId]]. */
  def from(description: String): BindingId =
    val slug = description
      .toLowerCase(java.util.Locale.ROOT)
      .replaceAll("[^\\p{L}\\p{N}]+", "-")
      .stripPrefix("-")
      .stripSuffix("-")
    BindingId(if slug.nonEmpty then slug else codePointSpelling(description.trim))

  private def codePointSpelling(symbols: String): String =
    if symbols.isEmpty then "unnamed" else symbols.codePoints.toArray.map(cp => f"u$cp%04x").mkString("-")
