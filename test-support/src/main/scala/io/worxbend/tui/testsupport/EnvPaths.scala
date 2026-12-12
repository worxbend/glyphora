package io.worxbend.tui.testsupport

import java.nio.file.Path

/** Reads an output directory out of an environment variable, the one rule [[GoldenFrames]] and [[Tape]] share — and the
  * rule any suite that writes files from a forked test JVM should use rather than re-deriving it.
  *
  * A relative path is refused rather than resolved: Mill forks the test JVM into a sandbox directory that the next run
  * wipes, so a relative path would write every file there, report success, and lose them all.
  *
  * Ownership and threading: stateless; safe from any thread.
  */
object EnvPaths:

  /** The absolute directory `variable` names in the process environment, or `None` when it is unset or blank. Fails the
    * calling test, naming the variable and its value, when the path is relative.
    */
  def absoluteDirectory(variable: String): Option[Path] = absoluteDirectory(variable, sys.env.get(variable))

  /** The absolute directory `value` (the raw content of `variable`) names, or `None` when it is absent or blank — an
    * empty value leaked by a CI job is not a setting. Fails, naming both, when the path is relative.
    */
  private[testsupport] def absoluteDirectory(variable: String, value: Option[String]): Option[Path] =
    value.filterNot(_.isBlank) match
      case Some(raw) =>
        val path = Path.of(raw)
        if !path.isAbsolute then
          CallSite.fail(s"$variable must be an absolute path (the test JVM runs in a Mill sandbox), got $raw")
        Some(path)
      case None      => None
