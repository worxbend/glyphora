package io.worxbend.tui.macros

import scala.annotation.implicitNotFound
import scala.compiletime.{constValueTuple, summonAll}
import scala.deriving.Mirror
import scala.util.control.NonFatal

/** How a value becomes a compact line of text and comes back again — the typeclass behind persisted signals.
  *
  * The text form is a stream of length-prefixed *atoms*, `<length>:<text>`, with no quoting or escaping anywhere: a
  * `String` is one atom, a number is one atom holding its decimal spelling, a case class is its fields' encodings one
  * after another (the field count is known from the type, so nothing frames it), an `Option` is a one-character atom
  * followed by the value when present, a collection is its size followed by its elements, and an enum or sealed trait
  * is the case name followed by that case's fields. Any string can therefore be carried verbatim, decoding is one left
  * to right pass with no backtracking, and a file truncated or edited by hand fails with a message rather than an
  * exception or a half-read value. Collection decoding has an input-sized expansion budget plus 1024 elements (shared
  * by nested collections), including for custom codecs or empty products that consume no text. It is a storage format,
  * not a wire or interchange format.
  *
  * The text [[encode]] produces starts with a version tag, `@<version>;`, and [[decode]] reads it back: a codec's
  * [[version]] is 1 unless it was built with [[versioned]], whose migration hook reads an older version's text into
  * today's type — `Codec.derived[Prefs].versioned(2) { case 1 => Codec.readAs[PrefsV1](old => Prefs(...)) }`. Text with
  * no tag, which is what a pre-tag release wrote, is version 1; no untagged text can start with `@`, because every atom
  * starts with a digit. A version the codec cannot read decodes as a `Left`, which
  * [Persisted](https://worxbend.github.io/glyphora/api/runtime/io/worxbend/tui/runtime/Persisted$.html) in
  * `tui-runtime` treats as "start from the initial value". The tag is written once, at the top: a nested value carries
  * none.
  *
  * Instances for the primitives (`BigInt` and `BigDecimal` included), `Option`, the immutable collections and `Map` are
  * in the companion, and so is [[Codec.derived]], which hands any case class, enum or sealed hierarchy the codec
  * [[deriveCodec]] builds — so a `Codec[Settings]` is summoned without a declaration, nested types included. A type of
  * your own that is none of those, or that wants a different text form, joins by declaring a `given Codec[YourType]`
  * next to it, usually through [[Codec.atom]]; a given in lexical scope wins over the derivation.
  *
  * Pure and thread-agnostic: `write` and `read` touch only their arguments, so an instance may be shared and called
  * from any thread — a persisted signal encodes on the render thread and writes the text on a worker.
  */
@implicitNotFound(
  "no Codec is defined for ${A}. String, Char, Byte, Short, Int, Long, Float, Double, BigInt, BigDecimal, Boolean, " +
    "Option, Seq, List, Vector, Set and Map of those, and " +
    "any case class, enum or sealed hierarchy over them, are supported out of the box; declare a `given Codec[${A}]` " +
    "through Codec.atom next to your own type to teach the derivation about it."
)
trait Codec[A]:

  /** Appends the encoding of `value` to `out`. */
  def write(value: A, out: StringBuilder): Unit

  /** Reads one value from the reader's current position, advancing it past what was consumed. */
  def read(in: Codec.Reader): Either[String, A]

  /** The version of the text form this codec writes, carried in [[encode]]'s tag. 1 unless built with [[versioned]].
    */
  def version: Int = 1

  /** Reads text written at `older`, a version other than [[version]], from the reader's position — the migration hook
    * [[versioned]] fills in. The default knows no other version.
    */
  def readVersion(older: Int, in: Codec.Reader): Either[String, A] =
    val _ = in
    Left(s"the text is version $older and this codec reads version $version")

  /** Whether a [[versioned]] layer declared that this codec reads text written at `written`: its `current` version or
    * one its migrations cover. A plain codec declares nothing — its implicit version 1 is not a promise about older
    * text — so this is `false`. A stacked [[versioned]] asks it to hand a version to the layer that owns it, keeping
    * that layer's own decode error instead of rewording every failure as an unknown version.
    */
  private[macros] def declaresVersion(written: Int): Boolean =
    val _ = written
    false

  /** This codec at `current`, reading the older versions `migrate` covers: each case maps an older version to how its
    * text is read into an `A`, usually [[Codec.readAs]] over the codec of the type as it was then. Writes stay this
    * codec's. A version neither `current` nor in `migrate` is read by the wrapped codec when that codec can, so a
    * second [[versioned]] keeps the older migrations; a miss there is still a `Left` naming this codec's version.
    */
  final def versioned(current: Int)(migrate: PartialFunction[Int, Codec.Reader => Either[String, A]]): Codec[A] =
    val underlying = this
    new Codec[A]:
      override def version: Int                                                 = current
      def write(value: A, out: StringBuilder): Unit                             = underlying.write(value, out)
      def read(in: Codec.Reader): Either[String, A]                             = underlying.read(in)
      override private[macros] def declaresVersion(written: Int): Boolean       =
        written == current || migrate.isDefinedAt(written) || underlying.declaresVersion(written)
      override def readVersion(older: Int, in: Codec.Reader): Either[String, A] =
        migrate.lift(older) match
          case Some(read)                                => read(in)
          case None if underlying.declaresVersion(older) =>
            if older == underlying.version then underlying.read(in) else underlying.readVersion(older, in)
          case None                                      =>
            // A hand-written `readVersion` override declares nothing, so it still gets its chance; only a miss there
            // is reported as this codec's version.
            underlying.readVersion(older, in) match
              case hit @ Right(_) => hit
              case Left(_)        => super.readVersion(older, in)

  /** The whole text form of `value`, behind its version tag. */
  final def encode(value: A): String =
    val out = StringBuilder()
    out.append('@').append(version).append(';')
    write(value, out)
    out.result()

  /** Decodes text produced by [[encode]] — at this codec's [[version]], at an older one through [[readVersion]], or
    * untagged as version 1. Trailing text after the value is an error: the file holds one value.
    */
  final def decode(text: String): Either[String, A] =
    val in = Codec.Reader(text)
    in.versionTag().flatMap { tagged =>
      val written = tagged.getOrElse(1)
      val value   = if written == version then read(in) else readVersion(written, in)
      value.flatMap { decoded =>
        if in.atEnd then Right(decoded) else Left(s"unexpected text after the value at offset ${in.position}")
      }
    }

object Codec:

  /** Maximum nesting depth allowed when decoding recursive ADTs, options, and collections. */
  private[macros] val MaxDepth: Int = 128

  /** A cursor over the text being decoded. One reader belongs to one `decode` call and is used on that thread only. */
  final class Reader(text: String):
    private var offset: Int      = 0
    private var depth: Int       = 0
    // Bound expansion even for a user codec/product that consumes no atoms per element. The small allowance keeps
    // ordinary collections of singleton/empty products readable without allowing a tiny header to allocate billions.
    private var itemBudget: Long = text.length.toLong + 1024L

    private[macros] def nested[A](body: => Either[String, A]): Either[String, A] =
      if depth >= MaxDepth then Left(s"nesting depth exceeds limit of $MaxDepth")
      else
        depth += 1
        try body
        finally depth -= 1

    private[macros] def admitItems(size: Int): Either[String, Unit] =
      if size.toLong > itemBudget then Left("collection size exceeds the input's decoding budget")
      else
        itemBudget -= size.toLong
        Right(())

    def position: Int  = offset
    def atEnd: Boolean = offset >= text.length

    /** The `@<version>;` tag at the reader's position, consumed — `None` when the text has none, which is the format
      * written before the tag existed.
      */
    def versionTag(): Either[String, Option[Int]] =
      if offset >= text.length || text.charAt(offset) != '@' then Right(None)
      else
        val semicolon = text.indexOf(';', offset)
        if semicolon < 0 then Left(s"version tag at offset $offset is not closed with ';'")
        else
          text.slice(offset + 1, semicolon).toIntOption match
            case Some(version) =>
              offset = semicolon + 1
              Right(Some(version))
            case None          => Left(s"expected a version number at offset ${offset + 1}")

    /** The next `<length>:<text>` atom, or why there is none. */
    def atom(): Either[String, String] =
      val colon = text.indexOf(':', offset)
      if colon < 0 then Left(s"expected a length-prefixed value at offset $offset, found end of input")
      else
        parseIntSlice(offset, colon) match
          case Some(length) if length < 0                        =>
            Left(s"expected a non-negative length at offset $offset, found $length")
          case Some(length) if length <= text.length - colon - 1 =>
            val payload = text.slice(colon + 1, colon + 1 + length)
            offset = colon + 1 + length
            Right(payload)
          case Some(_)                                           =>
            Left(s"value at offset $offset claims more text than remains (truncated input?)")
          case None                                              =>
            Left(s"expected a length at offset $offset, found '${text.slice(offset, colon)}'")

    private def parseIntSlice(start: Int, end: Int): Option[Int] =
      if start >= end then None
      else
        try Some(java.lang.Integer.parseInt(text, start, end, 10))
        catch case _: NumberFormatException => None

  private def writeAtom(payload: String, out: StringBuilder): Unit =
    out.append(payload.length).append(':').append(payload)

  /** A codec for a type whose whole encoding is one atom — the way an application teaches the derivation about one of
    * its own types: `given Codec[Email] = Codec.atom[Email](_.value, Email.parse)`.
    */
  def atom[A](show: A => String, parse: String => Either[String, A]): Codec[A] =
    new Codec[A]:
      def write(value: A, out: StringBuilder): Unit = writeAtom(show(value), out)
      def read(in: Codec.Reader): Either[String, A] = in.atom().flatMap(parse)

  /** A migration step for [[Codec.versioned]]: read the text with the codec of `Old` — the type as it was at that
    * version, kept around (or re-declared) for exactly this — and turn it into today's value with `upgrade`.
    */
  def readAs[Old](using old: Codec[Old]): ReadAs[Old] = ReadAs(old)

  /** The second half of [[readAs]]: `Codec.readAs[PrefsV1](old => Prefs(old.theme, old.width, sidebar = true))`. */
  final class ReadAs[Old](old: Codec[Old]):
    def apply[A](upgrade: Old => A): Reader => Either[String, A] =
      in => old.read(in).flatMap(decoded => constructed(upgrade(decoded)))

  private def parsed[A](name: String)(parse: String => Option[A]): Codec[A] =
    atom[A](_.toString, raw => parse(raw).toRight(s"'$raw' is not $name"))

  given string: Codec[String]   = atom[String](identity, Right(_))
  given int: Codec[Int]         = parsed("a whole number")(_.toIntOption)
  given long: Codec[Long]       = parsed("a whole number")(_.toLongOption)
  given double: Codec[Double]   = parsed("a number")(_.toDoubleOption)
  given boolean: Codec[Boolean] = parsed("true/false")(_.toBooleanOption)
  given byte: Codec[Byte]       = parsed("a whole number from -128 to 127")(_.toByteOption)
  given short: Codec[Short]     = parsed("a whole number from -32768 to 32767")(_.toShortOption)
  given float: Codec[Float]     = parsed("a number")(_.toFloatOption)
  given bigInt: Codec[BigInt]   = parsed("a whole number")(raw => decimal(BigInt(raw)))

  given bigDecimal: Codec[BigDecimal] = parsed("a number")(raw => decimal(BigDecimal(raw)))

  // A `Char` is one UTF-16 unit, and the atom frame counts UTF-16 units too, so `length` here is wire framing, not
  // display width.
  given char: Codec[Char] =
    atom[Char](
      _.toString,
      raw => if raw.length == 1 then Right(raw.charAt(0)) else Left(s"'$raw' is not one character"),
    )

  // `BigInt`/`BigDecimal` have no `toXOption`; their parsers signal bad text only by throwing this.
  private def decimal[A](parse: => A): Option[A] =
    try Some(parse)
    catch case _: NumberFormatException => None

  given option[A](using inner: Codec[A]): Codec[Option[A]] =
    new Codec[Option[A]]:
      def write(value: Option[A], out: StringBuilder): Unit =
        value match
          case Some(a) =>
            writeAtom("s", out)
            inner.write(a, out)
          case None    => writeAtom("n", out)
      def read(in: Codec.Reader): Either[String, Option[A]] =
        in.nested {
          in.atom().flatMap {
            case "s"   => inner.read(in).map(Some(_))
            case "n"   => Right(None)
            case other => Left(s"expected an Option marker, found '$other'")
          }
        }

  private def collection[A, C <: Iterable[A]](
      inner: Codec[A],
      newBuilder: () => scala.collection.mutable.Builder[A, C],
  ): Codec[C] =
    new Codec[C]:
      def write(value: C, out: StringBuilder): Unit =
        writeAtom(value.size.toString, out)
        value.foreach(inner.write(_, out))
      def read(in: Codec.Reader): Either[String, C] =
        in.nested {
          in.atom().flatMap(_.toIntOption.filter(_ >= 0).toRight("expected a collection size")).flatMap { size =>
            in.admitItems(size).flatMap { _ =>
              val items = newBuilder()
              var error = Option.empty[String]
              var index = 0
              while error.isEmpty && index < size do
                inner.read(in) match
                  case Right(item) => items += item
                  case Left(why)   => error = Some(why)
                index += 1
              error.toLeft(items.result())
            }
          }
        }

  given seq[A](using inner: Codec[A]): Codec[Seq[A]]       = collection(inner, () => Vector.newBuilder[A])
  given list[A](using inner: Codec[A]): Codec[List[A]]     = collection(inner, () => List.newBuilder[A])
  given vector[A](using inner: Codec[A]): Codec[Vector[A]] = collection(inner, () => Vector.newBuilder[A])
  given set[A](using inner: Codec[A]): Codec[Set[A]]       = collection(inner, () => Set.newBuilder[A])

  /** A `Map` is a collection of key/value pairs: its size, then each key followed by its value. */
  given map[K, V](using key: Codec[K], value: Codec[V]): Codec[Map[K, V]] =
    collection[(K, V), Map[K, V]](pair(key, value), () => Map.newBuilder[K, V])

  private def pair[K, V](key: Codec[K], value: Codec[V]): Codec[(K, V)] =
    new Codec[(K, V)]:
      def write(entry: (K, V), out: StringBuilder): Unit =
        key.write(entry._1, out)
        value.write(entry._2, out)
      def read(in: Codec.Reader): Either[String, (K, V)] =
        key.read(in).flatMap(k => value.read(in).map(k -> _))

  /** [[deriveCodec]] as a given, so a case class, enum or sealed hierarchy needs no declaration to be persisted and the
    * derivation reaches nested types through the ordinary `Codec[Seq[Inner]]` search. The hand-written instances above
    * are more specific than this one, so `Option`, `List` and the other sealed standard types keep theirs; a `given` an
    * application declares in lexical scope is found before the implicit scope and wins too.
    */
  inline given derived[A](using mirror: Mirror.Of[A]): Codec[A] = deriveCodec[A]

  /** The codec of a product type whose fields are encoded one after another by `fields`, in declaration order. Shared
    * by every [[deriveCodec]] call site rather than inlined into each, so the program holds one copy of the loop.
    */
  def product[A](fields: List[Codec[?]], fromProduct: Product => A): Codec[A] =
    lazyProduct(fields, fromProduct)

  /** By-name counterpart of [[product]], used by [[deriveCodec]] so recursive ADTs tie the knot lazily without
    * overflowing the stack when a `given` is initialized.
    */
  def lazyProduct[A](fields: => List[Codec[?]], fromProduct: Product => A): Codec[A] =
    new Codec[A]:
      private lazy val fieldCodecs: IndexedSeq[Codec[Any]] =
        // each codec was summoned for exactly the field type at this position, which `Codec[?]` has erased
        fields.iterator.map(_.asInstanceOf[Codec[Any]]).toIndexedSeq // scalafix:ok DisableSyntax; erased per-field type

      def write(value: A, out: StringBuilder): Unit =
        // a `Mirror.ProductOf[A]` exists only for case classes and singleton cases, every one of which is a `Product`;
        // the mirror does not state that bound to the compiler, so it is restated here
        val product = value.asInstanceOf[Product] // scalafix:ok DisableSyntax; mirrored products are Products
        val codecs  = fieldCodecs
        var index   = 0
        while index < codecs.length do
          codecs(index).write(product.productElement(index), out)
          index += 1
      def read(in: Codec.Reader): Either[String, A] =
        in.nested {
          val codecs = fieldCodecs
          val values = Array.ofDim[Any](codecs.length)
          var error  = Option.empty[String]
          var index  = 0
          while error.isEmpty && index < codecs.length do
            codecs(index).read(in) match
              case Right(value) => values(index) = value
              case Left(why)    => error = Some(why)
            index += 1
          error.toLeft(()).flatMap(_ => constructed(fromProduct(Tuple.fromArray(values))))
        }

  // A case class may reject its fields in its constructor (`require`); a hand-edited file can violate that, and the
  // contract is a message for such a file, not an exception.
  private def constructed[A](build: => A): Either[String, A] =
    try Right(build)
    catch
      case NonFatal(rejected) =>
        Left(s"invalid value: ${Option(rejected.getMessage).getOrElse(rejected.getClass.getName)}")

  /** The codec of a sum type: the case's name as one atom, then the case's own encoding. `ordinal` is the mirror's. */
  def sum[A](labels: List[String], cases: List[Codec[?]], ordinal: A => Int): Codec[A] =
    require(labels.sizeIs == cases.size, s"sum codec labels (${labels.size}) and cases (${cases.size}) must match")
    lazySum(labels, cases, ordinal)

  /** By-name counterpart of [[sum]], used by [[deriveCodec]] so recursive ADTs do not overflow on initialization. */
  def lazySum[A](labels: List[String], cases: => List[Codec[?]], ordinal: A => Int): Codec[A] =
    val labelSeq = labels.toIndexedSeq
    val allowed  = labelSeq.mkString(", ")
    require(
      labelSeq.distinct.sizeIs == labelSeq.length,
      s"sum codec labels must be distinct, found duplicate(s) in $allowed",
    )
    new Codec[A]:
      private lazy val caseSeq: IndexedSeq[Codec[A]]  =
        val resolved = cases
        require(
          labelSeq.length == resolved.size,
          s"sum codec labels (${labelSeq.length}) and cases (${resolved.size}) must match",
        )
        // every case is a subtype of A, so a value its codec writes/reads is an A
        resolved.iterator.map(_.asInstanceOf[Codec[A]]).toIndexedSeq // scalafix:ok DisableSyntax; case type erased
      private lazy val byLabel: Map[String, Codec[A]] = labelSeq.iterator.zip(caseSeq.iterator).toMap

      def write(value: A, out: StringBuilder): Unit =
        val index = ordinal(value)
        writeAtom(labelSeq(index), out)
        caseSeq(index).write(value, out)
      def read(in: Codec.Reader): Either[String, A] =
        in.nested {
          in.atom().flatMap { label =>
            byLabel.get(label) match
              case None        => Left(s"'$label' is not a case of this type (expected one of $allowed)")
              case Some(codec) => codec.read(in)
          }
        }

/** Derives a [[Codec]] for a case class, an enum or a sealed hierarchy at compile time through its `Mirror`.
  *
  * Each field, and each case of a sum, summons its own `Codec` — a hand-written given where there is one, and otherwise
  * [[Codec.derived]], which is this derivation again — so a nested case class or an enum field needs no declaration of
  * its own. A field type with neither is a compile error naming the type, never a runtime failure, and nothing here
  * reads a class at runtime: a native image needs no reflection configuration for the derived types.
  */
inline def deriveCodec[A](using mirror: Mirror.Of[A]): Codec[A] =
  inline mirror match
    case sum: Mirror.SumOf[A]         =>
      Codec.lazySum[A](
        constValueTuple[sum.MirroredElemLabels].toList.map(_.toString),
        CodecDerivation.codecs[sum.MirroredElemTypes],
        sum.ordinal,
      )
    case product: Mirror.ProductOf[A] =>
      Codec.lazyProduct[A](CodecDerivation.codecs[product.MirroredElemTypes], product.fromProduct)

private[macros] object CodecDerivation:

  /** One codec per element type of the tuple, in order, each summoned at the call site so a given declared there wins.
    *
    * `summonAll` is one stdlib macro over the whole tuple, not an inline step per field, so a wide case class does not
    * spend the caller's `-Xmax-inlines` budget (see `deriveForm`). `productIterator` rather than `toList` for the
    * two-element-union erasure reason written out on `FormFieldType.ofEnum`.
    */
  inline def codecs[T <: Tuple]: List[Codec[?]] =
    summonAll[Tuple.Map[T, Codec]].productIterator.toList.map { case codec: Codec[?] => codec }
