package io.worxbend.tui.dsl

/** The name of one key mode — `normal`, `insert` — as declared by [[Mode]] and published by `AppServices.keyMode`. */
final case class ModeId(name: String):
  override def toString: String = name

object ModeId:

  /** What `AppServices.keyMode` holds in an app whose bindings declare no modes. */
  val Default: ModeId = ModeId("default")

/** A named set of bindings that are live only while `AppServices.keyMode` holds [[id]] — see `KeyBindings.modes`. */
final case class Mode(id: ModeId, bindings: Seq[KeyBinding])

object Mode:
  def apply(name: String, bindings: KeyBinding*): Mode = Mode(ModeId(name), bindings)
