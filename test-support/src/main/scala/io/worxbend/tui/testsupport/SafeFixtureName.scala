package io.worxbend.tui.testsupport

import java.io.{BufferedWriter, IOException}
import java.nio.ByteBuffer
import java.nio.channels.{FileChannel, SeekableByteChannel}
import java.nio.charset.StandardCharsets
import java.nio.file.{
  AtomicMoveNotSupportedException,
  FileAlreadyExistsException,
  Files,
  LinkOption,
  NoSuchFileException,
  OpenOption,
  Path,
  SecureDirectoryStream,
  StandardCopyOption,
  StandardOpenOption,
}
import java.nio.file.attribute.BasicFileAttributeView
import java.util
import java.util.UUID
import java.util.regex.Pattern
import scala.annotation.tailrec
import scala.util.Using

/** Validates single-segment fixture, report, cast, and screenshot names and enforces canonical containment under a base
  * directory (including rejecting symlink escapes) so untrusted or dynamic names cannot traverse outside the output
  * folder (CWE-22, CWE-59).
  */
private[testsupport] object SafeFixtureName:

  private val Allowed: Pattern = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*")

  private val CreateNewWriteOptions: util.Set[OpenOption] =
    util.Set.of[OpenOption](StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)

  private val MaxTempAttempts: Int = 8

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

  /** Atomically writes UTF-8 `content` to `baseDirectory/fileName` without following symlinks and verifying canonical
    * containment. Writing to a fresh temporary file and renaming prevents partial writes and unlinks any pre-existing
    * hard link instead of overwriting its target inode (CWE-59).
    */
  def writeUtf8NoFollow(baseDirectory: Path, fileName: String, content: String): Path =
    if !Files.exists(baseDirectory, LinkOption.NOFOLLOW_LINKS) then
      val _ = Files.createDirectories(baseDirectory)
    writeUtf8ContainedNoFollow(baseDirectory, Seq.empty, fileName, content)

  /** Atomically writes UTF-8 `content` to `anchorDirectory/<dirSegments>/<fileName>`, pinning traversal on a
    * `SecureDirectoryStream` when the filesystem supports it so swapped intermediate symlinks cannot redirect directory
    * creation or writes (TOCTOU / CWE-59). Writes via a fresh `CREATE_NEW` temporary file and atomic rename so crashes
    * never truncate the fixture and pre-existing hard links are unlinked rather than overwritten.
    */
  def writeUtf8ContainedNoFollow(
      anchorDirectory: Path,
      dirSegments: Seq[String],
      fileName: String,
      content: String,
  ): Path =
    val safeName = validate(fileName)
    if !Files.isDirectory(anchorDirectory) then throw IOException(s"anchor directory does not exist: $anchorDirectory")
    val realBase = anchorDirectory.toRealPath()
    Using.resource(Files.newDirectoryStream(realBase)) {
      case secure: SecureDirectoryStream[Path] =>
        writeViaSecureDirectoryStream(secure, realBase, dirSegments, safeName, content)
      case _                                   =>
        writeViaCanonicalPath(realBase, dirSegments, safeName, content)
    }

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
    rejectNonRegularPath(target)
    target

  private def writeViaSecureDirectoryStream(
      current: SecureDirectoryStream[Path],
      currentPath: Path,
      remainingSegments: Seq[String],
      fileName: String,
      content: String,
  ): Path =
    remainingSegments match
      case Nil          =>
        writeAtomicInSecureDir(current, currentPath, fileName, content)
      case head +: tail =>
        val segPath  = validateDirectorySegment(head)
        val nextPath = currentPath.resolve(segPath)
        ensureRealSubdir(current, segPath, nextPath)
        Using.resource(current.newDirectoryStream(segPath, LinkOption.NOFOLLOW_LINKS)) { nextStream =>
          writeViaSecureDirectoryStream(nextStream, nextPath, tail, fileName, content)
        }

  private def ensureRealSubdir(
      parent: SecureDirectoryStream[Path],
      segPath: Path,
      nextPath: Path,
  ): Unit =
    try
      val attrs = parent
        .getFileAttributeView(segPath, classOf[BasicFileAttributeView], LinkOption.NOFOLLOW_LINKS)
        .readAttributes()
      if attrs.isSymbolicLink then throw IOException(s"refusing to write through symbolic link directory: $nextPath")
      if !attrs.isDirectory then throw IOException(s"output path component is not a directory: $nextPath")
    catch
      case _: NoSuchFileException =>
        // SecureDirectoryStream exposes no createDirectory; the caller immediately re-opens via
        // newDirectoryStream(segPath, NOFOLLOW_LINKS) so a swapped symlink is rejected by openat(O_NOFOLLOW).
        try
          val _ = Files.createDirectory(nextPath)
        catch case _: FileAlreadyExistsException => ()

  private def writeAtomicInSecureDir(
      leaf: SecureDirectoryStream[Path],
      parentPath: Path,
      fileName: String,
      content: String,
  ): Path =
    val fileNamePath = Path.of(fileName)
    val targetPath   = parentPath.resolve(fileNamePath)
    rejectNonRegularExisting(leaf, fileNamePath, targetPath)
    val tmpName      = createAndWriteTemp(leaf, content)
    try
      rejectNonRegularExisting(leaf, fileNamePath, targetPath)
      leaf.move(tmpName, leaf, fileNamePath)
      targetPath
    catch
      case error: Throwable =>
        try leaf.deleteFile(tmpName)
        catch case cleanup: IOException => error.addSuppressed(cleanup)
        throw error

  private def createAndWriteTemp(leaf: SecureDirectoryStream[Path], content: String): Path =
    val (tmpName, channel) = createTempChannel(leaf, 0)
    try
      Using.resource(channel)(writeFullyAndForce(_, content))
      tmpName
    catch
      case error: Throwable =>
        try leaf.deleteFile(tmpName)
        catch case cleanup: IOException => error.addSuppressed(cleanup)
        throw error

  @tailrec
  private def createTempChannel(leaf: SecureDirectoryStream[Path], attempt: Int): (Path, SeekableByteChannel) =
    val tmpName = Path.of(s".glyphora-${UUID.randomUUID()}.tmp")
    val opened  =
      try Some(leaf.newByteChannel(tmpName, CreateNewWriteOptions))
      catch case _: FileAlreadyExistsException if attempt < MaxTempAttempts => None
    opened match
      case Some(channel) => (tmpName, channel)
      case None          => createTempChannel(leaf, attempt + 1)

  private def rejectNonRegularExisting(
      leaf: SecureDirectoryStream[Path],
      fileNamePath: Path,
      targetPath: Path,
  ): Unit =
    try
      val attrs = leaf
        .getFileAttributeView(fileNamePath, classOf[BasicFileAttributeView], LinkOption.NOFOLLOW_LINKS)
        .readAttributes()
      if attrs.isSymbolicLink then throw IOException(s"refusing to overwrite symbolic link: $targetPath")
      if !attrs.isRegularFile then throw IOException(s"output target is not a regular file: $targetPath")
    catch case _: NoSuchFileException => ()

  private def writeViaCanonicalPath(
      realBase: Path,
      dirSegments: Seq[String],
      fileName: String,
      content: String,
  ): Path =
    val leaf       = walkAndCreateCanonical(realBase, dirSegments)
    val realParent = leaf.toRealPath()
    if realParent != realBase && !realParent.startsWith(realBase) then
      throw IOException(s"resolved output parent escapes base directory: $leaf")
    val targetPath = resolveInside(realParent, fileName)
    rejectNonRegularPath(targetPath)
    val tmpPath    = createAndWriteTempPath(realParent, content)
    try
      rejectNonRegularPath(targetPath)
      moveAtomically(tmpPath, targetPath)
      targetPath
    catch
      case error: Throwable =>
        try Files.deleteIfExists(tmpPath)
        catch case cleanup: IOException => error.addSuppressed(cleanup)
        throw error

  @tailrec
  private def walkAndCreateCanonical(current: Path, remainingSegments: Seq[String]): Path =
    remainingSegments match
      case Nil          => current
      case head +: tail =>
        val next = current.resolve(validateDirectorySegment(head))
        if Files.isSymbolicLink(next) then
          throw IOException(s"refusing to write through symbolic link directory: $next")
        if Files.exists(next, LinkOption.NOFOLLOW_LINKS) then
          if !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) then
            throw IOException(s"output path component is not a directory: $next")
        else
          try
            val _ = Files.createDirectory(next)
          catch case _: FileAlreadyExistsException => ()
          if Files.isSymbolicLink(next) then
            throw IOException(s"refusing to write through symbolic link directory: $next")
          if !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) then
            throw IOException(s"output path component is not a directory: $next")
        walkAndCreateCanonical(next, tail)

  private def createAndWriteTempPath(parent: Path, content: String): Path =
    val (tmpPath, channel) = createTempPathChannel(parent, 0)
    try
      Using.resource(channel)(writeFullyAndForce(_, content))
      tmpPath
    catch
      case error: Throwable =>
        try Files.deleteIfExists(tmpPath)
        catch case cleanup: IOException => error.addSuppressed(cleanup)
        throw error

  @tailrec
  private def createTempPathChannel(parent: Path, attempt: Int): (Path, SeekableByteChannel) =
    val tmpPath = parent.resolve(s".glyphora-${UUID.randomUUID()}.tmp")
    val opened  =
      try Some(Files.newByteChannel(tmpPath, CreateNewWriteOptions))
      catch case _: FileAlreadyExistsException if attempt < MaxTempAttempts => None
    opened match
      case Some(channel) => (tmpPath, channel)
      case None          => createTempPathChannel(parent, attempt + 1)

  private def moveAtomically(source: Path, target: Path): Unit =
    try
      val _ = Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    catch
      case _: AtomicMoveNotSupportedException =>
        val _ = Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)

  private def writeFullyAndForce(channel: SeekableByteChannel, content: String): Unit =
    val bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8))
    while bytes.hasRemaining do
      val _ = channel.write(bytes)
    channel match
      case fileChannel: FileChannel => fileChannel.force(true)
      case _                        => ()

  private def rejectNonRegularPath(target: Path): Unit =
    if Files.isSymbolicLink(target) then throw IOException(s"refusing to overwrite symbolic link: $target")
    if Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) then
      throw IOException(s"output target is not a regular file: $target")

  private def validateDirectorySegment(segment: String): Path =
    if segment.isEmpty || segment == "." || segment == ".." || segment.contains('/') || segment.contains('\\') then
      throw IOException(s"invalid directory segment: '$segment'")
    Path.of(segment)
