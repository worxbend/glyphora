package io.worxbend.tui.dsl

import io.worxbend.tui.core.{KeyCode, KeyEvent, KeyModifiers}

import scala.util.DynamicVariable

/** The keys `TuiApp` reserves for itself once nothing else claimed an event, and the PageUp/PageDown step of every
  * scrollable — each key under a [[BindingId]], so a user keymap moves them the way it moves an app's own bindings.
  *
  * A framework key fires when the pressed key is the same key holding at least the declared modifiers, so the default
  * `ctrl+p` also answers to Ctrl+Alt+P, as it always has. The keys `TuiApp` handles itself — focus traversal, the
  * command palette, quit, close-modal, the inspector and copy-selection — may be sequences (`ctrl+x ctrl+c`): they take
  * part in the same pending-prefix dispatch as the app's bindings, after them, so an app binding that shares a prefix
  * wins. `menu-bar`, `window-move` and `window-resize` are read by an element while it handles one key, so each stays a
  * single key. [[KeySequence.unbound]] takes a key away (see [[unbind]]). Rebinding `quit` moves the `Ctrl+C` *key
  * event*; a terminal that delivers Ctrl+C as SIGINT still quits through `onInterrupt`.
  *
  * An immutable value; `TuiApp.frameworkKeys` is read on the render thread for every key that reaches this stage.
  */
final case class FrameworkKeys(
    focusNext: KeySequence = KeySequence.of(KeyEvent.of(KeyCode.Tab)),
    focusPrevious: KeySequence = KeySequence.of(KeyEvent(KeyCode.Tab, KeyModifiers.Shift)),
    commandPalette: KeySequence = KeySequence.of(KeyEvent(KeyCode.Char('p'), KeyModifiers.Ctrl)),
    quit: KeySequence = KeySequence.of(KeyEvent(KeyCode.Char('c'), KeyModifiers.Ctrl)),
    closeModal: KeySequence = KeySequence.of(KeyEvent.of(KeyCode.Escape)),
    pageStep: Int = 10,
    menuBar: KeySequence = KeySequence.of(KeyEvent.of(KeyCode.F(10))),
    windowMove: KeySequence = KeySequence.of(KeyEvent(KeyCode.Char('m'), KeyModifiers.Alt)),
    windowResize: KeySequence = KeySequence.of(KeyEvent(KeyCode.Char('r'), KeyModifiers.Alt)),
    inspector: KeySequence = KeySequence.of(KeyEvent.of(KeyCode.F(12))),
    copySelection: KeySequence = KeySequence.of(KeyEvent(KeyCode.Char('c'), KeyModifiers.Ctrl | KeyModifiers.Shift)),
):
  require(pageStep > 0, s"pageStep must be positive, was $pageStep")
  FrameworkKeys.slots.foreach { slot =>
    val problem = FrameworkKeys.singleKeyError(slot.id, slot.read(this))
    require(problem.isEmpty, problem.mkString)
  }

  /** Each framework key with its id and a description, in the order the framework tries them. The descriptions come
    * from the [[Messages]] table in force on the calling thread, so a translated app documents its keys in its own
    * language.
    */
  def entries: Seq[KeymapEntry] =
    val labels                          = Messages.active
    def describe(id: BindingId): String = labels.frameworkKeyDescription(id)
    FrameworkKeys.slots.map(slot => KeymapEntry(slot.id, slot.read(this), describe(slot.id)))

  /** These keys with every id in `keymap` moved to its sequence; ids that name no framework key are ignored, so one
    * keymap can serve both this and `KeyBindings.rebind`. Throws `IllegalArgumentException` for a multi-key sequence
    * given to `menu-bar`, `window-move` or `window-resize`.
    */
  def rebind(keymap: Map[BindingId, KeySequence])(using leader: KeyLeader): FrameworkKeys =
    rebindEither(keymap).fold(error => throw IllegalArgumentException(error.message), identity)

  /** Rebinds user-supplied keys without throwing for a sequence on a single-key framework action. */
  def rebindEither(keymap: Map[BindingId, KeySequence])(using leader: KeyLeader): Either[RebindError, FrameworkKeys] =
    val problem = keymap.iterator
      .flatMap { (id, sequence) =>
        FrameworkKeys.singleKeyError(id, sequence).map(message => RebindError(Seq(id), message))
      }
      .nextOption()
    problem.toLeft(()).map(_ => rebound(keymap))

  private def rebound(keymap: Map[BindingId, KeySequence])(using leader: KeyLeader): FrameworkKeys =
    FrameworkKeys.slots.foldLeft(this) { (keys, slot) =>
      keymap.get(slot.id).fold(keys)(sequence => slot.write(keys, sequence.withLeader(leader.key)))
    }

  /** These keys with each of `ids` bound to nothing ([[KeySequence.unbound]]): the action it named no longer fires —
    * `FrameworkKeys.default.unbind(FrameworkKeys.Inspector)` turns the F12 overlay off.
    */
  def unbind(ids: BindingId*): FrameworkKeys = rebind(ids.map(_ -> KeySequence.unbound).toMap)

  /** Whether `event`, pressed with no prefix pending, fires `key`: `key` is a single key and `event` is that key held
    * with at least its modifiers. A sequence never fires on one key; it goes through [[completes]].
    */
  def fires(key: KeySequence, event: KeyEvent): Boolean =
    key.keys match
      case Vector(single) => FrameworkKeys.matches(single, event)
      case _              => false

  /** Whether the keys typed so far, `typed`, are the whole of `key` — each step matched as [[fires]] matches one. */
  def completes(key: KeySequence, typed: Vector[KeyEvent]): Boolean =
    key.keys.sizeIs == typed.size && key.keys.nonEmpty && key.keys.lazyZip(typed).forall(FrameworkKeys.matches)

  /** Whether `typed` is a proper prefix of one of the framework's sequences — the dispatch keeps waiting for the rest.
    */
  def continues(typed: Vector[KeyEvent]): Boolean =
    FrameworkKeys.slots.filterNot(_.isSingleKey).map(_.read(this)).exists { key =>
      key.keys.sizeIs > typed.size && key.keys.lazyZip(typed).forall(FrameworkKeys.matches)
    }

object FrameworkKeys:

  val FocusNext: BindingId      = BindingId("framework.focus-next")
  val FocusPrevious: BindingId  = BindingId("framework.focus-previous")
  val CommandPalette: BindingId = BindingId("framework.command-palette")
  val Quit: BindingId           = BindingId("framework.quit")
  val CloseModal: BindingId     = BindingId("framework.close-modal")
  val MenuBar: BindingId        = BindingId("framework.menu-bar")
  val WindowMove: BindingId     = BindingId("framework.window-move")
  val WindowResize: BindingId   = BindingId("framework.window-resize")
  val CopySelection: BindingId  = BindingId("framework.copy-selection")

  /** F12 by default: cycles the inspector overlay — node card, card plus element tree, off. */
  val Inspector: BindingId = BindingId("framework.inspector")

  /** One framework key's id, field accessors and whether an element reads it while handling one key (so it must stay a
    * single key). The one table every per-key operation derives from, so adding a key is one line here plus the field.
    */
  private[dsl] final case class Slot(
      id: BindingId,
      read: FrameworkKeys => KeySequence,
      write: (FrameworkKeys, KeySequence) => FrameworkKeys,
      isSingleKey: Boolean,
  )

  /** Every framework key, in the order [[FrameworkKeys.entries]] lists them and dispatch tries them. Defined before
    * [[default]], whose construction reads it.
    */
  private[dsl] val slots: Seq[Slot] = Seq(
    Slot(FocusPrevious, _.focusPrevious, (keys, key) => keys.copy(focusPrevious = key), isSingleKey = false),
    Slot(FocusNext, _.focusNext, (keys, key) => keys.copy(focusNext = key), isSingleKey = false),
    Slot(CommandPalette, _.commandPalette, (keys, key) => keys.copy(commandPalette = key), isSingleKey = false),
    Slot(Quit, _.quit, (keys, key) => keys.copy(quit = key), isSingleKey = false),
    Slot(CloseModal, _.closeModal, (keys, key) => keys.copy(closeModal = key), isSingleKey = false),
    Slot(MenuBar, _.menuBar, (keys, key) => keys.copy(menuBar = key), isSingleKey = true),
    Slot(WindowMove, _.windowMove, (keys, key) => keys.copy(windowMove = key), isSingleKey = true),
    Slot(WindowResize, _.windowResize, (keys, key) => keys.copy(windowResize = key), isSingleKey = true),
    Slot(Inspector, _.inspector, (keys, key) => keys.copy(inspector = key), isSingleKey = false),
    Slot(CopySelection, _.copySelection, (keys, key) => keys.copy(copySelection = key), isSingleKey = false),
  )

  private[dsl] def singleKeyError(id: BindingId, sequence: KeySequence): Option[String] =
    Option.when(slots.exists(slot => slot.id == id && slot.isSingleKey) && sequence.steps.sizeIs > 1)(
      s"framework key '$id' takes a single key, not \"${sequence.spelling}\""
    )

  private def matches(key: KeyEvent, event: KeyEvent): Boolean =
    event.code == key.code && event.modifiers.hasAll(key.modifiers)

  /** Tab, Shift+Tab, Ctrl+P, Ctrl+C, Esc, a page step of 10 and F12 for the inspector. */
  val default: FrameworkKeys = FrameworkKeys()

  /** The framework keys the key dispatch on this thread runs under — what a `menuBar` reads its `menu-bar` key, a
    * `window` its arrange keys and every scrollable its page step from. `TuiApp` binds it around each dispatch to its
    * own [[TuiApp.frameworkKeys]]; an embedding host that binds nothing gets [[default]].
    */
  private[dsl] val current: DynamicVariable[FrameworkKeys] = DynamicVariable(default)

/** One framework key as [[FrameworkKeys.entries]] lists it: the id a keymap rebinds it by, the key it is bound to now
  * and what it does.
  */
final case class KeymapEntry(id: BindingId, key: KeySequence, description: String)

/** User keymaps: a plain-text file of `id = spec` lines read into the `Map[BindingId, KeySequence]` that
  * `KeyBindings.rebind` and `FrameworkKeys.rebind` take, and a Markdown export of the keys an app ends up with.
  *
  * {{{
  * # ~/.config/myapp/keys
  * save      = ctrl+s
  * go-to-top = g g
  * quit      = ctrl+q
  * }}}
  */
object Keymap:

  /** Reads a keymap. Blank lines and lines whose first non-blank character is `#` are skipped; every other line is
    * `id = spec`, split at its first `=` with both sides trimmed, the spec in [[KeySequence.parse]]'s vocabulary. A `#`
    * that starts a word of the spec — at its start or after a space — ends the line as a comment, so `save = ctrl+s #
    * the usual one` binds `ctrl+s`; the `#` key itself is spelled `\#` there (`mark = \#`), while a `#` inside a step
    * (`ctrl+#`) is the key already. A line that is not of that shape, a spec that does not parse, or an id given twice
    * is a [[LineError]] naming the line.
    */
  def parse(text: String): Either[LineError, Map[BindingId, KeySequence]] =
    KeyValueLines.read(text, "id = keys").flatMap { lines =>
      lines.foldLeft[Either[LineError, Map[BindingId, KeySequence]]](Right(Map.empty)) { (acc, entry) =>
        acc.flatMap { parsed =>
          val line = entry.copy(value = withoutComment(entry.value))
          val id   = BindingId(line.key)
          if id.value.isEmpty || line.value.isEmpty then
            Left(LineError(line.number, s"expected 'id = keys', found '${line.key} = ${line.value}'"))
          else if parsed.contains(id) then Left(LineError(line.number, s"'$id' is bound twice"))
          else
            KeySequence
              .parse(line.value)
              .left
              .map(problem => LineError(line.number, problem))
              .flatMap(sequence =>
                FrameworkKeys
                  .singleKeyError(id, sequence)
                  .map(message => LineError(line.number, message))
                  .toLeft(parsed + (id -> sequence))
              )
        }
      }
    }

  /** Parses and validates a file against both sets of declarations, retaining line numbers for rebind errors. Nothing
    * is mutated; use the returned map with `rebindEither`, or retain the original bindings on failure.
    */
  def validate(text: String, bindings: KeyBindings, framework: FrameworkKeys)(using
      KeyLeader
  ): Either[LineError, Map[BindingId, KeySequence]] =
    parse(text).flatMap { keymap =>
      val valid = for
        _ <- bindings.rebindEither(keymap)
        _ <- framework.rebindEither(keymap)
      yield keymap
      valid.left.map { error =>
        val lines = KeyValueLines.read(text, "id = keys").toOption.toSeq.flatten
        val line  = lines.find(entry => error.ids.contains(BindingId(entry.key))).fold(1)(_.number)
        LineError(line, error.message)
      }
    }

  /** `spec` up to its first comment — a `#` at the start of a word — trimmed, with each `\#` read as the `#` key. */
  private def withoutComment(spec: String): String =
    val words = spec.split("\\s+").toVector.filter(_.nonEmpty).takeWhile(word => !word.startsWith("#"))
    words.map(_.replace("\\#", "#")).mkString(" ")

  /** The bindings as a Markdown table — key, action, id, and the mode when the bindings declare modes — for a help page
    * or a README. Shows the bindings as rebound, so it documents the keys the user actually has.
    */
  def markdown(bindings: KeyBindings): String = table(bindings, Seq.empty)

  /** [[markdown]] followed by the framework's own keys, listed under their ids. */
  def markdown(bindings: KeyBindings, framework: FrameworkKeys): String =
    table(bindings, framework.entries.map(entry => (None, entry.key.spelling, entry.description, entry.id)))

  private def table(bindings: KeyBindings, extra: Seq[(Option[ModeId], String, String, BindingId)]): String =
    val rows   = bindings.bindings.map(bound =>
      (bound.mode, bound.triggers.map(_.spelling).mkString(", "), bound.description, bound.id)
    ) ++ extra
    val modal  = bindings.modes.nonEmpty
    val header =
      if modal then Seq("| Mode | Key | Action | Id |", "|---|---|---|---|")
      else Seq("| Key | Action | Id |", "|---|---|---|")
    val lines  = rows.map { (mode, keys, description, id) =>
      val cells = Seq(code(keys), cell(description), code(id.value))
      (if modal then cell(mode.fold("any")(_.name)) +: cells else cells).mkString("| ", " | ", " |")
    }
    (header ++ lines).mkString("", "\n", "\n")

  private def cell(text: String): String = text.replace("|", "\\|")

  private def code(text: String): String = s"`${cell(text)}`"
