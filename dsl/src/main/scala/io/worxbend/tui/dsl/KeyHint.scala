package io.worxbend.tui.dsl

/** One row of key help: the keys as the user types them — `"ctrl+s"`, or the rest of a sequence after a typed prefix —
  * and what they do. Rows of the which-key popup and the help overlay.
  */
final case class KeyHint(keys: String, description: String)

/** One block of the help overlay: the hints of the bindings that belong to `mode`, or of the mode-less ones when `mode`
  * is `None`. See [[KeyBindings.helpSections]].
  */
final case class HelpSection(mode: Option[ModeId], hints: Seq[KeyHint])
