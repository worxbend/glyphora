package io.worxbend.tui.dsl

import io.worxbend.tui.core.KeyEvent

/** What one key did to a [[KeyBindings]] dispatch: fired a binding, extended a pending prefix (the keys pressed so far,
  * which some binding's sequence continues), or matched nothing at all.
  */
enum KeyMatch:
  case Fired
  case Pending(prefix: Vector[KeyEvent])
  case NoMatch

/** The application's declared keys (bubbles' `key`+`help` pattern): one declaration drives dispatch, the status-bar
  * hints, and the help overlay. `TuiApp` consults these for events no element consumed.
  *
  * Bindings may be key sequences, and may belong to [[Mode]]s (see [[KeyBindings.modes]]). Construction rejects a
  * sequence that is a strict prefix of another binding live in the same mode — `"g"` next to `"g g"` — because the
  * shorter one could only ever fire by timing out the longer one, which is a guess rather than a binding.
  *
  * A value: `TuiApp` hands the chrome a copy tagged with the current mode and the pending prefix ([[mode]],
  * [[pending]]) so `statusBar(activeBindings)` can show both. Build it on any thread; `handle`/`dispatch` run the bound
  * actions on the calling thread, which for `TuiApp` is the render thread.
  */
final class KeyBindings private (
    val bindings: Seq[KeyBinding],
    val modes: Seq[ModeId],
    private val currentMode: Option[ModeId],
    val pending: Option[KeySequence],
):

  /** The mode dispatch reads: the one `TuiApp` tagged this value with when it is one of [[modes]], else the first
    * declared mode; `None` when no modes are declared.
    */
  def mode: Option[ModeId] = currentMode.filter(modes.contains).orElse(modes.headOption)

  /** The bindings live in [[mode]]: every mode-less binding plus the current mode's own. */
  def active: Seq[KeyBinding] = bindings.filter(bound => bound.mode.isEmpty || bound.mode == mode)

  /** Runs the first live binding one of whose single-key triggers is `event`; `true` if one fired. A key that only
    * starts a sequence does not fire here — sequences need the pending state `TuiApp` keeps (see [[dispatch]]).
    */
  def handle(event: KeyEvent): Boolean = dispatch(Vector.empty, event) == KeyMatch.Fired

  /** One step of sequence dispatch: `prefix` is what has been pressed so far, `event` the key just pressed.
    *
    * A sequence matched exactly fires (the first live binding in declaration order); otherwise, when some live sequence
    * continues past `prefix :+ event`, the answer is the longer prefix to wait on; otherwise nothing matched.
    */
  def dispatch(prefix: Vector[KeyEvent], event: KeyEvent): KeyMatch =
    val typed = prefix :+ event
    val live  = active
    live.find(_.triggers.exists(_.keys == typed)) match
      case Some(bound) =>
        bound.action()
        KeyMatch.Fired
      case None        =>
        if live.exists(_.triggers.exists(_.keys.startsWith(typed))) then KeyMatch.Pending(typed)
        else KeyMatch.NoMatch

  /** What may follow `prefix`: for each live binding a sequence of which continues it, the rest of that sequence
    * spelled out and the binding's description — the rows of the which-key popup, in declaration order.
    */
  def continuations(prefix: Vector[KeyEvent]): Seq[KeyHint] =
    for
      bound   <- active
      trigger <- bound.triggers.find(t => t.keys.sizeIs > prefix.size && t.keys.startsWith(prefix))
    yield KeyHint(trigger.keys.drop(prefix.size).map(KeySequence.show).mkString(" "), bound.description)

  /** `(label, description)` pairs for the status bar, in declaration order — one per live binding, whatever its trigger
    * count, so a command with several keys is advertised under the one its author chose. A binding a keymap set to
    * `none` is left out.
    */
  def hints: Seq[(String, String)] =
    active.filter(isHinted).map(bound => (bound.label, bound.description))

  /** Every hinted binding grouped for the help overlay: the mode-less ones first under no heading, then each mode's
    * under its id. Without modes this is one untitled section holding exactly [[hints]].
    */
  def helpSections: Seq[HelpSection] =
    def rows(of: Seq[KeyBinding]) = of.filter(isHinted).map(bound => KeyHint(bound.label, bound.description))
    val global                    = rows(bindings.filter(_.mode.isEmpty))
    val modal                     = modes.map(id => HelpSection(Some(id), rows(bindings.filter(_.mode.contains(id)))))
    (if global.nonEmpty || modes.isEmpty then Seq(HelpSection(None, global)) else Seq.empty) ++ modal

  /** Whether `bound` belongs in hints and help rows: it asks to be shown and was not unbound by a keymap. A binding a
    * keymap set to `none` holds only empty sequences; it stays in [[bindings]] for the palette and `Keymap.markdown`,
    * but advertising it under the key name `none` would promise a key that does nothing. A command declared with no
    * triggers at all is a palette command its author chose to advertise, and keeps its hint.
    */
  private def isHinted(bound: KeyBinding): Boolean =
    bound.showInHints && (bound.triggers.isEmpty || bound.triggers.exists(_.keys.nonEmpty))

  /** These bindings followed by `other`'s, checked for prefix collisions across their combined modes. */
  def ++(other: KeyBindings): KeyBindings = KeyBindings.checked(concat(other))

  /** Screen-over-app composition deliberately permits a screen's single key to shadow an app sequence. */
  private[dsl] def concat(other: KeyBindings): KeyBindings =
    new KeyBindings(
      bindings ++ other.bindings,
      (modes ++ other.modes).distinct,
      currentMode.orElse(other.currentMode),
      pending.orElse(other.pending),
    )

  /** Replaces the triggers of every binding whose [[KeyBinding.id]] is in `keymap` with that one sequence, which also
    * becomes its label, so hints and the help overlay show the user's key. Ids nothing declares are ignored; the result
    * is re-checked for collisions. A `<leader>` in a new sequence is resolved against the [[KeyLeader]] in scope.
    */
  def rebind(keymap: Map[BindingId, KeySequence])(using leader: KeyLeader): KeyBindings =
    rebindEither(keymap).fold(error => throw IllegalArgumentException(error.message), identity)

  /** Rebinds user-supplied keys without throwing for a prefix collision. */
  def rebindEither(keymap: Map[BindingId, KeySequence])(using leader: KeyLeader): Either[RebindError, KeyBindings] =
    val rebound = bindings.map(bound =>
      keymap
        .get(bound.id)
        .fold(bound)(sequence => bound.copy(triggers = Seq(sequence.withLeader(leader.key)), label = sequence.spelling))
    )
    KeyBindings
      .collision(rebound, keymap)
      .toLeft(())
      .flatMap(_ => KeyBindings.validate(new KeyBindings(rebound, modes, currentMode, pending)))

  /** The bindings with `keep` true, everything else about this value unchanged. */
  private[dsl] def filter(keep: KeyBinding => Boolean): KeyBindings =
    new KeyBindings(bindings.filter(keep), modes, currentMode, pending)

  /** This value as `TuiApp` hands it to the chrome: tagged with the mode it is in and the prefix pressed so far. */
  private[dsl] def snapshot(mode: ModeId, pending: Option[KeySequence]): KeyBindings =
    new KeyBindings(bindings, modes, Some(mode), pending)

object KeyBindings:

  val empty: KeyBindings = new KeyBindings(Seq.empty, Seq.empty, None, None)

  /** Mode-less bindings, live whatever mode the app is in. Throws on a prefix collision (see [[KeyBindings]]).
    *
    * Every `<leader>` step is resolved here, against the [[KeyLeader]] in scope — the space bar unless the caller has a
    * `given KeyLeader` of its own — so a collision the leader creates is caught at construction too.
    */
  def apply(declared: KeyBinding*)(using leader: KeyLeader): KeyBindings =
    checked(new KeyBindings(declared.map(resolved(leader)), Seq.empty, None, None))

  /** Bindings grouped into modes — `KeyBindings.modes(Mode("normal", …), Mode("insert", …))`. The first mode is the one
    * an app starts in; a binding is live only while `AppServices.keyMode` holds its mode. Combine with mode-less
    * bindings through `++`.
    */
  def modes(declared: Mode*)(using leader: KeyLeader): KeyBindings =
    require(declared.map(_.id).distinct.sizeIs == declared.size, "two modes share one name")
    val tagged =
      declared.flatMap(mode => mode.bindings.map(bound => resolved(leader)(bound.copy(mode = Some(mode.id)))))
    checked(new KeyBindings(tagged, declared.map(_.id), None, None))

  private def resolved(leader: KeyLeader)(bound: KeyBinding): KeyBinding =
    bound.copy(triggers = bound.triggers.map(_.withLeader(leader.key)))

  /** `bindings`, or an `IllegalArgumentException` naming the first two bindings live in the same mode one of whose
    * sequences is a strict prefix of the other's.
    */
  private def checked(bindings: KeyBindings): KeyBindings =
    validate(bindings).fold(error => throw IllegalArgumentException(error.message), identity)

  /** The first binding `keymap` moved onto a sequence that a binding with another id in the same scope also holds.
    * Dispatch fires the first match, so such a pair would silently leave one action unreachable. Checked only on a
    * rebind: two bindings sharing an id move together and so never collide with each other.
    */
  private def collision(rebound: Seq[KeyBinding], keymap: Map[BindingId, KeySequence]): Option[RebindError] =
    val collisions = for
      moved    <- rebound.iterator
      if keymap.contains(moved.id)
      other    <- rebound.iterator
      if other.id != moved.id && sharesScope(moved, other)
      sequence <- moved.triggers.iterator
      if sequence.keys.nonEmpty && other.triggers.exists(_.keys == sequence.keys)
    yield RebindError(
      Seq(moved.id, other.id),
      s"key binding collision: \"${sequence.spelling}\" is bound to both ${moved.description} and ${other.description}",
    )
    collisions.nextOption()

  /** Whether `a` and `b` can be live at once: either is mode-less, or both belong to the same mode. */
  private def sharesScope(a: KeyBinding, b: KeyBinding): Boolean =
    a.mode.isEmpty || b.mode.isEmpty || a.mode == b.mode

  private def validate(bindings: KeyBindings): Either[RebindError, KeyBindings] =
    val scopes   = if bindings.modes.isEmpty then Seq(None) else bindings.modes.map(Some(_))
    val problems = for
      scope <- scopes.iterator
      live = bindings.bindings.filter(bound => bound.mode.isEmpty || bound.mode == scope)
      short    <- live.iterator
      shortSeq <- short.triggers.iterator
      long     <- live.iterator
      longSeq  <- long.triggers.iterator
      a = shortSeq.keys
      b = longSeq.keys
      if a.nonEmpty && b.sizeIs > a.size && b.startsWith(a)
    yield
      val where = scope.fold("")(mode => s" in mode '$mode'")
      RebindError(
        Seq(short.id, long.id),
        s"key binding collision$where: \"${shortSeq.spelling}\" (${short.description}) is a prefix of " +
          s"\"${longSeq.spelling}\" (${long.description}); a key that starts a sequence cannot also be a binding",
      )
    val reserved = bindings.bindings.find(_.id.value.startsWith("framework.")).map { bound =>
      RebindError(Seq(bound.id), s"application binding '${bound.id}' uses the reserved framework. id namespace")
    }
    reserved.orElse(problems.nextOption()).toLeft(bindings)
