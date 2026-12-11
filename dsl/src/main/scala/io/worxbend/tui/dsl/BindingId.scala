package io.worxbend.tui.dsl

/** A binding's stable name, which a user keymap rebinds it by (see [[Keymap]]).
  *
  * Unless a binding names one with `withId`, its id is its description slugged — lower case, every run of anything but
  * letters and digits turned into one `-` — so `binding("ctrl+s", "save")` is `save` and `"go to top"` is `go-to-top`.
  */
final case class BindingId(value: String):
  override def toString: String = value

object BindingId:

  /** The default id for a description: see [[BindingId]]. */
  def from(description: String): BindingId =
    BindingId(
      description
        .toLowerCase(java.util.Locale.ROOT)
        .replaceAll("[^\\p{L}\\p{N}]+", "-")
        .stripPrefix("-")
        .stripSuffix("-")
    )
