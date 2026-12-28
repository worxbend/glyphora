package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Style}
import io.worxbend.tui.widgets.BorderType

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Locale
import scala.collection.mutable

/** Dynamic interaction state tested by stylesheet pseudo-classes (`:focus`, `:hover`, `:pressed`, `:disabled`). */
final case class SelectorState(
    focused: Boolean = false,
    hovered: Boolean = false,
    pressed: Boolean = false,
    disabled: Boolean = false,
)

object SelectorState:
  /** Neutral state with no pseudo-class active. */
  val None: SelectorState = SelectorState()

/** Lightweight metadata for an ancestor node used when matching descendant combinators (`#sidebar button`). */
final case class AncestorMeta(
    elementType: String,
    id: Option[String] = None,
    classes: Set[String] = Set.empty,
    state: SelectorState = SelectorState.None,
):
  private[dsl] val normalizedType: String         = Stylesheet.normalizeLower(elementType)
  private[dsl] val normalizedId: Option[String]   = Stylesheet.normalizeLowerOption(id)
  private[dsl] val normalizedClasses: Set[String] = Stylesheet.normalizeLowerSet(classes)

/** The merged style properties produced by [[Stylesheet.resolve]]. */
final case class ResolvedStyle(
    style: Style = Style.Default,
    frameStyle: Style = Style.Default,
    borderType: Option[BorderType] = None,
    opacity: Option[Double] = None,
    tint: Option[(Color, Double)] = None,
):
  /** True when no stylesheet rule contributed any property. */
  def isEmpty: Boolean =
    style == Style.Default &&
      frameStyle == Style.Default &&
      borderType.isEmpty &&
      opacity.isEmpty &&
      tint.isEmpty

object ResolvedStyle:
  /** Shared zero-allocation result returned when a stylesheet is empty or no rule matches. */
  val Empty: ResolvedStyle = ResolvedStyle()

/** Selector specificity ordered by `(idCount, classAndPseudoCount, typeCount, sourceOrder)`. */
final case class Specificity(
    ids: Int,
    classesAndPseudos: Int,
    types: Int,
    order: Int,
) extends Ordered[Specificity]:
  def compare(that: Specificity): Int =
    val byId = java.lang.Integer.compare(ids, that.ids)
    if byId != 0 then byId
    else
      val byClass = java.lang.Integer.compare(classesAndPseudos, that.classesAndPseudos)
      if byClass != 0 then byClass
      else
        val byType = java.lang.Integer.compare(types, that.types)
        if byType != 0 then byType
        else java.lang.Integer.compare(order, that.order)

/** A parsed TCSS-lite stylesheet supporting `$token` variables, comments, compound and descendant selectors,
  * pseudo-classes (`:focus`, `:hover`, `:pressed`, `:disabled`), specificity ordering, and bounded properties.
  *
  * Immutable and thread-safe; safe to share across frames or swap atomically on hot-reload.
  *
  * Property resolution is pure and memoizable. When [[isEmpty]] is true, [[resolve]] returns [[ResolvedStyle.Empty]]
  * with zero allocation.
  */
final class Stylesheet private (
    private val rules: Vector[Stylesheet.StyleRule],
    private val byId: Map[String, Vector[Stylesheet.StyleRule]],
    private val byClass: Map[String, Vector[Stylesheet.StyleRule]],
    private val byType: Map[String, Vector[Stylesheet.StyleRule]],
    private val universal: Vector[Stylesheet.StyleRule],
    val hasHoverRule: Boolean,
    val hasPressedRule: Boolean,
):
  /** True when this stylesheet contains no rules. */
  def isEmpty: Boolean = rules.isEmpty

  /** Number of compiled selector rules (after splitting comma-separated selector lists). */
  def ruleCount: Int = rules.size

  /** Resolves all matching rules for an element in ascending [[Specificity]] order.
    *
    * `ancestors` is ordered root-to-parent (outermost first, immediate parent last). Returns [[ResolvedStyle.Empty]]
    * without allocating when this stylesheet is empty or no rule matches.
    */
  def resolve(
      elementType: String,
      id: Option[String],
      classes: Set[String],
      ancestors: Seq[AncestorMeta],
      state: SelectorState,
  ): ResolvedStyle =
    if rules.isEmpty then ResolvedStyle.Empty
    else
      val lowerType = Stylesheet.normalizeLower(elementType)
      val lowerId   = Stylesheet.normalizeLowerOption(id)
      val lowerCls  = Stylesheet.normalizeLowerSet(classes)

      // Buckets are mutually exclusive by construction in compileRules and lowerCls deduplicates normalized names,
      // so each rule is considered at most once without a BitSet.
      var firstOrder = -1
      var matched    = Option.empty[mutable.ArrayBuffer[Stylesheet.StyleRule]]

      inline def consider(bucket: Vector[Stylesheet.StyleRule]): Unit =
        var i = 0
        val n = bucket.size
        while i < n do
          val rule = bucket(i)
          if rule.matches(lowerType, lowerId, lowerCls, ancestors, state) then
            if firstOrder < 0 then firstOrder = rule.specificity.order
            else
              val buf = matched match
                case Some(existing) => existing
                case None           =>
                  val created = new mutable.ArrayBuffer[Stylesheet.StyleRule](4)
                  created += rules(firstOrder)
                  matched = Some(created)
                  created
              buf += rule
          i += 1

      if byId.nonEmpty then
        lowerId match
          case Some(name) =>
            byId.get(name) match
              case Some(bucket) => consider(bucket)
              case None         => ()
          case None       => ()
      if byClass.nonEmpty && lowerCls.nonEmpty then
        if lowerCls.size == 1 then
          byClass.get(lowerCls.head) match
            case Some(bucket) => consider(bucket)
            case None         => ()
        else
          val it = lowerCls.iterator
          while it.hasNext do
            byClass.get(it.next()) match
              case Some(bucket) => consider(bucket)
              case None         => ()
      if byType.nonEmpty then
        byType.get(lowerType) match
          case Some(bucket) => consider(bucket)
          case None         => ()
      if universal.nonEmpty then consider(universal)

      if firstOrder < 0 then ResolvedStyle.Empty
      else
        matched match
          case None      => rules(firstOrder).declarations
          case Some(buf) =>
            buf.sortInPlaceBy(_.specificity)
            var style      = Style.Default
            var frameStyle = Style.Default
            var borderType = Option.empty[BorderType]
            var opacity    = Option.empty[Double]
            var tint       = Option.empty[(Color, Double)]
            var i          = 0
            val n          = buf.size
            while i < n do
              val decl = buf(i).declarations
              if decl.style != Style.Default then
                style = if style eq Style.Default then decl.style else style.patch(decl.style)
              if decl.frameStyle != Style.Default then
                frameStyle = if frameStyle eq Style.Default then decl.frameStyle else frameStyle.patch(decl.frameStyle)
              if decl.borderType.isDefined then borderType = decl.borderType
              if decl.opacity.isDefined then opacity = decl.opacity
              if decl.tint.isDefined then tint = decl.tint
              i += 1
            ResolvedStyle(style, frameStyle, borderType, opacity, tint)

object Stylesheet:

  /** Maximum UTF-8 byte length accepted by [[parse]]. */
  val MaxInputBytes: Int = 256 * 1024

  /** Maximum UTF-8 byte length accepted by [[fromFile]]. */
  val MaxFileBytes: Int = 256 * 1024

  /** Maximum compiled selector rules accepted in a single stylesheet. */
  val MaxRules: Int = 2048

  /** Maximum compound parts in a single descendant selector (e.g. `a b c` has 3 parts). */
  val MaxSelectorParts: Int = 16

  /** Maximum `$token` variable declarations accepted in a single stylesheet. */
  val MaxVariables: Int = 1024

  /** Maximum nested variable expansion depth. */
  val MaxVariableExpansionDepth: Int = 16

  /** Maximum expanded character length of a single property or variable value. */
  val MaxExpandedLength: Int = 4096

  /** Maximum declarations accepted inside a single rule block. */
  val MaxDeclarationsPerRule: Int = 64

  /** A stylesheet containing no rules. */
  val Empty: Stylesheet =
    new Stylesheet(
      Vector.empty,
      Map.empty,
      Map.empty,
      Map.empty,
      Vector.empty,
      hasHoverRule = false,
      hasPressedRule = false,
    )

  private[dsl] def normalizeLower(value: String): String =
    if isLowerAscii(value) then value else value.toLowerCase(Locale.ROOT)

  private[dsl] def normalizeLowerOption(value: Option[String]): Option[String] =
    value match
      case None      => None
      case Some(raw) =>
        val normalized = normalizeLower(raw)
        if normalized eq raw then value else Some(normalized)

  private[dsl] def normalizeLowerSet(values: Set[String]): Set[String] =
    if values.isEmpty then Set.empty
    else if values.forall(isLowerAscii) then values
    else values.map(normalizeLower)

  private def isLowerAscii(value: String): Boolean =
    val len = value.length
    var i   = 0
    var ok  = true
    while i < len && ok do
      val c = value.charAt(i)
      if (c >= 'A' && c <= 'Z') || c >= 0x80 then ok = false
      i += 1
    ok

  private enum Pseudo:
    case Focus, Hover, Pressed, Disabled

  private final case class CompoundSelector(
      elementType: Option[String],
      id: Option[String],
      classes: Set[String],
      pseudos: Set[Pseudo],
  ):
    def matches(
        targetType: String,
        targetId: Option[String],
        targetClasses: Set[String],
        state: SelectorState,
    ): Boolean =
      elementType.forall(t => t == "*" || t == targetType) &&
        id.forall(expected => targetId.contains(expected)) &&
        (classes.isEmpty || classes.forall(targetClasses.contains)) &&
        (pseudos.isEmpty || pseudos.forall {
          case Pseudo.Focus    => state.focused
          case Pseudo.Hover    => state.hovered
          case Pseudo.Pressed  => state.pressed
          case Pseudo.Disabled => state.disabled
        })

    def hasPseudo(pseudo: Pseudo): Boolean = pseudos.contains(pseudo)

  private final case class StyleRule(
      /** Compound parts ordered subject-first (index 0 is the target node, index k matches ancestors). */
      partsReversed: Vector[CompoundSelector],
      specificity: Specificity,
      declarations: ResolvedStyle,
  ):
    def matches(
        targetType: String,
        targetId: Option[String],
        targetClasses: Set[String],
        ancestors: Seq[AncestorMeta],
        state: SelectorState,
    ): Boolean =
      if !partsReversed.head.matches(targetType, targetId, targetClasses, state) then false
      else if partsReversed.size == 1 then true
      else if partsReversed.size - 1 > ancestors.size then false
      else matchAncestors(partIndex = 1, ancestorIndex = ancestors.size - 1, ancestors)

    private def matchAncestors(partIndex: Int, ancestorIndex: Int, ancestors: Seq[AncestorMeta]): Boolean =
      var p   = partIndex
      var a   = ancestorIndex
      var all = true
      while p < partsReversed.size && all do
        val selector = partsReversed(p)
        var found    = false
        while a >= 0 && !found do
          val meta = ancestors(a)
          if selector.matches(meta.normalizedType, meta.normalizedId, meta.normalizedClasses, meta.state) then
            found = true
          a -= 1
        if !found then all = false
        else p += 1
      all

    def hasPseudo(pseudo: Pseudo): Boolean = partsReversed.exists(_.hasPseudo(pseudo))

  /** Reads and parses a stylesheet file using bounded, symlink-rejecting I/O. */
  def fromFile(path: Path): Either[Seq[LineError], Stylesheet] =
    FileReloadWatcher.readBoundedUtf8(path, MaxFileBytes) match
      case Left(message) => Left(Seq(LineError(1, message)))
      case Right(text)   => parse(text)

  /** Parses TCSS-lite source into a validated [[Stylesheet]] or returns line-numbered errors.
    *
    * Never throws on untrusted or malformed input.
    */
  def parse(input: String): Either[Seq[LineError], Stylesheet] =
    if input.getBytes(StandardCharsets.UTF_8).length > MaxInputBytes then
      Left(Seq(LineError(1, s"stylesheet exceeds maximum size of $MaxInputBytes bytes")))
    else
      val errors   = mutable.ArrayBuffer.empty[LineError]
      val stripped = stripComments(input, errors)
      if errors.nonEmpty then Left(errors.toSeq)
      else parseStripped(stripped, errors)

  private def stripComments(input: String, errors: mutable.ArrayBuffer[LineError]): String =
    val out  = new StringBuilder(input.length)
    val len  = input.length
    var i    = 0
    var line = 1
    while i < len do
      val c = input.charAt(i)
      if c == '/' && i + 1 < len && input.charAt(i + 1) == '/' then
        i += 2
        while i < len && input.charAt(i) != '\n' do i += 1
      else if c == '/' && i + 1 < len && input.charAt(i + 1) == '*' then
        val startLine = line
        i += 2
        var closed    = false
        while i < len && !closed do
          val ch = input.charAt(i)
          if ch == '\n' then
            line += 1
            out.append('\n')
            i += 1
          else if ch == '*' && i + 1 < len && input.charAt(i + 1) == '/' then
            i += 2
            closed = true
          else i += 1
        if !closed then errors += LineError(startLine, "unterminated block comment '/*'")
      else
        if c == '\n' then line += 1
        out.append(c)
        i += 1
    out.toString

  private final case class RawVar(line: Int, value: String)
  private final case class RawRule(line: Int, selectorText: String, body: String, bodyLine: Int)

  private def parseStripped(
      text: String,
      errors: mutable.ArrayBuffer[LineError],
  ): Either[Seq[LineError], Stylesheet] =
    val vars     = mutable.LinkedHashMap.empty[String, RawVar]
    val rawRules = mutable.ArrayBuffer.empty[RawRule]
    val len      = text.length
    var i        = 0
    var line     = 1

    def skipWhitespace(): Unit =
      while i < len && text.charAt(i).isWhitespace do
        if text.charAt(i) == '\n' then line += 1
        i += 1

    while i < len do
      skipWhitespace()
      if i < len then
        if text.charAt(i) == '$' then
          val startLine = line
          i += 1
          val nameStart = i
          while i < len && isIdentChar(text.charAt(i)) do i += 1
          val name      = text.slice(nameStart, i)
          if name.isEmpty || !isIdentStart(name.charAt(0)) then
            errors += LineError(startLine, "invalid variable name after '$'")
            while i < len && text.charAt(i) != ';' do
              if text.charAt(i) == '\n' then line += 1
              i += 1
            if i < len then i += 1
          else
            skipWhitespace()
            if i >= len || text.charAt(i) != ':' then
              errors += LineError(startLine, s"expected ':' after variable '$$$name'")
              while i < len && text.charAt(i) != ';' do
                if text.charAt(i) == '\n' then line += 1
                i += 1
              if i < len then i += 1
            else
              i += 1
              val valStart = i
              while i < len && text.charAt(i) != ';' && text.charAt(i) != '{' && text.charAt(i) != '}' do
                if text.charAt(i) == '\n' then line += 1
                i += 1
              val rawVal   = text.slice(valStart, i).trim
              if i >= len || text.charAt(i) != ';' then
                errors += LineError(startLine, s"expected ';' after variable '$$$name'")
                if i < len && text.charAt(i) == ';' then i += 1
              else
                i += 1
                if !vars.contains(name) && vars.size >= MaxVariables then
                  errors += LineError(startLine, s"exceeded maximum of $MaxVariables variables")
                else if rawVal.isEmpty then errors += LineError(startLine, s"variable '$$$name' has an empty value")
                else vars.put(name, RawVar(startLine, rawVal))
        else
          val selLine  = line
          val selStart = i
          while i < len && text.charAt(i) != '{' && text.charAt(i) != '}' do
            if text.charAt(i) == '\n' then line += 1
            i += 1
          val selText  = text.slice(selStart, i).trim
          if i >= len then
            if selText.nonEmpty then errors += LineError(selLine, s"expected '{' after selector '$selText'")
          else if text.charAt(i) == '}' then
            errors += LineError(line, "unexpected '}'")
            i += 1
          else
            i += 1
            val bodyLine  = line
            val bodyStart = i
            var depth     = 1
            while i < len && depth > 0 do
              val ch = text.charAt(i)
              if ch == '\n' then line += 1
              else if ch == '{' then depth += 1
              else if ch == '}' then depth -= 1
              if depth > 0 then i += 1
            if depth > 0 then errors += LineError(selLine, s"unterminated rule block for selector '$selText'")
            else
              val body = text.slice(bodyStart, i)
              i += 1
              if selText.isEmpty then errors += LineError(selLine, "empty selector before '{'")
              else if body.indexOf('{') >= 0 then errors += LineError(bodyLine, "nested rule blocks are not supported")
              else rawRules += RawRule(selLine, selText, body, bodyLine)

    if errors.nonEmpty then Left(errors.toSeq)
    else
      val resolvedVars = resolveVariables(vars, errors)
      if errors.nonEmpty then Left(errors.toSeq)
      else compileRules(rawRules.toSeq, resolvedVars, errors)

  private def resolveVariables(
      vars: mutable.LinkedHashMap[String, RawVar],
      errors: mutable.ArrayBuffer[LineError],
  ): Map[String, String] =
    val resolved = mutable.HashMap.empty[String, (String, Int)]
    val visiting = mutable.LinkedHashSet.empty[String]

    def resolveOne(name: String, refLine: Int, depth: Int): Option[(String, Int)] =
      resolved.get(name) match
        case some @ Some(_) => some
        case None           =>
          if depth > MaxVariableExpansionDepth then
            errors += LineError(
              refLine,
              s"variable expansion exceeded depth limit of $MaxVariableExpansionDepth at '$$$name'",
            )
            None
          else if !visiting.add(name) then
            val cycle = (visiting.toVector.dropWhile(_ != name) :+ name).map(n => s"$$$n").mkString(" -> ")
            errors += LineError(refLine, s"cyclic variable reference: $cycle")
            None
          else
            vars.get(name) match
              case None         =>
                visiting.remove(name)
                errors += LineError(refLine, s"undefined variable '$$$name'")
                None
              case Some(rawVar) =>
                var maxChildHeight = 0
                val expanded       = expandText(
                  rawVar.value,
                  rawVar.line,
                  depth + 1,
                  (dep, line, d) =>
                    resolveOne(dep, line, d).map { (value, h) =>
                      if h + 1 > maxChildHeight then maxChildHeight = h + 1
                      value
                    },
                  errors,
                )
                visiting.remove(name)
                if expanded.isDefined && maxChildHeight > MaxVariableExpansionDepth then
                  errors += LineError(
                    rawVar.line,
                    s"variable expansion exceeded depth limit of $MaxVariableExpansionDepth at '$$$name'",
                  )
                  None
                else
                  val pair = expanded.map(value => (value, maxChildHeight))
                  pair.foreach(entry => resolved.put(name, entry))
                  pair

    vars.foreach { (name, rawVar) =>
      val _ = resolveOne(name, rawVar.line, 0)
    }
    resolved.view.mapValues(_._1).toMap

  private def expandText(
      raw: String,
      line: Int,
      depth: Int,
      lookup: (String, Int, Int) => Option[String],
      errors: mutable.ArrayBuffer[LineError],
  ): Option[String] =
    if raw.indexOf('$') < 0 then
      if raw.length > MaxExpandedLength then
        errors += LineError(line, s"value exceeds maximum expanded length of $MaxExpandedLength characters")
        None
      else Some(raw)
    else
      val out = new StringBuilder(raw.length)
      var i   = 0
      var ok  = true
      while i < raw.length && ok do
        val ch = raw.charAt(i)
        if ch == '$' then
          i += 1
          val start = i
          while i < raw.length && isIdentChar(raw.charAt(i)) do i += 1
          val name  = raw.slice(start, i)
          if name.isEmpty || !isIdentStart(name.charAt(0)) then
            errors += LineError(line, "invalid variable reference after '$'")
            ok = false
          else
            lookup(name, line, depth) match
              case Some(value) =>
                if out.length + value.length > MaxExpandedLength then
                  errors += LineError(line, s"expanded value exceeds maximum length of $MaxExpandedLength characters")
                  ok = false
                else out.append(value)
              case None        => ok = false
        else if out.length + 1 > MaxExpandedLength then
          errors += LineError(line, s"expanded value exceeds maximum length of $MaxExpandedLength characters")
          ok = false
        else
          out.append(ch)
          i += 1
      if ok then Some(out.toString) else None

  private def compileRules(
      rawRules: Seq[RawRule],
      vars: Map[String, String],
      errors: mutable.ArrayBuffer[LineError],
  ): Either[Seq[LineError], Stylesheet] =
    val compiled  = mutable.ArrayBuffer.empty[StyleRule]
    var nextOrder = 0
    val varLookup = (name: String, line: Int, depth: Int) =>
      val _ = depth
      vars.get(name) match
        case some @ Some(_) => some
        case None           =>
          errors += LineError(line, s"undefined variable '$$$name'")
          None

    rawRules.foreach { raw =>
      val selectors = splitSelectorList(raw.selectorText, raw.line, errors)
      val decls     = parseDeclarations(raw.body, raw.bodyLine, varLookup, errors)
      selectors.foreach { (parts, baseIds, baseClasses, baseTypes) =>
        if nextOrder >= MaxRules then errors += LineError(raw.line, s"stylesheet exceeds maximum of $MaxRules rules")
        else
          val spec = Specificity(baseIds, baseClasses, baseTypes, nextOrder)
          nextOrder += 1
          compiled += StyleRule(parts.reverse, spec, decls)
      }
    }

    if errors.nonEmpty then Left(errors.toSeq)
    else
      val ruleVec = compiled.toVector
      if ruleVec.isEmpty then Right(Empty)
      else
        val byId      = mutable.HashMap.empty[String, mutable.ArrayBuffer[StyleRule]]
        val byClass   = mutable.HashMap.empty[String, mutable.ArrayBuffer[StyleRule]]
        val byType    = mutable.HashMap.empty[String, mutable.ArrayBuffer[StyleRule]]
        val universal = mutable.ArrayBuffer.empty[StyleRule]
        var hasHover  = false
        var hasPress  = false

        def append(map: mutable.HashMap[String, mutable.ArrayBuffer[StyleRule]], key: String, rule: StyleRule): Unit =
          map.getOrElseUpdate(key, mutable.ArrayBuffer.empty) += rule

        ruleVec.foreach { rule =>
          val subject = rule.partsReversed.head
          subject.id match
            case Some(id) => append(byId, id, rule)
            case None     =>
              subject.classes.headOption match
                case Some(cls) => append(byClass, cls, rule)
                case None      =>
                  subject.elementType match
                    case Some(t) if t != "*" => append(byType, t, rule)
                    case _                   => universal += rule
          if rule.hasPseudo(Pseudo.Hover) then hasHover = true
          if rule.hasPseudo(Pseudo.Pressed) then hasPress = true
        }

        Right(
          new Stylesheet(
            ruleVec,
            byId.view.mapValues(_.toVector).toMap,
            byClass.view.mapValues(_.toVector).toMap,
            byType.view.mapValues(_.toVector).toMap,
            universal.toVector,
            hasHover,
            hasPress,
          )
        )

  private def splitSelectorList(
      text: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Seq[(Vector[CompoundSelector], Int, Int, Int)] =
    val parts = text.split(",", -1)
    parts.toVector.flatMap { rawSel =>
      val trimmed = rawSel.trim
      if trimmed.isEmpty then
        errors += LineError(line, "empty selector in selector list")
        None
      else parseSelector(trimmed, line, errors)
    }

  private def parseSelector(
      text: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[(Vector[CompoundSelector], Int, Int, Int)] =
    val tokens = text.split("\\s+").toVector.filter(_.nonEmpty)
    if tokens.isEmpty then
      errors += LineError(line, "empty selector")
      None
    else if tokens.size > MaxSelectorParts then
      errors += LineError(line, s"selector exceeds maximum of $MaxSelectorParts parts")
      None
    else
      val compounds = mutable.ArrayBuffer.empty[CompoundSelector]
      var ids       = 0
      var classes   = 0
      var types     = 0
      var ok        = true
      tokens.foreach { tok =>
        parseCompound(tok, line, errors) match
          case Some((compound, cIds, cClasses, cTypes)) =>
            compounds += compound
            ids += cIds
            classes += cClasses
            types += cTypes
          case None                                     => ok = false
      }
      if ok then Some((compounds.toVector, ids, classes, types)) else None

  private def parseCompound(
      token: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[(CompoundSelector, Int, Int, Int)] =
    var elementType = Option.empty[String]
    var id          = Option.empty[String]
    val classes     = mutable.LinkedHashSet.empty[String]
    val pseudos     = mutable.LinkedHashSet.empty[Pseudo]
    var classCount  = 0
    var pseudoCount = 0
    var i           = 0
    val len         = token.length
    var ok          = true

    def readIdent(): String =
      val start = i
      while i < len && isIdentChar(token.charAt(i)) do i += 1
      token.slice(start, i)

    while i < len && ok do
      token.charAt(i) match
        case '*'                    =>
          if elementType.isDefined || id.isDefined || classes.nonEmpty || pseudos.nonEmpty then
            errors += LineError(line, s"unexpected '*' in selector '$token'")
            ok = false
          else
            elementType = Some("*")
            i += 1
        case '#'                    =>
          i += 1
          val name = readIdent()
          if name.isEmpty then
            errors += LineError(line, s"expected id name after '#' in selector '$token'")
            ok = false
          else if id.isDefined then
            errors += LineError(line, s"multiple '#id' selectors in compound '$token'")
            ok = false
          else id = Some(name.toLowerCase(Locale.ROOT))
        case '.'                    =>
          i += 1
          val name = readIdent()
          if name.isEmpty then
            errors += LineError(line, s"expected class name after '.' in selector '$token'")
            ok = false
          else
            val _ = classes.add(name.toLowerCase(Locale.ROOT))
            classCount += 1
        case ':'                    =>
          i += 1
          val name = readIdent().toLowerCase(Locale.ROOT)
          name match
            case "focus"    =>
              val _ = pseudos.add(Pseudo.Focus)
              pseudoCount += 1
            case "hover"    =>
              val _ = pseudos.add(Pseudo.Hover)
              pseudoCount += 1
            case "pressed"  =>
              val _ = pseudos.add(Pseudo.Pressed)
              pseudoCount += 1
            case "disabled" =>
              val _ = pseudos.add(Pseudo.Disabled)
              pseudoCount += 1
            case ""         =>
              errors += LineError(line, s"expected pseudo-class name after ':' in selector '$token'")
              ok = false
            case unknown    =>
              errors += LineError(line, s"unknown pseudo-class ':$unknown' in selector '$token'")
              ok = false
        case ch if isIdentStart(ch) =>
          if elementType.isDefined || id.isDefined || classes.nonEmpty || pseudos.nonEmpty then
            errors += LineError(line, s"element type must appear first in compound selector '$token'")
            ok = false
          else elementType = Some(readIdent().toLowerCase(Locale.ROOT))
        case other                  =>
          errors += LineError(line, s"invalid character '$other' in selector '$token'")
          ok = false

    if ok then
      val idCount   = if id.isDefined then 1 else 0
      val typeCount = elementType match
        case Some(t) if t != "*" => 1
        case _                   => 0
      Some(
        (CompoundSelector(elementType, id, classes.toSet, pseudos.toSet), idCount, classCount + pseudoCount, typeCount)
      )
    else None

  private def parseDeclarations(
      body: String,
      startLine: Int,
      varLookup: (String, Int, Int) => Option[String],
      errors: mutable.ArrayBuffer[LineError],
  ): ResolvedStyle =
    var style      = Style.Default
    var frameStyle = Style.Default
    var borderType = Option.empty[BorderType]
    var opacity    = Option.empty[Double]
    var tint       = Option.empty[(Color, Double)]
    var count      = 0
    var line       = startLine
    var i          = 0
    val len        = body.length

    while i < len do
      val entryLine =
        // Advance past whitespace and empty semicolons so entryLine reflects the property name line.
        var scanning = true
        while i < len && scanning do
          val ch = body.charAt(i)
          if ch == '\n' then
            line += 1
            i += 1
          else if ch.isWhitespace || ch == ';' then i += 1
          else scanning = false
        line

      if i < len then
        val declStart = i
        while i < len && body.charAt(i) != ';' do
          if body.charAt(i) == '\n' then line += 1
          i += 1
        val rawDecl   = body.slice(declStart, i).trim
        if i < len && body.charAt(i) == ';' then i += 1
        if rawDecl.nonEmpty then
          count += 1
          if count > MaxDeclarationsPerRule then
            errors += LineError(entryLine, s"rule exceeds maximum of $MaxDeclarationsPerRule declarations")
          else
            val colon = rawDecl.indexOf(':')
            if colon <= 0 then errors += LineError(entryLine, s"expected 'property: value', found '$rawDecl'")
            else
              val prop   = rawDecl.take(colon).trim.toLowerCase(Locale.ROOT)
              val rawVal = rawDecl.drop(colon + 1).trim
              if rawVal.isEmpty then errors += LineError(entryLine, s"property '$prop' has an empty value")
              else
                expandText(rawVal, entryLine, 0, varLookup, errors).foreach { value =>
                  prop match
                    case "fg"          =>
                      parseColor(prop, value, entryLine, errors).foreach(c => style = style.withFg(c))
                    case "bg"          =>
                      parseColor(prop, value, entryLine, errors).foreach(c => style = style.withBg(c))
                    case "bold"        =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.bold else style.notBold
                      )
                    case "dim"         =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.dim else style.notDim
                      )
                    case "italic"      =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.italic else style.notItalic
                      )
                    case "underline"   =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.underline else style.notUnderline
                      )
                    case "reverse"     =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.reverse else style.notReverse
                      )
                    case "crossed-out" =>
                      parseBool(prop, value, entryLine, errors).foreach(b =>
                        style = if b then style.crossedOut else style.notCrossedOut
                      )
                    case "border"      =>
                      parseBorder(value, entryLine, errors).foreach(bt => borderType = Some(bt))
                    case "frame-fg"    =>
                      parseColor(prop, value, entryLine, errors).foreach(c => frameStyle = frameStyle.withFg(c))
                    case "frame-bg"    =>
                      parseColor(prop, value, entryLine, errors).foreach(c => frameStyle = frameStyle.withBg(c))
                    case "opacity"     =>
                      parseAlpha(prop, value, entryLine, errors).foreach(a => opacity = Some(a))
                    case "tint"        =>
                      parseTint(value, entryLine, errors).foreach(t => tint = Some(t))
                    case unknown       =>
                      errors += LineError(entryLine, s"unknown property '$unknown'")
                }

    ResolvedStyle(style, frameStyle, borderType, opacity, tint)

  private def parseColor(
      prop: String,
      value: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[Color] =
    Color.parse(value) match
      case Right(color) => Some(color)
      case Left(msg)    =>
        errors += LineError(line, s"$prop: $msg")
        None

  private def parseBool(
      prop: String,
      value: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[Boolean] =
    value.toLowerCase(Locale.ROOT) match
      case "true"  => Some(true)
      case "false" => Some(false)
      case other   =>
        errors += LineError(line, s"$prop: expected 'true' or 'false', found '$other'")
        None

  private def parseAlpha(
      prop: String,
      value: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[Double] =
    value.toDoubleOption match
      case Some(d) if d.isFinite && d >= 0.0 && d <= 1.0 => Some(d)
      case _                                             =>
        errors += LineError(line, s"$prop: expected a finite number in 0.0..1.0, found '$value'")
        None

  private def parseTint(
      value: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[(Color, Double)] =
    val parts = value.split("\\s+").filter(_.nonEmpty)
    if parts.length != 2 then
      errors += LineError(line, s"tint: expected '<color> <alpha>', found '$value'")
      None
    else
      for
        color <- parseColor("tint", parts(0), line, errors)
        alpha <- parseAlpha("tint", parts(1), line, errors)
      yield (color, alpha)

  private val BorderTypesByKey: Map[String, BorderType] =
    BorderType.values.iterator
      .map(bt => canonicalKey(bt.toString) -> bt)
      .toMap

  private def canonicalKey(name: String): String =
    name.toLowerCase(Locale.ROOT).filterNot(c => c == '-' || c == '_' || c == ' ')

  private def parseBorder(
      value: String,
      line: Int,
      errors: mutable.ArrayBuffer[LineError],
  ): Option[BorderType] =
    BorderTypesByKey.get(canonicalKey(value)) match
      case some @ Some(_) => some
      case None           =>
        errors += LineError(line, s"border: unknown border type '$value'")
        None

  private def isIdentStart(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'

  private def isIdentChar(c: Char): Boolean =
    isIdentStart(c) || (c >= '0' && c <= '9') || c == '-'
