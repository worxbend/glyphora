package io.worxbend.tui.examples.weather

/** A minimal JSON value model, parsed with an index-threaded recursive-descent reader (no shared mutable state). Just
  * enough to read the flat response shapes returned by the Open-Meteo APIs, without pulling in a JSON library
  * dependency for a single example app.
  */
enum Json:
  case JObject(fields: Map[String, Json])
  case JArray(items: Vector[Json])
  case JString(value: String)
  case JNumber(value: Double)
  case JBool(value: Boolean)
  case JNull

/** The parser. Threads an index through the input rather than slicing it, so no intermediate strings are allocated.
  *
  * ==Why this file is exempt from the `String.substring` ban==
  *
  * CI rejects `.substring(` everywhere in main sources except `core/CharWidth.scala`, because in a terminal UI a
  * character index is almost never the index you want: an emoji, a CJK ideograph or a combining mark occupies a
  * different number of *columns* than it does `Char`s, so cutting a string by `Char` index tears glyphs in half and
  * misaligns every border to its right. `CharWidth` exists so that all display-width and truncation arithmetic goes
  * through one grapheme-aware implementation.
  *
  * None of that applies here. The three `substring` calls below index a JSON wire format, whose structural syntax —
  * `{`, `[`, `"`, digits, `true`/`false`/`null`, and the four hex digits of a `\uXXXX` escape — is ASCII by
  * specification, one `Char` per character, and is never drawn on screen. They are byte-offset arithmetic on a
  * protocol, not display-width arithmetic on text. The workflow lists this file by name alongside `CharWidth.scala` for
  * exactly that reason; any *new* `substring` in this file needs the same justification or it does not belong.
  */
object Json:
  import scala.annotation.tailrec

  def parse(input: String): Either[String, Json] =
    parseValue(input, 0, 0).flatMap { case (value, afterValue) =>
      val trailing = skipWhitespace(input, afterValue)
      if trailing == input.length then Right(value) else Left(s"unexpected trailing content at offset $trailing")
    }

  extension (json: Json)
    def field(name: String): Option[Json] = json match
      case JObject(fields) => fields.get(name)
      case _               => None

    def asString: Option[String] = json match
      case JString(value) => Some(value)
      case _              => None

    def asDouble: Option[Double] = json match
      case JNumber(value) => Some(value)
      case _              => None

    def asInt: Option[Int] = asDouble.map(_.toInt)

    def asBool: Option[Boolean] = json match
      case JBool(value) => Some(value)
      case _            => None

    def asArray: Option[Vector[Json]] = json match
      case JArray(items) => Some(items)
      case _             => None

  /** How many arrays and objects may nest. The reader recurses once per level, and a body is untrusted wire data: past
    * this bound it answers `Left` rather than letting a `StackOverflowError` escape the `Either`.
    */
  private val MaxDepth = 512

  private def parseValue(s: String, i: Int, depth: Int): Either[String, (Json, Int)] =
    val p = skipWhitespace(s, i)
    if p >= s.length then Left(s"unexpected end of input at offset $p")
    else if depth > MaxDepth then Left(s"nesting deeper than $MaxDepth at offset $p")
    else
      s.charAt(p) match
        case '{'                   => parseObject(s, p, depth + 1)
        case '['                   => parseArray(s, p, depth + 1)
        case '"'                   => parseString(s, p).map { case (value, next) => (JString(value), next) }
        case 't'                   => parseLiteral(s, p, "true", JBool(true))
        case 'f'                   => parseLiteral(s, p, "false", JBool(false))
        case 'n'                   => parseLiteral(s, p, "null", JNull)
        case c if isNumberStart(c) => parseNumber(s, p)
        case c                     => Left(s"unexpected character '$c' at offset $p")

  private def parseObject(s: String, open: Int, depth: Int): Either[String, (Json, Int)] =
    def entry(acc: Map[String, Json], p: Int): Either[String, (Map[String, Json], Int)] =
      for
        (key, afterKey) <- parseString(s, p)
        colon = skipWhitespace(s, afterKey)
        _                 <- expect(s, colon, ':')
        (value, afterVal) <- parseValue(s, colon + 1, depth)
      yield (acc + (key -> value), afterVal)
    parseDelimited(s, open, '}', Map.empty, entry, JObject(_))

  private def parseArray(s: String, open: Int, depth: Int): Either[String, (Json, Int)] =
    def element(acc: Vector[Json], p: Int): Either[String, (Vector[Json], Int)] =
      parseValue(s, p, depth).map { case (value, next) => (acc :+ value, next) }
    parseDelimited(s, open, ']', Vector.empty, element, JArray(_))

  /** The shared skeleton of `parseObject` and `parseArray`: skip whitespace, parse one element, skip whitespace, then
    * either recurse past a ',' or finish on the closing delimiter. Only the delimiters, the accumulator, and the
    * per-element parse differ.
    */
  private def parseDelimited[A](
      s: String,
      open: Int,
      close: Char,
      empty: A,
      element: (A, Int) => Either[String, (A, Int)],
      finish: A => Json,
  ): Either[String, (Json, Int)] =
    // tail-recursive per element, so a long array costs no stack; only nesting recurses, and that is bounded
    @tailrec
    def loop(pos: Int, acc: A): Either[String, (Json, Int)] =
      val p = skipWhitespace(s, pos)
      if p < s.length && s.charAt(p) == close then Right((finish(acc), p + 1))
      else
        element(acc, p) match
          case Left(problem)               => Left(problem)
          case Right((next, afterElement)) =>
            val sep = skipWhitespace(s, afterElement)
            if sep < s.length && s.charAt(sep) == ',' then loop(sep + 1, next)
            else if sep < s.length && s.charAt(sep) == close then Right((finish(next), sep + 1))
            else Left(s"expected ',' or '$close' at offset $sep")
    loop(open + 1, empty)

  private def parseString(s: String, quote: Int): Either[String, (String, Int)] =
    if quote >= s.length || s.charAt(quote) != '"' then Left(s"expected string at offset $quote")
    else
      @tailrec
      def loop(pos: Int, acc: StringBuilder): Either[String, (String, Int)] =
        if pos >= s.length then Left("unterminated string")
        else
          s.charAt(pos) match
            case '"'  => Right((acc.toString, pos + 1))
            case '\\' =>
              if pos + 1 >= s.length then Left("dangling escape at end of string")
              else
                s.charAt(pos + 1) match
                  case '"'   => loop(pos + 2, acc.append('"'))
                  case '\\'  => loop(pos + 2, acc.append('\\'))
                  case '/'   => loop(pos + 2, acc.append('/'))
                  case 'b'   => loop(pos + 2, acc.append('\b'))
                  case 'f'   => loop(pos + 2, acc.append('\f'))
                  case 'n'   => loop(pos + 2, acc.append('\n'))
                  case 'r'   => loop(pos + 2, acc.append('\r'))
                  case 't'   => loop(pos + 2, acc.append('\t'))
                  case 'u'   =>
                    if pos + 6 > s.length then Left("truncated unicode escape")
                    else
                      val isFourHex =
                        (pos + 2 until pos + 6).forall { k =>
                          val ch = s.charAt(k)
                          (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F')
                        }
                      val codePoint =
                        // Offset arithmetic on ASCII, not display width — see the note on `object Json`. A `\u`
                        // escape is exactly four hex digits, so `pos + 2` to `pos + 6` is a fixed-size ASCII window.
                        if isFourHex then Some(Integer.parseInt(s.substring(pos + 2, pos + 6), 16))
                        else None
                      codePoint match
                        case Some(cp) => loop(pos + 6, acc.append(cp.toChar))
                        case None     => Left(s"invalid unicode escape at offset $pos")
                  case other => Left(s"invalid escape '\\$other' at offset $pos")
            case c    => loop(pos + 1, acc.append(c))
      loop(quote + 1, StringBuilder())

  private def parseNumber(s: String, start: Int): Either[String, (Json, Int)] =
    val end = numberEnd(s, start)
    // Offset arithmetic on ASCII, not display width — see the note on `object Json`. `numberEnd` stops at the first
    // character outside `-+.eE0-9`, all of which are one `Char` wide.
    s.substring(start, end).toDoubleOption match
      case Some(value) => Right((JNumber(value), end))
      case None        => Left(s"invalid number at offset $start")

  private def numberEnd(s: String, start: Int): Int =
    var i = start
    if i < s.length && s.charAt(i) == '-' then i += 1
    while i < s.length && (s.charAt(i).isDigit || "+-.eE".contains(s.charAt(i))) do i += 1
    i

  private def parseLiteral(s: String, start: Int, literal: String, value: Json): Either[String, (Json, Int)] =
    val end = start + literal.length
    // Offset arithmetic on ASCII, not display width — see the note on `object Json`. `literal` is only ever
    // `"true"`, `"false"` or `"null"`.
    if end <= s.length && s.substring(start, end) == literal then Right((value, end))
    else Left(s"expected '$literal' at offset $start")

  private def expect(s: String, pos: Int, ch: Char): Either[String, Unit] =
    if pos < s.length && s.charAt(pos) == ch then Right(()) else Left(s"expected '$ch' at offset $pos")

  private def isNumberStart(c: Char): Boolean = c == '-' || c.isDigit

  private def skipWhitespace(s: String, from: Int): Int =
    var i = from
    while i < s.length && s.charAt(i).isWhitespace do i += 1
    i
