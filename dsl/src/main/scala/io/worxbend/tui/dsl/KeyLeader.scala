package io.worxbend.tui.dsl

import io.worxbend.tui.core.KeyEvent

/** The key `<leader>` stands for when bindings are built: the space bar, unless a `given KeyLeader` says otherwise —
  * `given KeyLeader = KeyLeader(",")` inside the app object, before its `bindings`.
  */
final case class KeyLeader(key: KeyEvent)

object KeyLeader:

  /** A leader from a single key spec, which must parse. */
  def apply(spec: String): KeyLeader = KeyLeader(parseSpec(spec))

  /** The space bar, as in most modern modal editors; what `<leader>` means when no other leader is in scope. */
  given default: KeyLeader = KeyLeader(KeySequence.DefaultLeader)
