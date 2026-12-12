package io.worxbend.tui.core

import scala.collection.immutable.ListMap
import scala.collection.mutable.ArrayBuffer
import scala.quoted.{Expr, Quotes, Varargs}

/** `markup"[bold red]error[/] in [link=$url]$file[/]"` — inline styling in a string literal, checked when the code is
  * compiled.
  *
  * A tag is written in square brackets and holds one or more space-separated words; it styles everything up to the
  * matching `[/]`, and tags nest, each inner one layered onto the outer with [[Style.patch]]. The words are:
  *
  *   - '''attributes''': `bold`, `dim`, `italic`, `underline`, `blink`, `rapid-blink`, `reverse`, `hidden`,
  *     `crossed-out` (or `strike`); `underline=double`, `underline=curly`, `underline=dotted`, `underline=dashed` for a
  *     styled underline;
  *   - '''colours''', in any spelling [[Color.parse]] reads — `red`, `bright red`, `bright_cyan`, `#ff8800`, `208` —
  *     plus `ansi(n)` for a palette index that reads as one at a glance. A bare colour is the foreground; `on <colour>`
  *     is the background, so `[red on blue]` is red text on blue. A two-word colour keeps its space, and `on` ignores
  *     case, as every other tag word does. `fg=<colour>` and `bg=<colour>` are the explicit forms;
  *   - `link=<url>`, an OSC 8 hyperlink, carried on [[Style.link]].
  *
  * `[/]` closes the innermost open tag. A named close — `[/bold]`, `[/bold red]`, `[/link]` for a `[link=…]` — closes
  * it too, and is checked: it must name the innermost open tag (its words as written, ignoring case and spacing, or the
  * key of a single `key=value` word), so `[bold][red]x[/bold]` is a compile error rather than a silent mis-nesting.
  * `[[` is a literal `[`; a `]` outside a tag is already literal and needs no escaping. The usual string escapes work,
  * and a `\n` in a literal or interpolated value starts a new row of the resulting [[Text]].
  *
  * An interpolated `$value` is '''text, never markup''': whatever it contains — `[red]` included — is rendered as the
  * characters it is, in the style in force where it appears. That is what makes it safe to write
  * `markup"[bold]$input[/]"` over input the program did not author. A value may also stand as the whole value of a
  * `link=`, `fg=` or `bg=` word — `[link=$url]`, `[fg=$colour]` — where it must be a `String` for a link and a
  * [[Color]] for a colour, and the compiler checks that too.
  *
  * Every error in the literal parts — a word that is not a style (`[bogus]`), a tag that is never closed, a `[/]` with
  * nothing to close, a named close that names some other tag, a `[` with no `]` — stops the build with a message naming
  * it, instead of being found the first time that view is drawn. What survives into the compiled code is the
  * constructor calls for the spans, with every literal style already a constant: nothing is parsed when the program
  * runs, and nothing is reflected over.
  */
extension (inline sc: StringContext) inline def markup(inline args: Any*): Text = ${ MarkupLiteral.expand('sc, 'args) }

/** The implementation behind the `markup"…"` interpolator above.
  *
  * Public only because an inline method's body is expanded in whichever module *calls* it, so this object has to be
  * reachable from there — the same reason [[KeySpecLiteral]] is. It is not an API: call the interpolator.
  */
object MarkupLiteral:

  /** Turns the literal parts of a `markup"…"` into the code that builds its [[Text]], or aborts the compilation. */
  def expand(sc: Expr[StringContext], args: Expr[Seq[Any]])(using q: Quotes): Expr[Text] =
    import q.reflect.report
    (sc.value, args) match
      case (Some(context), Varargs(holes)) =>
        if context.parts.length != holes.size + 1 then
          report.errorAndAbort(
            s"markup\"…\" requires parts.length == args.length + 1 " +
              s"(got ${context.parts.length} parts and ${holes.size} values)",
            sc,
          )
        else
          parse(context.parts, holes.size) match
            case Right(parsed) => encodeText(parsed, holes)
            case Left(problem) => report.errorAndAbort(s"bad markup: $problem", sc)
      case (Some(_), _)                    =>
        report.errorAndAbort("markup\"…\" needs its interpolated values spelled out at the call site", sc)
      case (None, _)                       =>
        report.errorAndAbort("markup\"…\" must be a string literal", sc)

  // ---------------------------------------------------------------------------------------------------------------
  // The grammar. Pure functions over the literal parts, so the whole of what the interpolator accepts is in one place.
  // ---------------------------------------------------------------------------------------------------------------

  /** A tag-value hole, whose `$value` stands in for a `fg=`, `bg=` or `link=` attribute's value. */
  private enum TagHole:
    case Fg(index: Int)
    case Bg(index: Int)
    case Link(index: Int)

  /** One word of a tag, resolved. A hole is a `$value` standing in for the word's value. */
  private enum Attribute:
    case Literal(style: Style)
    case Hole(hole: TagHole)

  /** One styled piece of one row of the result. */
  private enum Piece:
    case Literal(content: String, steps: List[Attribute])
    case Hole(index: Int, steps: List[Attribute])

  /** The `[name=` keys whose value may be a hole, with the hole constructor that carries it. */
  private val HoleKeys: ListMap[String, Int => TagHole] = ListMap(
    "link" -> TagHole.Link.apply,
    "fg"   -> TagHole.Fg.apply,
    "bg"   -> TagHole.Bg.apply,
  )

  /** The [[HoleKeys]] written as `link=, fg= or bg=`, joined by `conjunction`, so the messages follow the map. */
  private def holeKeyList(conjunction: String): String =
    val spelled = HoleKeys.keys.map(_ + "=").toSeq
    s"${spelled.init.mkString(", ")} $conjunction ${spelled.last}"

  private val Vocabulary: String =
    s"an attribute (${StyleSyntax.attributeWords.mkString(", ")} or strike, " +
      "underline=double|curly|dotted|dashed), " +
      "a colour (red, bright red, bright_cyan, #ff8800, ansi(208)) for the foreground, 'on <colour>' for the background, " +
      "fg=<colour>, bg=<colour>, link=<url>, or [/] (or [/name]) to close the innermost tag"

  /** One parsed template: its rows of pieces plus every tag-value hole in order (including empty tags). */
  private final case class Parsed(lines: Seq[Seq[Piece]], tagHoles: Vector[TagHole])

  /** Parses the literal `parts` of a template with `holeCount` interpolated values between them into rows of pieces.
    * `Left` carries the first problem found, worded for a compile error.
    */
  private def parse(parts: Seq[String], holeCount: Int): Either[String, Parsed] =
    MarkupParser(parts, holeCount).result()

  /** The mutable state of one [[parse]]. Created, used and dropped inside one macro expansion, on the compiler's
    * thread.
    */
  private final class MarkupParser(parts: Seq[String], holeCount: Int):
    private val lines    = ArrayBuffer(ArrayBuffer.empty[Piece])
    private val stack    = ArrayBuffer.empty[List[Attribute]] // open tags, outermost first
    private val written  = ArrayBuffer.empty[String]          // each open tag's words as written, in step with `stack`
    private val tagHoles = ArrayBuffer.empty[TagHole]
    private val run      = StringBuilder()
    private var pending = Option.empty[String] // a tag left open at a part boundary, awaiting its hole and `]`
    private var error   = Option.empty[String]

    /** Reads every part, stopping at the first problem, and answers the rows or that problem. */
    def result(): Either[String, Parsed] =
      var index = 0
      while error.isEmpty && index < parts.length do
        processEscapes(parts(index)) match
          case Left(problem) => error = Some(problem)
          case Right(text)   => readPart(index, text)
        index += 1
      finish()

    private def finish(): Either[String, Parsed] =
      (error, pending) match
        case (Some(problem), _)             => Left(problem)
        case (None, Some(body))             => Left(s"the tag [$body$$…] is never closed with ]")
        case (None, None) if stack.nonEmpty =>
          Left(s"${stack.length} tag(s) are never closed: every tag needs a matching [/]")
        case (None, None)                   =>
          flushRun()
          Right(Parsed(lines.map(_.toSeq).toSeq, tagHoles.toVector))

    /** One literal part, then the hole after it unless the tag just opened took that hole as its value. */
    private def readPart(index: Int, text: String): Unit =
      var at = closePendingTag(text, index == parts.length - 1)
      while error.isEmpty && at < text.length do
        readAt(index, text, at) match
          case Right(next)   => at = next
          case Left(problem) => error = Some(problem)
      if error.isEmpty && index < holeCount && pending.isEmpty then
        flushRun()
        lines.last += Piece.Hole(index, steps)

    /** A hole standing as a tag value must be followed immediately by the tag's `]`: consumes it, and answers the
      * offset reading `text` starts at. When the template ends right after the hole (`text.isEmpty && isLastPart`),
      * leaves `pending` open so `finish()` reports the unclosed tag.
      */
    private def closePendingTag(text: String, isLastPart: Boolean): Int =
      pending match
        case None                                  => 0
        case Some(_) if text.startsWith("]")       =>
          pending = None
          1
        case Some(_) if text.isEmpty && isLastPart => 0
        case Some(body)                            =>
          error = Some(s"a tag whose value is an interpolated value must end right after it: [$body$$…]")
          0

    /** Reads what starts at offset `at` of `text` and answers the offset after it. */
    private def readAt(index: Int, text: String, at: Int): Either[String, Int] =
      text.charAt(at) match
        case '[' if at + 1 < text.length && text.charAt(at + 1) == '[' =>
          run.append('[')
          Right(at + 2)
        case '['                                                       => readTag(index, text, at)
        case '\n'                                                      =>
          flushRun()
          lines += ArrayBuffer.empty[Piece]
          Right(at + 1)
        case c                                                         =>
          run.append(c)
          Right(at + 1)

    /** The tag opened by the `[` at `at`: closed within this part, or left open for the hole after it. */
    private def readTag(index: Int, text: String, at: Int): Either[String, Int] =
      val close = text.indexOf(']', at + 1)
      if close >= 0 then handleLiteralTag(text.slice(at + 1, close)).map(_ => close + 1)
      else
        // the hole is consumed by the tag, not rendered as text
        openHoleTag(text.drop(at + 1), index).map(_ => text.length)

    /** A tag `body` that runs into hole `index`, which must stand as the whole value of its last `key=` word. */
    private def openHoleTag(body: String, index: Int): Either[String, Unit] =
      val words = tagWords(body)
      val key   = words.lastOption.filter(_.endsWith("="))
      if index >= holeCount || index == parts.length - 1 then Left(s"the tag [$body is never closed with ]")
      else
        key match
          case None    =>
            Left(
              s"a tag cannot be built from an interpolated value ([$body$$…]): an interpolated value is text, " +
                s"never markup, except as the whole value of ${holeKeyList("or")}"
            )
          case Some(k) =>
            val name = k.dropRight(1)
            HoleKeys.get(name.toLowerCase(java.util.Locale.ROOT)) match
              case None       =>
                Left(
                  s"'$name=' cannot take an interpolated value: only ${holeKeyList("and")} can, and anywhere else " +
                    "a value is text, not markup"
                )
              case Some(hole) =>
                pushOpenTag(words.dropRight(1), Some(hole(index)), body).map(_ => pending = Some(body))

    private def steps: List[Attribute] = stack.toList.flatten

    private def flushRun(): Unit =
      if run.nonEmpty then
        lines.last += Piece.Literal(run.result(), steps)
        run.clear()

    private def closeTag(): Unit =
      flushRun()
      stack.remove(stack.length - 1)
      written.remove(written.length - 1)

    private def handleLiteralTag(body: String): Either[String, Unit] =
      val words = tagWords(body)
      if words == List("/") then
        if stack.isEmpty then Left("[/] closes nothing: there is no open tag before it")
        else Right(closeTag())
      else if words.headOption.exists(_.startsWith("/")) then closeNamedTag(body)
      else if words.isEmpty then Left("an empty tag [] is not a style; did you mean [[?")
      else pushOpenTag(words, None, body)

    private def pushOpenTag(
        words: List[String],
        trailingHole: Option[TagHole],
        asWritten: String,
    ): Either[String, Unit] =
      attributes(words).map { resolved =>
        flushRun()
        trailingHole.foreach(tagHoles += _)
        stack += resolved ++ trailingHole.map(Attribute.Hole.apply).toList
        written += normalizedTag(asWritten)
      }

    /** A `[/name]` close, checked against the innermost open tag. */
    private def closeNamedTag(body: String): Either[String, Unit] =
      val name = normalizedTag(body.trim.drop(1))
      if stack.isEmpty then Left(s"[/$name] closes nothing: there is no open tag before it")
      else if namesTag(name, written.last) then Right(closeTag())
      else
        Left(
          s"[/$name] does not close the innermost open tag [${written.last}]: a named close must name the tag it " +
            "closes, or use [/]"
        )

    private def attributes(words: List[String]): Either[String, List[Attribute]] =
      words match
        case Nil                                                             => Right(Nil)
        case word :: rest if word.toLowerCase(java.util.Locale.ROOT) == "on" => backgroundColour(rest)
        case word :: rest                                                    =>
          attribute(word) match
            case Right(attr) => attributes(rest).map(attr :: _)
            case Left(error) =>
              // a failed single word may still be the first half of `bright red` / `light blue` / `dark grey`
              StyleSyntax.colour(words, word) match
                case Right((color, after)) => attributes(after).map(Attribute.Literal(Style.fg(color)) :: _)
                case Left(_)               => Left(error)

    private def backgroundColour(words: List[String]): Either[String, List[Attribute]] =
      words match
        case Nil        => Left("'on' must be followed by a background colour, as in [red on blue]")
        case first :: _ =>
          // `ansi(n)` is markup's own spelling, unknown to StyleSyntax, so it gets a second look as a single word
          StyleSyntax.colour(words, "on").orElse(parseColor(first).map(_ -> words.tail)) match
            case Right((color, after)) => attributes(after).map(Attribute.Literal(Style.bg(color)) :: _)
            case Left(_)               => Left(s"'$first' is not a style: expected $Vocabulary")
  end MarkupParser

  /** A tag's words as the error messages and the named-close check compare them: lower case, single-spaced. */
  private def normalizedTag(body: String): String =
    tagWords(body).mkString(" ").toLowerCase(java.util.Locale.ROOT)

  /** A tag body split into its whitespace-separated words, with no empty word for a blank body. */
  private def tagWords(body: String): List[String] = body.trim.split("\\s+").toList.filter(_.nonEmpty)

  /** Whether a named close `[/name]` names the open tag written as `open` (both normalised): the same words, or — for a
    * tag that is a single `key=value` word, `[link=…]`, `[fg=…]` — the key alone.
    */
  private def namesTag(name: String, open: String): Boolean =
    name == open || (!open.contains(' ') && open.contains('=') && open.takeWhile(_ != '=') == name)

  /** The short and alternative attribute spellings markup accepts, by the [[StyleSyntax]] word each stands for. */
  private val AttributeAliases: Map[String, String] = Map(
    "b"             -> "bold",
    "i"             -> "italic",
    "u"             -> "underline",
    "strike"        -> "crossed-out",
    "strikethrough" -> "crossed-out",
    "crossedout"    -> "crossed-out",
  )

  /** One word of an open tag, or the reason it is not one. The attribute words are [[StyleSyntax]]'s, so a flag added
    * there is a markup word too.
    */
  private def attribute(word: String): Either[String, Attribute] =
    val lower = word.toLowerCase(java.util.Locale.ROOT)
    StyleSyntax.attribute(AttributeAliases.getOrElse(lower, lower)) match
      case Some(flags) => Right(Attribute.Literal(Style.mods(flags)))
      case None        => keyedAttribute(word)

  /** A tag word that is not a bare attribute: a styled underline, `fg=`/`bg=`/`link=`, or a foreground colour. */
  private def keyedAttribute(word: String): Either[String, Attribute] =
    val (key, rest) = word.span(_ != '=')
    val value       = rest.drop(1)
    if rest.isEmpty then parseColor(word).map(c => Attribute.Literal(Style.fg(c)))
    else
      key.toLowerCase(java.util.Locale.ROOT) match
        case "underline" =>
          // `straight` stays out of the markup vocabulary: a plain underline is already the bare `underline` word
          StyleSyntax
            .underline(s"${value.toLowerCase(java.util.Locale.ROOT)}-underline")
            .filter(_ != UnderlineStyle.Straight)
            .map(u => Attribute.Literal(Style.Default.withUnderlineStyle(u)))
            .toRight(s"'$word' is not a style: expected $Vocabulary")
        case "fg"        => parseColor(value).map(c => Attribute.Literal(Style.fg(c)))
        case "bg"        => parseColor(value).map(c => Attribute.Literal(Style.bg(c)))
        case "link"      =>
          if value.isEmpty then Left("link= needs a URL, as in [link=https://example.com] or [link=$url]")
          else Right(Attribute.Literal(Style.Default.withLink(value)))
        case _           => parseColor(word).map(c => Attribute.Literal(Style.fg(c)))

  /** A colour word: `ansi(n)` for a palette index, or anything [[Color.parse]] reads. */
  private def parseColor(word: String): Either[String, Color] =
    val lower = word.toLowerCase(java.util.Locale.ROOT)
    if lower.startsWith("ansi(") && lower.endsWith(")") then
      lower.slice(5, lower.length - 1).toIntOption.filter(n => n >= 0 && n <= 255) match
        case Some(n) => Right(Color.Indexed(n))
        case None    => Left(s"'$word' is not a palette colour: ansi(n) takes an index in 0..255")
    else Color.parse(word).left.map(_ => s"'$word' is not a style: expected $Vocabulary")

  private def processEscapes(part: String): Either[String, String] =
    try Right(StringContext.processEscapes(part))
    catch case e: StringContext.InvalidEscapeException => Left(e.getMessage)

  // ---------------------------------------------------------------------------------------------------------------
  // Code generation: the parsed rows rebuilt as constructor calls, every literal style folded into one constant.
  // ---------------------------------------------------------------------------------------------------------------

  private enum BoundHole:
    case ColorHole(expr: Expr[Color])
    case LinkHole(expr: Expr[String])

  private def encodeText(parsed: Parsed, holes: Seq[Expr[Any]])(using Quotes): Expr[Text] =
    bindTagHoles(parsed.tagHoles.toList, holes, Map.empty) { bound =>
      val encodedLines = parsed.lines.map { pieces =>
        val spans =
          if pieces.isEmpty then Seq('{ Span("", Style.Default) })
          else
            pieces.map {
              case Piece.Literal(content, steps) => '{ Span(${ Expr(content) }, ${ encodeStyle(steps, bound) }) }
              case Piece.Hole(index, steps)      =>
                val value = holes(index)
                '{ Span(String.valueOf($value), ${ encodeStyle(steps, bound) }) }
            }
        '{ Line(${ Expr.ofSeq(spans) }) }
      }
      val text         = '{ Text(${ Expr.ofSeq(encodedLines) }) }
      // literal newlines were split at compile time, so only a hole's value can still hold one
      if holes.isEmpty then text else '{ MarkupLiteral.splitInterpolatedRows($text) }
    }

  /** Type-checks every tag-value hole up front (including empty tags) and binds each once so multi-span tags evaluate
    * their expression a single time.
    */
  private def bindTagHoles(
      remaining: List[TagHole],
      holes: Seq[Expr[Any]],
      bound: Map[Int, BoundHole],
  )(body: Map[Int, BoundHole] => Expr[Text])(using Quotes): Expr[Text] =
    def bindColor(index: Int, key: String, tail: List[TagHole]): Expr[Text] =
      val color = colorArgument(holes(index), key)
      '{
        val value = $color
        ${ bindTagHoles(tail, holes, bound.updated(index, BoundHole.ColorHole('value)))(body) }
      }

    remaining match
      case Nil                         => body(bound)
      case TagHole.Fg(index) :: tail   => bindColor(index, "fg", tail)
      case TagHole.Bg(index) :: tail   => bindColor(index, "bg", tail)
      case TagHole.Link(index) :: tail =>
        val url = linkArgument(holes(index))
        '{
          val value = $url
          ${ bindTagHoles(tail, holes, bound.updated(index, BoundHole.LinkHole('value)))(body) }
        }

  /** Runtime implementation detail of expanded markup: split interpolated newlines without interpreting tags. Pure,
    * with no shared state; public because expansions can live in any caller package. Answers `text` itself when no span
    * holds a newline, so a frame that re-evaluates the literal allocates nothing here.
    */
  def splitInterpolatedRows(text: Text): Text =
    if text.lines.exists(_.spans.exists(_.content.indexOf('\n') >= 0)) then splitRows(text) else text

  private def splitRows(text: Text): Text =
    Text(text.lines.flatMap { line =>
      val rows = ArrayBuffer(ArrayBuffer.empty[Span])
      line.spans.foreach { span =>
        val parts = Text.splitLines(span.content)
        rows.last += span.copy(content = parts.head)
        parts.tail.foreach { part =>
          rows += ArrayBuffer(span.copy(content = part))
        }
      }
      rows.map(spans => line.copy(spans = spans.toVector)).toVector
    })

  /** The style of a run: the open tags' attributes in order, literal ones folded together at compile time and the holes
    * applied as builder calls on the result, so a run with no hole in its tags is one constant.
    */
  private def encodeStyle(steps: List[Attribute], bound: Map[Int, BoundHole])(using Quotes): Expr[Style] =
    var emitted = Option.empty[Expr[Style]] // the code so far, once a hole has forced some
    var literal = Style.Default             // the literal attributes read since then, folded

    /** The code for everything read so far: the folded literal alone when no hole preceded it. */
    def flush(): Expr[Style] =
      val folded = literal
      literal = Style.Default
      emitted match
        case None                                  => encodeLiteral(folded)
        case Some(expr) if folded == Style.Default => expr
        case Some(expr)                            => '{ $expr.patch(${ encodeLiteral(folded) }) }

    steps.foreach:
      case Attribute.Literal(style)        => literal = literal.patch(style)
      case Attribute.Hole(TagHole.Fg(i))   =>
        val base                       = flush()
        val BoundHole.ColorHole(color) = bound(i): @unchecked
        emitted = Some('{ $base.withFg($color) })
      case Attribute.Hole(TagHole.Bg(i))   =>
        val base                       = flush()
        val BoundHole.ColorHole(color) = bound(i): @unchecked
        emitted = Some('{ $base.withBg($color) })
      case Attribute.Hole(TagHole.Link(i)) =>
        val base                    = flush()
        val BoundHole.LinkHole(url) = bound(i): @unchecked
        emitted = Some('{ $base.withLink($url) })
    flush()

  private def colorArgument(hole: Expr[Any], key: String)(using q: Quotes): Expr[Color] =
    import q.reflect.report
    hole match
      case '{ $color: Color } => color
      case other              => report.errorAndAbort(s"[$key=$$…] takes a Color, not a ${other.show}", other)

  private def linkArgument(hole: Expr[Any])(using q: Quotes): Expr[String] =
    import q.reflect.report
    hole match
      case '{ $url: String } => url
      case other             => report.errorAndAbort(s"[link=$$…] takes a String, not a ${other.show}", other)

  /** A fully known style as the expression that rebuilds it, every field included. */
  private def encodeLiteral(style: Style)(using Quotes): Expr[Style] =
    if style == Style.Default then '{ Style.Default }
    else
      val fg                         = encodeOptionColor(style.fg)
      val bg                         = encodeOptionColor(style.bg)
      val underlineColor             = encodeOptionColor(style.underlineColor)
      val link: Expr[Option[String]] = style.link match
        case Some(url) => '{ Some(${ Expr(url) }) }
        case None      => '{ None }
      val modifiers                  = encodeModifiers(style.modifiers)
      val cleared                    = encodeModifiers(style.clearedModifiers)
      val underlineStyle             = '{ UnderlineStyle.valueOf(${ Expr(style.underlineStyle.toString) }) }
      '{
        Style(
          fg = $fg,
          bg = $bg,
          modifiers = $modifiers,
          link = $link,
          underlineColor = $underlineColor,
          underlineStyle = $underlineStyle,
          clearedModifiers = $cleared,
        )
      }

  private def encodeOptionColor(color: Option[Color])(using Quotes): Expr[Option[Color]] =
    color match
      case Some(c) => '{ Some(${ encodeColor(c) }) }
      case None    => '{ None }

  /** `Modifiers` is an opaque `Int`, so the held flags are ORed back together out of the public constants in
    * [[modifierExprs]]. A flag missing from the table aborts the expansion instead of silently encoding as unset.
    */
  private def encodeModifiers(modifiers: Modifiers)(using q: Quotes): Expr[Modifiers] =
    val table       = modifierExprs
    val unencodable = table.foldLeft(modifiers) { case (remaining, (flag, _)) => remaining.without(flag) }
    if !unencodable.isEmpty then q.reflect.report.errorAndAbort(s"markup cannot encode modifiers ${unencodable.show}")
    table
      .collect { case (flag, expr) if modifiers.hasAny(flag) => expr }
      .foldLeft('{ Modifiers.None }) { (acc, one) => '{ $acc | $one } }

  /** Each modifier flag paired with the code that names it. */
  private def modifierExprs(using Quotes): Seq[(Modifiers, Expr[Modifiers])] = Seq(
    Modifiers.Bold       -> '{ Modifiers.Bold },
    Modifiers.Dim        -> '{ Modifiers.Dim },
    Modifiers.Italic     -> '{ Modifiers.Italic },
    Modifiers.Underline  -> '{ Modifiers.Underline },
    Modifiers.Blink      -> '{ Modifiers.Blink },
    Modifiers.RapidBlink -> '{ Modifiers.RapidBlink },
    Modifiers.Reverse    -> '{ Modifiers.Reverse },
    Modifiers.Hidden     -> '{ Modifiers.Hidden },
    Modifiers.CrossedOut -> '{ Modifiers.CrossedOut },
  )

  /** One arm per [[Color]] case, so a colour added later fails this file at compile time. */
  private def encodeColor(color: Color)(using Quotes): Expr[Color] =
    color match
      case Color.Rgb(r, g, b)   => '{ Color.Rgb(${ Expr(r) }, ${ Expr(g) }, ${ Expr(b) }) }
      case Color.Indexed(index) => '{ Color.Indexed(${ Expr(index) }) }
      case Color.Reset          => '{ Color.Reset }
      case Color.Black          => '{ Color.Black }
      case Color.Red            => '{ Color.Red }
      case Color.Green          => '{ Color.Green }
      case Color.Yellow         => '{ Color.Yellow }
      case Color.Blue           => '{ Color.Blue }
      case Color.Magenta        => '{ Color.Magenta }
      case Color.Cyan           => '{ Color.Cyan }
      case Color.White          => '{ Color.White }
      case Color.BrightBlack    => '{ Color.BrightBlack }
      case Color.BrightRed      => '{ Color.BrightRed }
      case Color.BrightGreen    => '{ Color.BrightGreen }
      case Color.BrightYellow   => '{ Color.BrightYellow }
      case Color.BrightBlue     => '{ Color.BrightBlue }
      case Color.BrightMagenta  => '{ Color.BrightMagenta }
      case Color.BrightCyan     => '{ Color.BrightCyan }
      case Color.BrightWhite    => '{ Color.BrightWhite }
