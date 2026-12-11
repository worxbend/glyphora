package io.worxbend.tui.dsl

import io.worxbend.tui.core.KeyEvent

/** One declared application key: the key sequences that fire it, the short label shown in status-bar hints, a
  * description for the help overlay, and the action.
  *
  * `triggers` is a sequence because one command often answers to several keys — a vim-flavoured app wants `j` and
  * `down` to mean the same thing. Declaring the action twice would work for dispatch but would double it everywhere
  * else: two hints in the status bar, two rows in the help overlay, two identical entries in the command palette.
  * `label` is chosen rather than derived from `triggers`, so the app decides which of them the user is shown.
  *
  * Each trigger is a [[KeySequence]]; a single key is a one-step sequence. `explicitId` is the [[BindingId]] a keymap
  * rebinds this binding by when the default — the slugged description — will not do (see [[id]]). `mode` is the
  * [[Mode]] the binding belongs to, `None` for one that is live in every mode.
  */
final case class KeyBinding(
    triggers: Seq[KeySequence],
    label: String,
    description: String,
    action: () => Unit,
    showInHints: Boolean = true,
    explicitId: Option[BindingId] = None,
    mode: Option[ModeId] = None,
):

  /** The id a user keymap rebinds this binding by: `explicitId`, or the description slugged. */
  def id: BindingId = explicitId.getOrElse(BindingId.from(description))

  /** This binding under an id of its own choosing rather than its slugged description. */
  def withId(id: String): KeyBinding = copy(explicitId = Some(BindingId(id)))

  /** This binding still dispatched, offered in the palette and listed by `Keymap.markdown`, but left out of status-bar
    * hints and the help overlay — for a second key on an action whose first key is already advertised.
    */
  def unhinted: KeyBinding = copy(showInHints = false)

/** Declares one binding from a key spec string: `"q"`, `"ctrl+s"`, `"shift+tab"`, `"esc"`, `"f2"`, `"up"`, `"+"`, or a
  * sequence of them — `"g g"`, `"ctrl+k ctrl+s"`, `"<leader> f"` (see [[KeySequence.parse]]). A malformed spec is a
  * programmer error and throws at construction (bindings are static app declarations).
  *
  * Each step's vocabulary is [[io.worxbend.tui.core.KeyEvent.parse]]'s — the same one `Pilot.press` takes, so a test
  * presses the string the app declared.
  */
def binding(key: String, description: String)(action: => Unit): KeyBinding =
  val sequence = KeySequence.parseOrThrow(key)
  KeyBinding(Seq(sequence), sequence.spelling, description, () => action)

/** Declares one binding that several keys fire: `binding(Seq("down", "j"), "next")(…)` answers to both and still shows
  * one `down next` hint, because the first spec is the label.
  *
  * A `Seq` rather than a `String*` variadic on purpose: `binding("down", "j")(…)` would be indistinguishable from the
  * single-key `binding(key, description)` form above, and would silently read the description as a second key.
  */
def binding(keys: Seq[String], description: String)(action: => Unit): KeyBinding =
  require(keys.nonEmpty, "a binding needs at least one key spec")
  val sequences = keys.map(KeySequence.parseOrThrow)
  KeyBinding(sequences, sequences.head.spelling, description, () => action)

/** Declares one binding from an already-parsed key, for the compiler-checked `key"ctrl+s"` spelling:
  * `binding(key"ctrl+s", "ctrl+s", "save") { … }`.
  *
  * The `label` is separate here, where the string form derives it from the spec, because a [[KeyEvent]] does not carry
  * the text it was written as — and the label is what the status bar and the help overlay show, so guessing at a
  * spelling for it would put a key on screen under a name its author did not choose.
  *
  * @param trigger
  *   the key that fires the action, usually written `key"ctrl+s"`
  * @param label
  *   how the key is spelled to the user in hints and in the help overlay
  */
def binding(trigger: KeyEvent, label: String, description: String)(action: => Unit): KeyBinding =
  KeyBinding(Seq(KeySequence.of(trigger)), label, description, () => action)

/** Declares one binding that several already-parsed keys fire — the [[KeyEvent]] counterpart of
  * `binding(Seq("down", "j"), …)`, with the same one-hint-per-command behaviour.
  */
def binding(triggers: Seq[KeyEvent], label: String, description: String)(action: => Unit): KeyBinding =
  require(triggers.nonEmpty, "a binding needs at least one key")
  KeyBinding(triggers.map(KeySequence.of(_)), label, description, () => action)

/** Declares one binding from a compiler-checked sequence: `binding(keyseq"g g", "go to top") { … }`. The label is the
  * sequence's own spelling.
  */
def binding(trigger: KeySequence, description: String)(action: => Unit): KeyBinding =
  KeyBinding(Seq(trigger), trigger.spelling, description, () => action)

/** Parses one spec or throws — bindings are static declarations, so a bad spec is a programmer error that should fail
  * at startup rather than turn into a key that never fires.
  *
  * One owner for that rule: it backs both `binding("ctrl+s", …)` here and the element-level `.onKey("ctrl+s") { … }` in
  * [[Grammar]], so a typo fails the same way wherever a key is named as a string.
  */
private[dsl] def parseSpec(key: String): KeyEvent =
  KeyEvent.parse(key) match
    case Right(trigger) => trigger
    case Left(problem)  => throw IllegalArgumentException(s"bad key spec '$key': $problem")
