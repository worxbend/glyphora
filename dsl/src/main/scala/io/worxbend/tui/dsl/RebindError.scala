package io.worxbend.tui.dsl

/** A recoverable keymap collision or unsupported framework sequence, naming the affected binding ids. */
final case class RebindError(ids: Seq[BindingId], message: String):
  override def toString: String = message
