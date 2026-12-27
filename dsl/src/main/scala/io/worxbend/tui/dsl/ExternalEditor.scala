package io.worxbend.tui.dsl

import java.nio.file.{Files, Path}
import java.util.logging.{Level, Logger}
import scala.util.control.NonFatal

/** Runs the user's editor on a file with the terminal handed back — the mechanics behind [[AppServices.editExternally]]
  * and [[AppServices.openInEditor]].
  *
  * The editor is whatever `VISUAL`, then `EDITOR`, names, split with single/double quotes and backslash escapes
  * (without shell evaluation), and `vi` when neither is set. It inherits the process's own standard streams rather than
  * whatever `System.out` currently is, which is what lets it drive the terminal while the app is suspended and the
  * captured streams are passing through. A launch that fails — no such editor, no permission — is logged at `WARNING`
  * on the `io.worxbend.tui.dsl` logger and reported as "nothing edited": a mistyped `EDITOR` is a configuration slip,
  * not a reason to end the app from inside a key handler.
  *
  * `suspend` is the app's own, so everything here runs on the render thread inside an event handler, like the handle
  * method it wraps.
  */
private[dsl] object ExternalEditor:

  private val log = Logger.getLogger("io.worxbend.tui.dsl")

  /** The editor command, with its arguments, from the environment: `VISUAL`, then `EDITOR`, then `vi`. */
  def command(environment: Map[String, String]): Seq[String] =
    Seq("VISUAL", "EDITOR").iterator
      .flatMap(environment.get)
      .map(_.trim)
      .filter(_.nonEmpty)
      .nextOption()
      .map(splitCommand)
      .getOrElse(Seq("vi"))

  /** Quote/escape splitting only: shell operators, substitutions and variables remain literal argv text. */
  private def splitCommand(command: String): Seq[String] =
    val words               = scala.collection.mutable.ArrayBuffer.empty[String]
    val word                = new java.lang.StringBuilder
    var quote: Option[Char] = None
    var escaped             = false
    var started             = false
    command.foreach { char =>
      if escaped then
        if quote.contains('"') && char != '"' && char != '\\' && char != '$' && char != '`' then word.append('\\')
        word.append(char)
        escaped = false
        started = true
      else if char == '\\' && !quote.contains('\'') then
        escaped = true
        started = true
      else if quote.contains(char) then quote = None
      else if quote.isEmpty && (char == '\'' || char == '"') then
        quote = Some(char)
        started = true
      else if quote.isEmpty && char.isWhitespace then
        if started then
          words += word.toString
          word.setLength(0)
          started = false
      else
        word.append(char)
        started = true
    }
    if escaped then word.append('\\')
    if started then words += word.toString
    // Invalid quoting must fail as a launch/configuration slip, never run a different executable by accident.
    if quote.isDefined then Seq(command) else words.toSeq

  /** Writes `initial` to a temporary file with `suffix`, runs the editor on it, reads it back and deletes it. `Some` of
    * the new content when the editor changed it, `None` when it did not, could not run, or exited non-zero — the way
    * vim's `:cq` and git's commit editor say "abort", so a non-zero exit discards whatever the file holds.
    */
  def edit(command: Seq[String], initial: String, suffix: String, suspend: (=> Unit) => Unit): Option[String] =
    var tempFile = Option.empty[Path]
    try
      val file = Files.createTempFile("glyphora-edit-", suffix).toAbsolutePath.normalize
      tempFile = Some(file)
      Files.writeString(file, initial)
      launch(command :+ file.toString, suspend).flatMap {
        case 0    =>
          val edited = Files.readString(file)
          Option.when(edited != initial)(edited)
        case code =>
          log.log(Level.INFO, s"editor exited with $code; edit discarded")
          None
      }
    catch
      case NonFatal(error) =>
        log.log(Level.WARNING, s"could not edit externally with ${command.mkString(" ")}", error)
        None
    finally
      tempFile.foreach { file =>
        try
          val _ = Files.deleteIfExists(file)
        catch
          case NonFatal(error) =>
            log.log(Level.WARNING, s"could not delete temporary editor file $file", error)
      }

  /** Opens `path` in the editor, at `line` when given (`+N`, which vi, vim, nano and emacs all accept).
    *
    * Normalizes `path` to an absolute path so a relative filename starting with `-` or `+` cannot be interpreted by
    * `vi`/`vim`/`nano`/`emacs` as a CLI flag or Ex command. Non-positive line numbers are ignored.
    */
  def open(command: Seq[String], path: Path, line: Option[Int], suspend: (=> Unit) => Unit): Unit =
    try
      val safePath = path.toAbsolutePath.normalize.toString
      val lineArg  = line.filter(_ > 0).map(n => s"+$n")
      launch(command ++ lineArg :+ safePath, suspend)
        .filter(_ != 0)
        .foreach(code => log.log(Level.INFO, s"editor exited with $code on $path"))
    catch case NonFatal(error) => log.log(Level.WARNING, s"could not open $path with ${command.mkString(" ")}", error)

  /** Runs the editor with the terminal handed back: its exit code, or `None` when it could not be started. */
  private def launch(argv: Seq[String], suspend: (=> Unit) => Unit): Option[Int] =
    var exitCode: Option[Int] = None
    suspend {
      // A backend may translate escaping body exceptions into fatal terminal I/O failures. Isolate the editor here,
      // while allowing actual release/reacquisition failures from `suspend` to retain their backend semantics.
      try
        val process = new ProcessBuilder(argv*).inheritIO().start()
        exitCode = Some(process.waitFor())
      catch case NonFatal(error) => log.log(Level.WARNING, "could not launch external editor", error)
    }
    exitCode
