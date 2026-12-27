package io.worxbend.tui.testsupport

import java.io.{BufferedWriter, IOException}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path, StandardOpenOption}
import java.util.regex.Pattern

/** Validates single-segment fixture, report, cast, and screenshot names and enforces canonical containment under a base
  * directory (including rejecting symlink escapes) so untrusted or dynamic names cannot traverse outside the output
  * folder (CWE-22, CWE-59).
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

  /** Ensures `rootDirectory/childName` is a real directory contained inside `rootDirectory`, never a symlink escape. */
  def ensureContainedDirectory(rootDirectory: Path, childName: String): Path =
    val safeChild = validate(childName)
    Files.createDirectories(rootDirectory)
    val child     = resolveInside(rootDirectory, safeChild)
    if Files.isSymbolicLink(child) then throw IOException(s"refusing to write through symbolic link directory: $child")
    Files.createDirectories(child)
    val realRoot  = rootDirectory.toRealPath()
    val realChild = child.toRealPath()
    if !realChild.startsWith(realRoot) || realChild == realRoot then
      throw IOException(s"output directory escapes base directory: $child")
    child

  /** Writes UTF-8 `content` to `baseDirectory/fileName` without following symlinks and verifying canonical containment.
    */
  def writeUtf8NoFollow(baseDirectory: Path, fileName: String, content: String): Path =
    val target = prepareOutputTarget(baseDirectory, fileName)
    Files.write(
      target,
      content.getBytes(StandardCharsets.UTF_8),
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS,
    )
    target

  /** Opens a UTF-8 [[BufferedWriter]] for `baseDirectory/fileName` without following symlinks and verifying
    * containment.
    */
  def openBufferedWriterNoFollow(baseDirectory: Path, fileName: String): BufferedWriter =
    val target = prepareOutputTarget(baseDirectory, fileName)
    Files.newBufferedWriter(
      target,
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS,
    )

  private def prepareOutputTarget(baseDirectory: Path, fileName: String): Path =
    Files.createDirectories(baseDirectory)
    val target     = resolveInside(baseDirectory, fileName)
    val realBase   = baseDirectory.toRealPath()
    val realParent = target.getParent.toRealPath()
    if realParent != realBase && !realParent.startsWith(realBase) then
      throw IOException(s"resolved output parent escapes base directory: $target")
    if Files.isSymbolicLink(target) then throw IOException(s"refusing to overwrite symbolic link: $target")
    target
