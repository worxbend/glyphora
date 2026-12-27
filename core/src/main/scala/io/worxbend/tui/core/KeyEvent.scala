package io.worxbend.tui.core

import java.util.Locale

/** A key press: which key, plus the modifier keys held.
  *
  * A standalone case class rather than an `Event` enum case so handler signatures like `KeyEvent => Boolean` can take
  * exactly the key payload without partially matching an `Event`.
  */
final case class KeyEvent(code: KeyCode, modifiers: KeyModifiers):

  /** The derived `toString` prints two integers — the code point behind [[KeyCode.Char]] and the raw bitset behind
    * [[KeyModifiers]] — so `KeyEvent(KeyCode.Char('q'), KeyModifiers.Ctrl)` reads as `KeyEvent(Char(113),2)`. Key
    * events are the payload of nearly every DSL assertion, so both are spelled out here instead.
    */
  override def toString: String = s"KeyEvent($codeText, ${modifiers.show})"

  /** The key itself, with a [[KeyCode.Char]]'s code point rendered as the character it stands for. An invalid code
    * point prints as its raw number: `toString` feeds logs and test failures, so it must not throw.
    */
  private def codeText: String = code match
    case KeyCode.Char(codePoint) if !Character.isValidCodePoint(codePoint) => s"Char(invalid $codePoint)"
    case KeyCode.Char(codePoint)                                           => s"Char(${Character.toString(codePoint)})"
    case other                                                             => other.toString

object KeyEvent:

  /** A bare printable character with no modifiers.
    *
    * `Char` is a UTF-16 code unit, so this constructor can only name keys in the Basic Multilingual Plane. Use
    * [[charAt]] for anything above it — an emoji, say — which a terminal delivers as one key event carrying one code
    * point.
    */
  def char(c: Char): KeyEvent = charAt(c.toInt)

  /** A bare printable character named by its Unicode **code point**, with no modifiers.
    *
    * Named `charAt` rather than being an overload of [[char]] because `char(0x1F600)` would otherwise be an ambiguous
    * call that silently picks whichever alternative widens: an `Int` literal in `Char` range compiles as a `Char`, and
    * one above it as an `Int`, so the same spelling would mean two different things depending on the value.
    */
  def charAt(codePoint: Int): KeyEvent = KeyEvent(KeyCode.Char(codePoint), KeyModifiers.None)

  /** A named key (or any [[KeyCode]]) with no modifiers held. */
  def of(code: KeyCode): KeyEvent = KeyEvent(code, KeyModifiers.None)

  /** Parses `"ctrl+shift+x"`-style specs: any of `ctrl`/`alt`/`shift` prefixes plus a key name.
    *
    * This is the single door between the string vocabulary an application writes (`binding("ctrl+s", "save")`, a key
    * name in the docs) and the [[KeyEvent]] ADT the `InputDecoder` produces. It lives in `tui-core` so applications,
    * the DSL's `binding` factory and `Pilot.press` in test-support all reach the same parser: a test that presses
    * `"ctrl+s"` exercises the same spelling the app declared, rather than a hand-translated ADT value that can drift
    * away from it.
    *
    * `+` is both the separator and a key in its own right, so it is only a separator when it terminates a modifier
    * name: modifiers are stripped from the front one `ctrl+`/`alt+`/`shift+` prefix at a time and whatever remains is
    * the key name. That makes `"+"` the plus key and `"ctrl++"` Ctrl+plus, rather than an empty spec.
    *
    * Modifier names and named keys are case-insensitive, but a single-character key keeps the case it was written in,
    * because that case is what the terminal reports: pressing Shift+G delivers `KeyCode.Char('G')`, so `"G"` is the
    * spec that matches it and `"shift+g"` is not. That holds on every terminal, not only the legacy ones:
    * `InputDecoder` folds a kitty-protocol `Shift`+letter back to the same uppercase-with-no-Shift encoding, so one
    * spec matches both. The one exception is Ctrl, which folds its key to lower case — a terminal cannot distinguish
    * Ctrl+S from Ctrl+Shift+S, and reports both as `Char('s')` with [[KeyModifiers.Ctrl]].
    *
    * Surrounding whitespace is stripped as a formatting convenience, with the same caveat `+` has: the space bar is a
    * key, so `" "` names it and so does the tail of `"ctrl+ "`. `"space"` remains the readable spelling.
    *
    * One key name is an alias rather than a key of its own: `"backtab"` is the widely used name for Shift+Tab, and
    * parses to exactly what `"shift+tab"` parses to — see [[backTabAlias]].
    *
    * Five Ctrl combinations are rejected rather than parsed — see [[UnreachableCtrlKeys]].
    *
    * @return
    *   the event the spec names, or `Left` with a message naming what is wrong with it. The message is meant to be
    *   shown to whoever wrote the spec, so callers should include it verbatim rather than replacing it.
    */
  def parse(spec: String): Either[String, KeyEvent] =
    @annotation.tailrec
    def stripModifiers(text: String, offset: Int, modifiers: KeyModifiers): (String, KeyModifiers) =
      ModifierNames.collectFirst {
        case (name, modifier)
            if offset + name.length < text.length &&
              text.charAt(offset + name.length) == '+' &&
              text.regionMatches(true, offset, name, 0, name.length) =>
          (name, modifier)
      } match
        case Some((name, modifier)) => stripModifiers(text, offset + name.length + 1, modifiers | modifier)
        case None                   => (if offset == 0 then text else text.drop(offset), modifiers)

    if spec.isEmpty then Left("empty spec")
    else
      val (rawKeyName, modifiers) = stripModifiers(dropLeadingPadding(spec), 0, KeyModifiers.None)
      val keyName                 = dropSurroundingPadding(rawKeyName)
      if keyName.isEmpty then Left("no key name (only modifiers)")
      else
        backTabAlias(keyName, modifiers) match
          case Some(event) => Right(event)
          case None        =>
            keyCodeFor(keyName).flatMap { code =>
              val folded = foldCtrl(code, modifiers)
              unreachable(folded, modifiers).toLeft(KeyEvent(folded, modifiers))
            }

  /** `backtab` is the name terminals and most other toolkits use for Shift+Tab — the key that moves focus backwards.
    *
    * glyphora reports that key as [[KeyCode.Tab]] with [[KeyModifiers.Shift]], which `"shift+tab"` already names, so
    * this is an alias and not a new key. It exists so that a reader who knows the key by its other name writes a spec
    * that fires rather than one the parser rejects as an unknown key.
    *
    * It is resolved here, in [[parse]], rather than in [[keyCodeFor]], because it names a code *and* a modifier and a
    * `KeyCode` result cannot carry the modifier half. Any modifiers written in front of it are kept, so
    * `"ctrl+backtab"` is Ctrl+Shift+Tab — exactly what `"ctrl+shift+tab"` already produces.
    */
  private def backTabAlias(keyName: String, modifiers: KeyModifiers): Option[KeyEvent] =
    Option.when(keyName.equalsIgnoreCase("backtab"))(KeyEvent(KeyCode.Tab, modifiers | KeyModifiers.Shift))

  /** Strips a spec's leading whitespace padding — but never all of it, because a value that is *only* `' '` spaces is
    * the space key rather than padding. Leading padding comes off before the modifier scan so `"ctrl+ "` keeps its
    * trailing space for the key name.
    */
  private def dropLeadingPadding(text: String): String =
    if isSpaceKey(text) then text else text.dropWhile(_.isWhitespace)

  /** Trims a key name's padding on both sides, with the same caveat [[dropLeadingPadding]] has: a name that is *only*
    * `' '` spaces is the space key rather than padding.
    */
  private def dropSurroundingPadding(text: String): String =
    if isSpaceKey(text) then text else text.trim

  private def isSpaceKey(text: String): Boolean =
    text.nonEmpty && text.forall(_ == ' ')

  /** Ctrl+letter arrives as a control code, which carries no case, so the decoder reports it lower-case. Folding here
    * keeps `"ctrl+S"` from declaring a binding that can never fire.
    */
  private def foldCtrl(code: KeyCode, modifiers: KeyModifiers): KeyCode =
    code match
      case KeyCode.Char(codePoint) if modifiers.hasAny(KeyModifiers.Ctrl) =>
        KeyCode.Char(Character.toLowerCase(codePoint))
      case other                                                          => other

  /** The rejection message for a Ctrl spec no terminal can deliver, or `None` when the spec is fine. */
  private def unreachable(code: KeyCode, modifiers: KeyModifiers): Option[String] =
    if !modifiers.hasAny(KeyModifiers.Ctrl) then None
    else
      code match
        case KeyCode.Char(codePoint) =>
          UnreachableCtrlKeys.get(codePoint).map { (arrivesAs, insteadSpec) =>
            val spelled = String.valueOf(Character.toChars(codePoint))
            s"'ctrl+$spelled' is indistinguishable from $arrivesAs on terminals without the kitty keyboard " +
              s"protocol; bind \"$insteadSpec\" instead"
          }
        case _                       => None

  /** `digits` spells 1..[[MaxFunctionKey]] in plain ASCII. `toIntOption` alone would also take a sign, leading zeros
    * and other scripts' decimal digits, so a typo in a config file ("f+5", "f05") would bind F5 instead of failing.
    */
  private def isFunctionKeyNumber(digits: String): Boolean =
    digits.nonEmpty && digits.length <= 2 && digits.head != '0' && digits.forall(c => c >= '0' && c <= '9') &&
      digits.toInt <= MaxFunctionKey

  private def keyCodeFor(name: String): Either[String, KeyCode] =
    // ROOT, not the default locale: in a Turkish locale `"Insert".toLowerCase` is `"ınsert"`, which matches nothing.
    val lowered = name.toLowerCase(Locale.ROOT)
    NamedKeys.get(lowered) match
      case Some(code) => Right(code)
      case None       =>
        if lowered.startsWith("f") && isFunctionKeyNumber(lowered.drop(1)) then Right(KeyCode.F(lowered.drop(1).toInt))
        // There is deliberately no spelling for a bare modifier key here — no "shift", no "leftctrl" — even though
        // `KeyCode.Modifier` exists and the decoder can produce it. A binding on a bare modifier would fire while the
        // user was part-way through typing every chord that starts with it, which is never what the author meant. An
        // application that genuinely wants "Ctrl is being held" reads `KeyCode.Modifier` from its own key handler.
        else if name.codePointCount(0, name.length) == 1 then
          val codePoint = name.codePointAt(0)
          if !Character.isISOControl(codePoint) && !(codePoint >= 0xd800 && codePoint <= 0xdfff) then
            Right(KeyCode.Char(codePoint))
          else Left(s"unknown key '$name'")
        else Left(s"unknown key '$name'")

  /** The named keys a spec can spell, keyed by lowercase name; aliases (`esc`/`escape`, `del`/`delete`, `pgup`,
    * `prtsc`, the media-key spellings, …) are duplicate entries pointing at the same code.
    *
    * `"pause"` is the Pause/Break key, so the media one needs its own spelling: `"mediapause"`. `"playpause"` is the
    * single toggle button most keyboards actually have. The single-codepoint fallback and the `f`-key range are not
    * here — they are guards in [[keyCodeFor]] after this lookup.
    */
  private val NamedKeys: Map[String, KeyCode] = Map(
    "enter"         -> KeyCode.Enter,
    "esc"           -> KeyCode.Escape,
    "escape"        -> KeyCode.Escape,
    "tab"           -> KeyCode.Tab,
    "space"         -> KeyCode.Char(' '),
    "backspace"     -> KeyCode.Backspace,
    "delete"        -> KeyCode.Delete,
    "del"           -> KeyCode.Delete,
    "insert"        -> KeyCode.Insert,
    "home"          -> KeyCode.Home,
    "end"           -> KeyCode.End,
    "pageup"        -> KeyCode.PageUp,
    "pgup"          -> KeyCode.PageUp,
    "pagedown"      -> KeyCode.PageDown,
    "pgdn"          -> KeyCode.PageDown,
    "up"            -> KeyCode.Up,
    "down"          -> KeyCode.Down,
    "left"          -> KeyCode.Left,
    "right"         -> KeyCode.Right,
    "capslock"      -> KeyCode.CapsLock,
    "scrolllock"    -> KeyCode.ScrollLock,
    "numlock"       -> KeyCode.NumLock,
    "printscreen"   -> KeyCode.PrintScreen,
    "prtsc"         -> KeyCode.PrintScreen,
    "pause"         -> KeyCode.Pause,
    "menu"          -> KeyCode.Menu,
    "play"          -> KeyCode.Media(MediaKey.Play),
    "mediapause"    -> KeyCode.Media(MediaKey.Pause),
    "playpause"     -> KeyCode.Media(MediaKey.PlayPause),
    "reverse"       -> KeyCode.Media(MediaKey.Reverse),
    "stop"          -> KeyCode.Media(MediaKey.Stop),
    "fastforward"   -> KeyCode.Media(MediaKey.FastForward),
    "rewind"        -> KeyCode.Media(MediaKey.Rewind),
    "next"          -> KeyCode.Media(MediaKey.TrackNext),
    "tracknext"     -> KeyCode.Media(MediaKey.TrackNext),
    "prev"          -> KeyCode.Media(MediaKey.TrackPrevious),
    "trackprev"     -> KeyCode.Media(MediaKey.TrackPrevious),
    "trackprevious" -> KeyCode.Media(MediaKey.TrackPrevious),
    "record"        -> KeyCode.Media(MediaKey.Record),
    "volumedown"    -> KeyCode.Media(MediaKey.LowerVolume),
    "voldown"       -> KeyCode.Media(MediaKey.LowerVolume),
    "volumeup"      -> KeyCode.Media(MediaKey.RaiseVolume),
    "volup"         -> KeyCode.Media(MediaKey.RaiseVolume),
    "mute"          -> KeyCode.Media(MediaKey.MuteVolume),
  )

  /** `InputDecoder` reports the kitty protocol's F13-F35 block, so a spec must be able to name those keys too. */
  private val MaxFunctionKey = 35

  /** The spec spelling of every modifier, derived from [[KeyModifiers.Named]] so a modifier added there parses too. */
  private val ModifierNames: Seq[(String, KeyModifiers)] =
    KeyModifiers.Named.map((flag, name) => name.toLowerCase(Locale.ROOT) -> flag)

  /** The Ctrl combinations a terminal cannot report as themselves, keyed by the character's code point: the name the
    * key actually arrives under, and the spec to bind instead.
    *
    * ASCII gives these control codes two meanings and the older ones win. `InputDecoder.decodeControl` matches the
    * named keys before the Ctrl+letter range, so `0x09` is `Tab`, `0x0d`/`0x0a` are `Enter`, `0x7f`/`0x08` are
    * `Backspace` and `0x1b` starts an escape sequence — this table mirrors exactly those cases. A terminal speaking the
    * kitty keyboard protocol *can* tell them apart, but a binding that only works there is worse than no binding: it
    * still shows up in the status-bar hints and the command palette, advertising a key that does nothing.
    */
  private val UnreachableCtrlKeys: Map[Int, (String, String)] = Map(
    'i'.toInt -> ("Tab", "tab"),
    'm'.toInt -> ("Enter", "enter"),
    'j'.toInt -> ("Enter", "enter"),
    'h'.toInt -> ("Backspace", "backspace"),
    '['.toInt -> ("Escape", "esc"),
  )
