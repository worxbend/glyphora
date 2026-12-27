package io.worxbend.tui.testsupport

import java.nio.file.Path
import java.util.regex.Pattern

/** Validates single-segment fixture, report, cast, and screenshot names and enforces canonical containment under a base
  * directory so untrusted or dynamic names cannot traverse outside the output folder (CWE-22).
  */
private[testsupport] object SafeFixtureName:

  private val Allowed: Pattern = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*")

  def isValid(name: String): Boolean =
    name.nonEmpty && !name.contains("..") && Allowed.matcher(name).matches()

  def validate(name: String): String =
    require(
      isValid(name),
      s"invalid fixture/output name '$name': expected a single filename matching [A-Za-z0-9][A-Za-z0-9._-]* without '..'",
    )
    name

  def resolveInside(baseDirectory: Path, fileName: String): Path =
    val root     = baseDirectory.toAbsolutePath.normalize
    val resolved = root.resolve(fileName).normalize
    require(resolved.startsWith(root) && resolved != root, s"resolved output path escapes base directory: $fileName")
    resolved
