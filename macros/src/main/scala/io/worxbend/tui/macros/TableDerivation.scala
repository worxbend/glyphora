package io.worxbend.tui.macros

import java.time.{Duration, LocalDate, LocalDateTime, LocalTime}

import scala.annotation.implicitNotFound
import scala.deriving.Mirror
import scala.quoted.*

/** Horizontal alignment of a derived table column's header and body cells. */
enum TableColumnAlign:
  case Left, Center, Right

/** How a field of type `A` is formatted, aligned, and sorted inside a derived [[TableSpec]].
  *
  * [[deriveTable]] summons one of these for every case-class field at compile time. Extend support for your own types
  * by declaring a `given TableCellType[YourType]` in the type's companion object.
  *
  * Pure and thread-agnostic: `format` and `compare` must not block or mutate shared state.
  */
@implicitNotFound(
  "deriveTable: no TableCellType is defined for type ${A}. Out of the box String, Int, Long, Double, BigDecimal, " +
    "Boolean, java.time.LocalDate, LocalTime, LocalDateTime, Duration, and Option of those are supported; define a " +
    "`given TableCellType[${A}]` in its companion object to support it."
)
trait TableCellType[A]:
  def format(value: A): String
  def align: TableColumnAlign
  def compare(a: A, b: A): Int

object TableCellType:

  /** Builds a [[TableCellType]] from alignment, formatter, and total-order comparator. */
  def apply[A](alignment: TableColumnAlign)(fmt: A => String)(cmp: (A, A) => Int): TableCellType[A] =
    new TableCellType[A]:
      def format(value: A): String = fmt(value)
      def align: TableColumnAlign  = alignment
      def compare(a: A, b: A): Int = cmp(a, b)

  given string: TableCellType[String] =
    apply[String](TableColumnAlign.Left)(identity)(_.compareToIgnoreCase(_))

  given int: TableCellType[Int] =
    apply[Int](TableColumnAlign.Right)(_.toString)(java.lang.Integer.compare)

  given long: TableCellType[Long] =
    apply[Long](TableColumnAlign.Right)(_.toString)(java.lang.Long.compare)

  given double: TableCellType[Double] =
    apply[Double](TableColumnAlign.Right)(_.toString)(java.lang.Double.compare)

  given bigDecimal: TableCellType[BigDecimal] =
    apply[BigDecimal](TableColumnAlign.Right)(_.toString)((a, b) => a.compare(b))

  given boolean: TableCellType[Boolean] =
    apply[Boolean](TableColumnAlign.Center)(_.toString)(java.lang.Boolean.compare)

  given localDate: TableCellType[LocalDate] =
    apply[LocalDate](TableColumnAlign.Left)(_.toString)(_.compareTo(_))

  given localTime: TableCellType[LocalTime] =
    apply[LocalTime](TableColumnAlign.Left)(_.toString)(_.compareTo(_))

  given localDateTime: TableCellType[LocalDateTime] =
    apply[LocalDateTime](TableColumnAlign.Left)(_.toString)(_.compareTo(_))

  given duration: TableCellType[Duration] =
    apply[Duration](TableColumnAlign.Right)(_.toString)(_.compareTo(_))

  /** Formats `None` as `""` and orders `None` before `Some(_)`, delegating `(Some, Some)` to `inner`. */
  given option[A](using inner: TableCellType[A]): TableCellType[Option[A]] =
    apply[Option[A]](inner.align)(_.fold("")(inner.format)) {
      case (None, None)       => 0
      case (None, Some(_))    => -1
      case (Some(_), None)    => 1
      case (Some(x), Some(y)) => inner.compare(x, y)
    }

/** One column of a compile-time-derived table description for row type `A`. */
final case class TableColumnSpec[A](
    fieldName: String,
    header: String,
    align: TableColumnAlign,
    format: A => String,
    compare: (A, A) => Int,
)

/** Compile-time-derived column layout, formatting, alignment, and typed sorting for rows of type `A`.
  *
  * Built by [[deriveTable]] with zero runtime reflection. Immutable: [[rename]] and [[hide]] return updated copies.
  */
final class TableSpec[A] private[macros] (val columns: Seq[TableColumnSpec[A]]):

  /** Returns a copy with the column for `fieldName` showing `header`. No-op if `fieldName` is absent or hidden. */
  def rename(fieldName: String, header: String): TableSpec[A] =
    new TableSpec(columns.map(col => if col.fieldName == fieldName then col.copy(header = header) else col))

  /** Returns a copy with the column for `fieldName` omitted. No-op if `fieldName` is absent or already hidden. */
  def hide(fieldName: String): TableSpec[A] =
    new TableSpec(columns.filterNot(_.fieldName == fieldName))

object TableSpec:

  /** Constructs a [[TableSpec]] from pre-built column definitions. */
  private[macros] def ofColumns[A](columns: Seq[TableColumnSpec[A]]): TableSpec[A] =
    new TableSpec(columns.toVector)

  /** Converts a camelCase or snake_case field name into a human-readable header (e.g. `firstName` -> `First Name`,
    * `userID` -> `User ID`, `created_at` -> `Created At`). Uses no `String.substring`.
    */
  def humanize(fieldName: String): String =
    if fieldName.isEmpty then ""
    else
      val words  = Vector.newBuilder[String]
      val cur    = StringBuilder()
      val length = fieldName.length
      var i      = 0
      while i < length do
        val ch = fieldName.charAt(i)
        if ch == '_' then
          if cur.nonEmpty then
            words += cur.result()
            cur.clear()
        else
          val prev     = if i > 0 then fieldName.charAt(i - 1) else '\u0000'
          val next     = if i + 1 < length then fieldName.charAt(i + 1) else '\u0000'
          val boundary =
            cur.nonEmpty && (
              (prev.isLower || prev.isDigit) && ch.isUpper ||
                prev.isUpper && ch.isUpper && next.isLower
            )
          if boundary then
            words += cur.result()
            cur.clear()
          cur.append(ch)
        i += 1
      if cur.nonEmpty then words += cur.result()
      words.result().map(capitalize).mkString(" ")

  private def capitalize(word: String): String =
    if word.isEmpty then word
    else word.charAt(0).toUpper.toString + word.drop(1)

/** Derives a [[TableSpec]] for a product type (typically a case class) at compile time using `Mirror.ProductOf` and
  * typed field selectors — zero runtime reflection and zero casts.
  *
  * Field names are humanized into headers via [[TableSpec.humanize]]. Each field's type must have a [[TableCellType]]
  * instance in scope; a missing instance fails compilation naming both the field and its type.
  */
inline def deriveTable[A](using m: Mirror.ProductOf[A]): TableSpec[A] =
  ${ TableDerivationMacro.deriveImpl[A]('m) }

private[macros] object TableDerivationMacro:

  def makeColumn[A, V](
      fieldName: String,
      header: String,
      get: A => V,
      cellType: TableCellType[V],
  ): TableColumnSpec[A] =
    TableColumnSpec(
      fieldName = fieldName,
      header = header,
      align = cellType.align,
      format = row => cellType.format(get(row)),
      compare = (a, b) => cellType.compare(get(a), get(b)),
    )

  def deriveImpl[A: Type](mirrorExpr: Expr[Mirror.ProductOf[A]])(using Quotes): Expr[TableSpec[A]] =
    import quotes.reflect.*

    val _      = mirrorExpr
    val target = TypeRepr.of[A].dealias

    val mirrorType = mirrorExpr.asTerm.tpe.widen
    val labelsType = lookupTypeMember(mirrorType, "MirroredElemLabels")
    val typesType  = lookupTypeMember(mirrorType, "MirroredElemTypes")

    val labels = extractStringTuple(labelsType)
    val types  = extractTupleTypes(typesType)

    if labels.size != types.size then
      report.errorAndAbort(
        s"deriveTable: mismatched mirror labels (${labels.size}) and field types (${types.size}) for ${target.show}"
      )

    val columnExprs = labels.zip(types).map { case (fieldName, fieldType) =>
      fieldType.asType match
        case '[v] =>
          val cellTypeExpr = Expr.summon[TableCellType[v]].getOrElse {
            report.errorAndAbort(
              s"deriveTable: no TableCellType is defined for field '$fieldName' of type ${fieldType.show}. " +
                s"Define a `given TableCellType[${fieldType.show}]` in its companion object."
            )
          }
          val getterExpr   = '{ (row: A) =>
            ${
              val rowRef                             = 'row.asTerm
              val owner                              = target.typeSymbol
              def isAccessible(sym: Symbol): Boolean =
                sym != Symbol.noSymbol && !sym.flags.is(Flags.Private) && !sym.flags.is(Flags.Protected)

              val methodSym = owner.methodMember(fieldName).find(sym => isAccessible(sym) && sym.paramSymss.isEmpty)
              val sym       = methodSym
                .orElse(Some(owner.fieldMember(fieldName)).filter(isAccessible))
                .getOrElse {
                  report.errorAndAbort(
                    s"deriveTable: cannot access public zero-arg member '$fieldName' on ${target.show}"
                  )
                }
              val select    = Select(rowRef, sym)
              if !(select.tpe <:< fieldType) then
                report.errorAndAbort(
                  s"deriveTable: field '$fieldName' on ${target.show} has type ${select.tpe.show}, " +
                    s"expected ${fieldType.show}"
                )
              select.asExprOf[v]
            }
          }
          val header       = TableSpec.humanize(fieldName)
          '{
            makeColumn[A, v](
              ${ Expr(fieldName) },
              ${ Expr(header) },
              $getterExpr,
              $cellTypeExpr,
            )
          }
    }

    '{ TableSpec.ofColumns[A](${ Expr.ofSeq(columnExprs) }) }

  private def lookupTypeMember(using Quotes)(tpe: quotes.reflect.TypeRepr, name: String): quotes.reflect.TypeRepr =
    import quotes.reflect.*
    tpe.dealias match
      case Refinement(_, `name`, TypeBounds(lo, hi)) if lo =:= hi => lo.dealias
      case Refinement(parent, _, _)                               => lookupTypeMember(parent, name)
      case other                                                  =>
        val sym = other.typeSymbol.typeMember(name)
        if sym == Symbol.noSymbol then
          report.errorAndAbort(s"deriveTable: Mirror does not expose type member '$name' (${tpe.show})")
        other.memberType(sym).dealias

  private def extractTupleTypes(using Quotes)(tpe: quotes.reflect.TypeRepr): List[quotes.reflect.TypeRepr] =
    import quotes.reflect.*
    tpe.dealias.asType match
      case '[head *: tail] => TypeRepr.of[head] :: extractTupleTypes(TypeRepr.of[tail])
      case '[EmptyTuple]   => Nil
      case _               =>
        report.errorAndAbort(s"deriveTable: expected a tuple type in Mirror, got ${tpe.show}")

  private def extractStringTuple(using Quotes)(tpe: quotes.reflect.TypeRepr): List[String] =
    import quotes.reflect.*
    extractTupleTypes(tpe).map {
      case ConstantType(StringConstant(value)) => value
      case other                               =>
        report.errorAndAbort(s"deriveTable: expected string literal field label, got ${other.show}")
    }
