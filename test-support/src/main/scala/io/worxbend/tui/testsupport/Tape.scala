package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{Buffer, BufferExport, KeyEvent, Size}
import io.worxbend.tui.runtime.{AsciicastRecorder, CompletedFrame, RunnerError}
import io.worxbend.tui.terminal.HeadlessBackend

import java.nio.file.{Files, Path}
import java.util.regex.Pattern
import scala.concurrent.duration.{DurationInt, DurationLong, FiniteDuration}
import scala.util.{Try, Using}

/** One line of a tape — the subset of [[https://github.com/charmbracelet/vhs VHS]] a `Pilot` can perform. */
enum TapeCommand:

  /** `Type "text"`: one key event per code point, a frame recorded after each. */
  case Type(text: String)

  /** `Key <spec>`, `Enter` and `Tab`: a key press in the spelling `binding` and `Pilot.press` take. */
  case Key(spec: String)

  /** `Sleep 500ms` / `Sleep 1.5s`: advances the recording's clock. No real time passes — the cast is deterministic. */
  case Sleep(duration: FiniteDuration)

  /** `Wait /regex/`: blocks until the screen text matches, or fails naming the pattern. */
  case Wait(regex: String)

  /** `Screenshot name`: writes `<name>.txt` and `<name>.svg` of the current frame. */
  case Screenshot(name: String)

  /** `Set Width n`: the terminal's columns — the initial size before the app starts, a resize afterwards. */
  case SetWidth(columns: Int)

  /** `Set Height n`: the terminal's rows, with the same two meanings as [[SetWidth]]. */
  case SetHeight(rows: Int)

/** A parsed tape: the commands in order. Build one with [[Tape.parse]]; perform it with [[Tape.run]]. */
final case class Tape(commands: Seq[TapeCommand])

/** What a run left on disk: the `.cast` recording, every screenshot file in the order written, and the frame behind
  * each screenshot by name — so a test can hand it to `GoldenFrames.assertMatches` after the app has exited.
  */
final case class TapeResult(cast: Path, screenshots: Seq[Path], frames: Map[String, Buffer])

/** Tape scripts: a text file of VHS-style commands that drives an app through a [[Pilot]] and leaves behind an
  * asciicast recording and screenshots. This is how documentation GIFs and screenshots become build outputs: the tape
  * is checked in next to the test that runs it, and `scripts/render-tapes.sh` regenerates every artefact.
  *
  * The recording's clock is virtual. A `Sleep` advances it and nothing else does, so the same tape over the same app
  * produces the same `.cast` byte for byte, and a tape never waits in real time except inside `Wait`, which polls the
  * screen the way `Pilot.waitUntil` does.
  *
  * Ownership and threading: [[run]] owns the pilot it starts and closes it, including when a command fails. It runs on
  * the calling (test) thread; the app runs on the pilot's thread, exactly as it does under `Pilot.using`.
  */
object Tape:

  /** The environment variable that tells a tape-running suite where to leave its casts and screenshots; unset, a suite
    * uses a temporary directory. `scripts/render-tapes.sh` sets it to `build/tapes`.
    */
  val OutputEnvVar: String = "GLYPHORA_TAPE_OUTPUT"

  /** The directory `GLYPHORA_TAPE_OUTPUT` names, or `None` when it is unset or blank. Fails with an `AssertionError`
    * when the path is relative: the forked test JVM runs in a Mill sandbox that the next run wipes, so a relative path
    * would lose every artefact. `scripts/render-tapes.sh` passes an absolute one.
    */
  def outputDirectory: Option[Path] = EnvPaths.absoluteDirectory(OutputEnvVar)

  /** The virtual time one typed key takes in a recording, so `Type` plays back as typing rather than a paste. */
  val TypingDelay: FiniteDuration = 50.millis

  private val DefaultSize: Size = Size(80, 24)

  private val SleepSpec: Pattern = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|s)")

  /** Parses `script`, one command per line, `#` comments and blank lines ignored. `Left` names the first line that is
    * not in the subset and what is wrong with it, so a typo in a tape is reported rather than skipped.
    */
  def parse(script: String): Either[String, Tape] =
    val iter       = script.linesIterator
    val builder    = Vector.newBuilder[TapeCommand]
    var lineNumber = 0
    var firstError = Option.empty[String]
    while iter.hasNext && firstError.isEmpty do
      lineNumber += 1
      val line = iter.next().trim
      if line.nonEmpty && !line.startsWith("#") then
        parseLine(line) match
          case Right(command) => builder += command
          case Left(problem)  => firstError = Some(s"line $lineNumber: $problem")
    firstError.toLeft(Tape(builder.result()))

  private def parseLine(line: String): Either[String, TapeCommand] =
    val (command, rest) = line.span(!_.isWhitespace)
    val argument        = rest.trim
    command match
      case "Type"       =>
        quoted(argument).toRight("Type takes a double-quoted string: Type \"text\"").map(TapeCommand.Type(_))
      case "Enter"      =>
        if argument.isEmpty then Right(TapeCommand.Key("enter"))
        else Left(s"Enter takes no argument, not '$argument'")
      case "Tab"        =>
        if argument.isEmpty then Right(TapeCommand.Key("tab"))
        else Left(s"Tab takes no argument, not '$argument'")
      case "Key"        =>
        KeyEvent
          .parse(argument)
          .left
          .map(problem => s"bad key spec '$argument': $problem")
          .map(_ => TapeCommand.Key(argument))
      case "Sleep"      => sleep(argument).toRight(s"Sleep takes a duration such as 500ms or 1.5s, not '$argument'")
      case "Wait"       =>
        if argument.length >= 2 && argument.startsWith("/") && argument.endsWith("/") then
          val regex = argument.drop(1).dropRight(1)
          validateWaitRegex(regex).map(_ => TapeCommand.Wait(regex))
        else Left("Wait takes a /regex/")
      case "Screenshot" =>
        if SafeFixtureName.isValid(argument) then Right(TapeCommand.Screenshot(argument))
        else Left(s"Screenshot takes a file name of letters, digits, '.', '-' and '_', not '$argument'")
      case "Set"        =>
        val (dimension, value) = argument.span(!_.isWhitespace)
        val number             = value.trim.toIntOption.filter(_ > 0)
        dimension match
          case "Width"  =>
            number
              .filter(_ <= MaxWidth)
              .map(TapeCommand.SetWidth(_))
              .toRight(s"Set Width takes a positive number up to $MaxWidth, not '${value.trim}'")
          case "Height" =>
            number
              .filter(_ <= MaxHeight)
              .map(TapeCommand.SetHeight(_))
              .toRight(s"Set Height takes a positive number up to $MaxHeight, not '${value.trim}'")
          case other    => Left(s"Set knows Width and Height, not '$other'")
      case other        => Left(s"unknown command '$other'")

  /** The contents of a double-quoted literal with `\"` and `\\` escapes, or `None` when `text` is not one. */
  private def quoted(text: String): Option[String] =
    if text.length < 2 || !text.startsWith("\"") || !text.endsWith("\"") then None
    else
      val body = text.drop(1).dropRight(1)
      val out  = StringBuilder()
      var i    = 0
      var ok   = true
      while ok && i < body.length do
        val c = body.charAt(i)
        if c == '\\' && i + 1 < body.length then
          val next = body.charAt(i + 1)
          if next == '"' || next == '\\' then
            out += next
            i += 2
          else ok = false
        else if c == '"' || c == '\\' then ok = false
        else
          out += c
          i += 1
      Option.when(ok)(out.result())

  private def sleep(text: String): Option[TapeCommand.Sleep] =
    val matcher = SleepSpec.matcher(text)
    if !matcher.matches() then None
    else
      val amount = BigDecimal(matcher.group(1))
      // `toLong` on the millisecond count drops a fraction, so 2.9ms becomes 2ms and 0.5ms becomes zero
      val nanos  = if matcher.group(2) == "s" then amount * 1000000000L else amount * 1000000L
      // past Long.MaxValue `toLong` keeps only the low 64 bits, so the duration would wrap negative
      Option.when(nanos <= BigDecimal(Long.MaxValue))(TapeCommand.Sleep(nanos.toLong.nanos))

  /** Performs `tape` against the app `app` starts over the backend it is handed, writing `<name>.cast` and every
    * screenshot into `directory` (created if need be). The terminal starts at the size the leading `Set Width`/`Set
    * Height` lines give (80x24 otherwise); a `Set` after the first interaction is a resize.
    *
    * A `Wait` that does not match within `waitTimeout` fails with an `AssertionError` naming the pattern, and so does
    * an app that crashes or returns a `RunnerError`; the pilot is closed either way.
    */
  def run(tape: Tape, directory: Path, name: String, waitTimeout: FiniteDuration = Pilot.DefaultTimeout)(
      app: HeadlessBackend => Either[RunnerError, Unit]
  ): TapeResult =
    val safeName             = SafeFixtureName.validate(name)
    Files.createDirectories(directory)
    val (leading, remaining) = tape.commands.span {
      case _: TapeCommand.SetWidth | _: TapeCommand.SetHeight => true
      case _                                                  => false
    }
    val size                 = initialSize(leading)
    val castFileName         = s"$safeName.cast"
    val castPath             = SafeFixtureName.resolveInside(directory, castFileName)
    val clock                = VirtualClock()
    // `Pilot.using` keeps a failing command's error primary and suppresses a close failure onto it
    val session = Using.resource(SafeFixtureName.openBufferedWriterNoFollow(directory, castFileName)) { writer =>
      Using.resource(AsciicastRecorder(writer, () => clock.nanos, () => 0L)) { recorder =>
        Pilot.using(size)(app) { pilot =>
          val session = Session(pilot, recorder, clock, directory, waitTimeout, size)
          session.record()
          remaining.foreach(session.perform)
          session
        }
      }
    }
    TapeResult(castPath, session.screenshots, session.frames)

  /** Upper bounds for tape dimensions and Wait regexes to prevent OOM and catastrophic backtracking. */
  private[testsupport] val MaxWidth: Int           = 1000
  private[testsupport] val MaxHeight: Int          = 500
  private[testsupport] val MaxWaitRegexLength: Int = 512
  private[testsupport] val MaxRegexRepeat: Int     = 256

  private def boundedWidth(columns: Int): Int =
    require(columns > 0 && columns <= MaxWidth, s"tape width must be in 1..$MaxWidth, got $columns")
    columns

  private def boundedHeight(rows: Int): Int =
    require(rows > 0 && rows <= MaxHeight, s"tape height must be in 1..$MaxHeight, got $rows")
    rows

  /** Compiles a Wait regex after rejecting overly long patterns, excessive `{n,m}` counts, and quantified groups
    * containing inner quantifiers or alternations (which can backtrack exponentially with zero `charAt` calls).
    */
  private[testsupport] def validateWaitRegex(regex: String): Either[String, Pattern] =
    if regex.length > MaxWaitRegexLength then Left(s"Wait: regex exceeds $MaxWaitRegexLength characters")
    else
      checkRegexComplexity(regex).flatMap { _ =>
        Try(Pattern.compile(regex)).toEither.left.map(error => s"Wait: bad regex: ${error.getMessage}")
      }

  private def checkRegexComplexity(regex: String): Either[String, Unit] =
    var i           = 0
    var inCharClass = false
    var stack       = List((false, false)) // (hasQuantifier, hasAlternation)
    var error       = Option.empty[String]

    def markQuantifier(): Unit =
      stack = (true, stack.head._2) :: stack.tail

    def markAlternation(): Unit =
      stack = (stack.head._1, true) :: stack.tail

    def parseRepeat(at: Int): Option[(Boolean, Int)] =
      if at >= regex.length || regex.charAt(at) != '{' then None
      else
        val close = regex.indexOf('}', at + 1)
        if close < 0 then None
        else
          val body  = regex.slice(at + 1, close)
          val parts = body.split(",", -1)
          if parts.length == 1 then
            parts(0).toIntOption.filter(_ >= 0).map { n =>
              if n > MaxRegexRepeat then error = Some(s"Wait: repetition bound $n exceeds $MaxRegexRepeat")
              (n > 1, close + 1)
            }
          else if parts.length == 2 then
            val minOpt = parts(0).toIntOption.filter(_ >= 0)
            val maxOpt = if parts(1).isEmpty then Some(Int.MaxValue) else parts(1).toIntOption.filter(_ >= 0)
            for
              min <- minOpt
              max <- maxOpt
            yield
              if min > MaxRegexRepeat || (max != Int.MaxValue && max > MaxRegexRepeat) then
                error = Some(s"Wait: repetition bound exceeds $MaxRegexRepeat")
              (max > 1, close + 1)
          else None

    while i < regex.length && error.isEmpty do
      val c = regex.charAt(i)
      if c == '\\' then i += 2
      else if inCharClass then
        if c == ']' then inCharClass = false
        i += 1
      else
        c match
          case '['             =>
            inCharClass = true
            i += 1
          case '('             =>
            stack = (false, false) :: stack
            i += 1
            if i < regex.length && regex.charAt(i) == '?' then
              i += 1
              while i < regex.length && ":=!<idmsuxU-".indexOf(regex.charAt(i)) >= 0 do i += 1
          case '|'             =>
            markAlternation()
            i += 1
          case ')'             =>
            if stack.size > 1 then
              val (innerQ, innerAlt)               = stack.head
              stack = stack.tail
              i += 1
              val (repeatsMoreThanOnce, nextIndex) =
                if i < regex.length && (regex.charAt(i) == '*' || regex.charAt(i) == '+') then (true, i + 1)
                else if i < regex.length && regex.charAt(i) == '?' then (false, i + 1)
                else parseRepeat(i).getOrElse((false, i))
              if repeatsMoreThanOnce && (innerQ || innerAlt) then
                error = Some("Wait: regex contains nested quantifiers or repeated alternation")
              if repeatsMoreThanOnce || nextIndex > i || innerQ then markQuantifier()
              if innerAlt then markAlternation()
              i = nextIndex
            else i += 1
          case '*' | '+' | '?' =>
            markQuantifier()
            i += 1
          case '{'             =>
            parseRepeat(i) match
              case Some((_, nextIndex)) =>
                markQuantifier()
                i = nextIndex
              case None                 => i += 1
          case _               =>
            i += 1
    error.toLeft(())

  /** The terminal size the leading `Set Width`/`Set Height` lines give, [[DefaultSize]] for any they leave out. */
  private def initialSize(leading: Seq[TapeCommand]): Size =
    leading.foldLeft(DefaultSize) {
      case (size, TapeCommand.SetWidth(columns)) => size.copy(width = boundedWidth(columns))
      case (size, TapeCommand.SetHeight(rows))   => size.copy(height = boundedHeight(rows))
      case (size, _)                             => size
    }

  /** The recording's virtual time. Only `Sleep` and typing advance it. Touched only on the calling (test) thread. */
  private final class VirtualClock:
    private var elapsedNanos: Long = 0L

    def nanos: Long = elapsedNanos

    // saturates: several near-maximal sleeps, or typing after one, must not wrap the cast's timestamps negative
    def advance(by: Long): Unit =
      elapsedNanos = if by > Long.MaxValue - elapsedNanos then Long.MaxValue else elapsedNanos + by

  /** One run's mutable state: frames recorded so far, the current terminal size and the screenshots written. Owned by
    * [[run]] and touched only on the calling (test) thread.
    */
  private final class Session(
      pilot: Pilot,
      recorder: AsciicastRecorder,
      clock: VirtualClock,
      directory: Path,
      waitTimeout: FiniteDuration,
      start: Size,
  ):
    private var recordedFrames                        = 0L
    // the terminal, not the last frame: an inline viewport draws a frame shorter than the terminal it sits in
    private var terminal                              = start
    private val written                               = Seq.newBuilder[Path]
    private var screenshotFrames: Map[String, Buffer] = Map.empty

    def screenshots: Seq[Path] = written.result()

    def frames: Map[String, Buffer] = screenshotFrames

    def record(): Unit =
      pilot.waitForIdle(waitTimeout)
      if pilot.backend.drawCount > 0 then
        val frame = pilot.lastFrame
        recorder(CompletedFrame(frame, frame.area, recordedFrames))
        recordedFrames += 1

    def perform(command: TapeCommand): Unit = command match
      case TapeCommand.Type(text)        => typeText(text)
      case TapeCommand.Key(spec)         =>
        pilot.press(spec)
        record()
      case TapeCommand.Sleep(duration)   => clock.advance(duration.toNanos)
      case TapeCommand.Wait(regex)       => await(regex)
      case TapeCommand.Screenshot(label) => screenshot(label)
      case TapeCommand.SetWidth(columns) => resize(terminal.copy(width = columns))
      case TapeCommand.SetHeight(rows)   => resize(terminal.copy(height = rows))

    private def typeText(text: String): Unit =
      text.codePoints().forEach { codePoint =>
        pilot.typeText(Character.toString(codePoint))
        clock.advance(TypingDelay.toNanos)
        record()
      }

    private def await(regex: String): Unit =
      val pattern  = validateWaitRegex(regex).fold(problem => throw IllegalArgumentException(problem), identity)
      val deadline = System.nanoTime() + waitTimeout.toNanos
      pilot.waitUntil(s"the screen to match /$regex/", waitTimeout) {
        try pattern.matcher(DeadlineCharSequence(pilot.screenText, deadline)).find()
        catch case _: RegexTimeoutException => false
      }
      record()

    private def screenshot(label: String): Unit =
      val safeLabel = SafeFixtureName.validate(label)
      record()
      val frame     = pilot.lastFrame
      val text      = SafeFixtureName.writeUtf8NoFollow(directory, s"$safeLabel.txt", BufferAssertions.text(frame))
      val svg       = SafeFixtureName.writeUtf8NoFollow(directory, s"$safeLabel.svg", BufferExport.svg(frame))
      written += text += svg
      screenshotFrames = screenshotFrames.updated(safeLabel, frame)

    private def resize(next: Size): Unit =
      val bounded = Size(boundedWidth(next.width), boundedHeight(next.height))
      terminal = bounded
      pilot.resize(bounded.width, bounded.height)
      record()

  private final class RegexTimeoutException extends RuntimeException("regex match exceeded wait timeout")

  /** Bounds regex matching time in `Tape` `Wait /regex/` so catastrophic backtracking cannot hang past `waitTimeout`.
    */
  private final class DeadlineCharSequence(delegate: CharSequence, deadlineNanos: Long) extends CharSequence:
    private var checks = 0

    def length(): Int = delegate.length()

    def charAt(index: Int): Char =
      checks += 1
      if (checks & 0x3ff) == 0 && (System.nanoTime() - deadlineNanos >= 0L || Thread.currentThread().isInterrupted) then
        throw new RegexTimeoutException
      delegate.charAt(index)

    def subSequence(start: Int, end: Int): CharSequence =
      DeadlineCharSequence(delegate.subSequence(start, end), deadlineNanos)

    override def toString: String = delegate.toString
