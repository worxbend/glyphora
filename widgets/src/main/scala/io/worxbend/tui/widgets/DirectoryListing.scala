package io.worxbend.tui.widgets

import java.io.IOException
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.stream.Stream as JStream
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/** Immutable entry metadata. Directory identities must be resolved before publication, never during painting. */
final case class DirectoryEntry(path: Path, isDirectory: Boolean, identity: Path)

/** An immutable filesystem snapshot, safe to acquire on a worker and pass back to its owning render thread. Links are
  * followed, including outside the root; this browser is not a filesystem sandbox.
  */
final case class DirectoryListing(directory: Path, identity: Path, entries: Vector[DirectoryEntry])

object DirectoryListing:
  /** Maximum entries materialized per directory listing so huge directories cannot exhaust JVM memory. */
  private[widgets] val MaxEntries: Int = 50_000

  /** Blocking acquisition only; touches no widget state. Failure is distinguishable from an empty directory. */
  def load(directory: Path): Either[Throwable, DirectoryListing] =
    loadWith(directory, Files.list)

  private[widgets] def loadWith(
      directory: Path,
      listDirectory: Path => JStream[Path],
  ): Either[Throwable, DirectoryListing] =
    try
      val identity = directory.toRealPath()
      Using.resource(listDirectory(directory)) { stream =>
        val entries = stream
          .iterator()
          .asScala
          .take(MaxEntries)
          .map(entryOf(_, _.toRealPath()))
          .toVector
          .sortBy(entry => (!entry.isDirectory, entry.path.getFileName.toString.toLowerCase(Locale.ROOT)))
        Right(DirectoryListing(directory, identity, entries))
      }
    catch case NonFatal(error) => Left(error)

  /** One entry's metadata. A directory that vanishes or is renamed between `Files.list` and `realPath` keeps a
    * normalized absolute identity rather than failing every sibling in the listing.
    */
  private[widgets] def entryOf(path: Path, realPath: Path => Path): DirectoryEntry =
    val isDirectory = Files.isDirectory(path)
    DirectoryEntry(path, isDirectory, if isDirectory then identityOf(path, realPath) else path)

  private def identityOf(directory: Path, realPath: Path => Path): Path =
    try realPath(directory)
    catch case _: IOException => directory.toAbsolutePath.normalize

/** Observable acquisition state; failure stays failed until explicitly retried or invalidated. */
enum DirectoryLoadState:
  case Unloaded, Loading, Loaded
  case Failed(error: Throwable)

/** A caller-owned acquisition generation. Create on the render thread, use off-thread, install on the owner thread. */
final class DirectoryLoadRequest private[widgets] (val directory: Path)
