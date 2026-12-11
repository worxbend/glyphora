package io.worxbend.tui.core

import java.util.Locale

/** The word grammar behind [[Style.parse]] and [[Style.render]] — kept out of `Style` itself so the value class stays
  * about values. Pure; no state.
  */
private[core] object StyleSyntax:

  /** Every text attribute by the word a style is written with, in the order [[render]] writes them. */
  private val Attributes: Seq[(String, Modifiers)] = Seq(
    "bold"        -> Modifiers.Bold,
    "dim"         -> Modifiers.Dim,
    "italic"      -> Modifiers.Italic,
    "underline"   -> Modifiers.Underline,
    "blink"       -> Modifiers.Blink,
    "rapid-blink" -> Modifiers.RapidBlink,
    "reverse"     -> Modifiers.Reverse,
    "hidden"      -> Modifiers.Hidden,
    "crossed-out" -> Modifiers.CrossedOut,
  )

  Modifiers.requireCovered(Attributes.map(_._2), "StyleSyntax.Attributes")

  /** Every attribute word, in the order [[render]] writes them — what [[MarkupLiteral]]'s error message lists. */
  private[core] def attributeWords: Seq[String] = Attributes.map(_._1)

  private val Underlines: Seq[(String, UnderlineStyle)] = Seq(
    "straight-underline" -> UnderlineStyle.Straight,
    "double-underline"   -> UnderlineStyle.Double,
    "curly-underline"    -> UnderlineStyle.Curly,
    "dotted-underline"   -> UnderlineStyle.Dotted,
    "dashed-underline"   -> UnderlineStyle.Dashed,
  )

  /** The first words of the two-word colour names [[Color.parse]] reads, so `bright red` can keep its space. */
  private val ColourPrefixes: Set[String] = Set("bright", "light", "dark")

  def parse(text: String): Either[String, Style] =
    tokens(text).flatMap {
      case Nil                                                           => Right(Style.Default)
      case single :: Nil if single.toLowerCase(Locale.ROOT) == "default" => Right(Style.Default)
      case words                                                         => read(words, Style.Default)
    }

  /** Where [[scan]] stands: between words, inside a bare word, or inside a double-quoted word. */
  private enum TokenMode:
    case Between, Bare, Quoted

  private val Unterminated: String = "unterminated quoted style word"

  private def tokens(text: String): Either[String, List[String]] =
    scan(text, 0, TokenMode.Between, Nil, StringBuilder())

  /** Splits `text` from `index` on into words, `words` holding the finished ones in reverse and `word` the one being
    * read. A quote opens a quoted word only at the start of a word; inside one, whitespace is kept and a backslash
    * escapes the next character. The first bad escape stops the scan.
    */
  @scala.annotation.tailrec
  private def scan(
      text: String,
      index: Int,
      mode: TokenMode,
      words: List[String],
      word: StringBuilder,
  ): Either[String, List[String]] =
    if index == text.length then finish(mode, words, word)
    else
      val char = text.charAt(index)
      mode match
        case TokenMode.Quoted if char == '\\'       =>
          if index + 1 == text.length then Left(Unterminated)
          else
            unescape(text.charAt(index + 1)) match
              case Left(error)      => Left(error)
              case Right(unescaped) => scan(text, index + 2, mode, words, word += unescaped)
        case TokenMode.Quoted if char == '"'        => scan(text, index + 1, TokenMode.Bare, words, word)
        case TokenMode.Quoted                       => scan(text, index + 1, mode, words, word += char)
        case TokenMode.Between if char == '"'       => scan(text, index + 1, TokenMode.Quoted, words, word)
        case TokenMode.Between if char.isWhitespace => scan(text, index + 1, mode, words, word)
        case TokenMode.Bare if char.isWhitespace    =>
          scan(text, index + 1, TokenMode.Between, word.result() :: words, StringBuilder())
        case TokenMode.Between | TokenMode.Bare     => scan(text, index + 1, TokenMode.Bare, words, word += char)

  /** The words read once the input ends in `mode`, or why the input is incomplete. */
  private def finish(mode: TokenMode, words: List[String], word: StringBuilder): Either[String, List[String]] =
    mode match
      case TokenMode.Quoted  => Left(Unterminated)
      case TokenMode.Bare    => Right((word.result() :: words).reverse)
      case TokenMode.Between => Right(words.reverse)

  /** The character a backslash before `char` stands for inside a quoted word — the inverse of [[quote]]. */
  private def unescape(char: Char): Either[String, Char] =
    char match
      case 'n'        => Right('\n')
      case 'r'        => Right('\r')
      case 't'        => Right('\t')
      case '\\' | '"' => Right(char)
      case _          => Left(s"invalid quoted style escape \\$char")

  /** `text` as a double-quoted literal that both [[Style.parse]] and Scala read back as `text`: backslash, quote and
    * the line-breaking controls are escaped, so a link holding any of them survives `render` and `Style.asSource`.
    */
  private[core] def quote(text: String): String =
    "\"" + text.flatMap {
      case '\\' => "\\\\"
      case '"'  => "\\\""
      case '\n' => "\\n"
      case '\r' => "\\r"
      case '\t' => "\\t"
      case char => char.toString
    } + "\""

  /** Folds `words` into `style` one word at a time. A second bare colour is an error rather than an override, and only
    * the bare-colour word sets the foreground, so `style.fg` being set is exactly "a colour was already read".
    */
  @scala.annotation.tailrec
  private def read(words: List[String], style: Style): Either[String, Style] =
    words match
      case Nil          => Right(style)
      case word :: rest =>
        readWord(word, rest, style) match
          case Left(error)          => Left(error)
          case Right((next, after)) => read(after, next)

  /** `style` with the word at the head of `word :: rest` applied, and the words it left unread. */
  private def readWord(word: String, rest: List[String], style: Style): Either[String, (Style, List[String])] =
    val key = word.toLowerCase(Locale.ROOT)
    attribute(key)
      .map(flags => style.patch(Style.mods(flags)))
      .orElse(clearedAttribute(key).map(flags => style.without(flags)))
      .orElse(underline(key).map(style.withUnderlineStyle))
      .map(next => Right(next -> rest))
      .getOrElse(readKeyword(key, word, rest, style))

  /** The words that take an argument — `on`, `underline-color`, `link` — and, failing those, a foreground colour. */
  private def readKeyword(
      key: String,
      word: String,
      rest: List[String],
      style: Style,
  ): Either[String, (Style, List[String])] =
    key match
      case "on"                    => colour(rest, "on").map((color, after) => style.withBg(color) -> after)
      case "underline-color"       =>
        colour(rest, "underline-color").map((color, after) => style.withUnderlineColor(color) -> after)
      case "link"                  =>
        rest match
          case url :: after => Right(style.withLink(url) -> after)
          case Nil          => Left("'link' needs a target after it")
      case _ if style.fg.isDefined =>
        Left(s"'$word' is a second foreground colour; write 'on $word' for a background")
      case _                       =>
        colour(word :: rest, "").left
          .map(_ => s"'$word' is not a style word or a colour")
          .map((color, after) => style.withFg(color) -> after)

  /** The flag a `not-<attribute>` word clears. */
  private def clearedAttribute(key: String): Option[Modifiers] =
    Option.when(key.startsWith("not-"))(key.drop(4)).flatMap(attribute)

  /** The underline style a `<style>-underline` word names.
    *
    * Package-visible so [[MarkupLiteral]] reads its `underline=` words from this table instead of keeping a second one.
    */
  private[core] def underline(key: String): Option[UnderlineStyle] = Underlines.find(_._1 == key).map(_._2)

  /** The flag an attribute word (lower case, as [[render]] writes it) names.
    *
    * Package-visible so [[MarkupLiteral]] reads its tag attributes from this table instead of keeping a second one.
    */
  private[core] def attribute(key: String): Option[Modifiers] = Attributes.find(_._1 == key).map(_._2)

  /** The colour at the head of `words` — one word, or a prefix and a word — and the words after it.
    *
    * Package-visible so [[MarkupLiteral]] reads tag colours with this reader instead of a second one.
    */
  private[core] def colour(words: List[String], after: String): Either[String, (Color, List[String])] =
    words match
      case Nil                                                                                =>
        Left(s"'$after' needs a colour after it")
      case prefix :: name :: rest if ColourPrefixes.contains(prefix.toLowerCase(Locale.ROOT)) =>
        Color.parse(s"$prefix $name").map(_ -> rest).orElse(Color.parse(prefix).map(_ -> (name :: rest)))
      case word :: rest                                                                       =>
        Color.parse(word).map(_ -> rest)

  def render(style: Style): String =
    val words =
      Attributes.collect { case (word, flag) if style.modifiers.hasAny(flag) => word } ++
        Attributes.collect { case (word, flag) if style.clearedModifiers.hasAny(flag) => s"not-$word" } ++
        Underlines.collect { case (word, underline) if style.underlineStyle == underline => word } ++
        style.fg.map(_.render).toSeq ++
        style.bg.map(color => s"on ${color.render}").toSeq ++
        style.underlineColor.map(color => s"underline-color ${color.render}").toSeq ++
        style.link.map(url => s"link ${quote(url)}").toSeq
    if words.isEmpty then "default" else words.mkString(" ")
