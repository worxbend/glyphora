package io.worxbend.tui.widgets

import java.nio.file.Path
import scala.collection.mutable

/** The load bookkeeping behind a [[DirectoryTreeState]]: installed snapshots, outstanding generations and failures, per
  * directory. Confined to the state's owner (render) thread; it does no filesystem IO and knows nothing about
  * selection, expansion or the visible view, so the owning state retires its view cache after every mutation.
  */
private[widgets] final class DirectoryListings:
  private val listings = mutable.Map.empty[Path, DirectoryListing]
  private val requests = mutable.Map.empty[Path, DirectoryLoadRequest]
  private val failures = mutable.Map.empty[Path, Throwable]

  /** Every directory path named by an installed entry, built on first use after a change; `toggle` asks per key. */
  private var knownDirectories: Option[Set[Path]] = None

  def get(directory: Path): Option[DirectoryListing] = listings.get(directory)

  def childrenOf(directory: Path): Vector[Path] =
    listings.get(directory).fold(Vector.empty[Path])(_.entries.map(_.path))

  def loadState(directory: Path): DirectoryLoadState =
    if requests.contains(directory) then DirectoryLoadState.Loading
    else
      failures.get(directory) match
        case Some(error) => DirectoryLoadState.Failed(error)
        case None => if listings.contains(directory) then DirectoryLoadState.Loaded else DirectoryLoadState.Unloaded

  /** True when any installed listing holds `path` as a directory entry. */
  def isKnownDirectory(path: Path): Boolean =
    val directories = knownDirectories.getOrElse {
      val built = listings.valuesIterator.flatMap(_.entries.iterator.filter(_.isDirectory).map(_.path)).toSet
      knownDirectories = Some(built)
      built
    }
    directories.contains(path)

  /** Records a new outstanding generation for `directory`, superseding any earlier one. */
  def begin(directory: Path): DirectoryLoadRequest =
    val request = new DirectoryLoadRequest(directory)
    requests(directory) = request
    request

  /** Installs `result` when `request` is the latest outstanding generation for a matching directory; false otherwise.
    */
  def install(request: DirectoryLoadRequest, result: Either[Throwable, DirectoryListing]): Boolean =
    val matchesDirectory = result.forall(_.directory == request.directory)
    if !requests.get(request.directory).contains(request) || !matchesDirectory then false
    else
      requests.remove(request.directory)
      knownDirectories = None
      result match
        case Right(listing) =>
          failures.remove(request.directory)
          listings(request.directory) = listing
        case Left(error)    =>
          listings.remove(request.directory)
          failures(request.directory) = error
      true

  /** Forgets `directory`'s snapshot, generation and failure, or every directory's when `None`. */
  def invalidate(directory: Option[Path]): Unit =
    knownDirectories = None
    directory match
      case Some(path) =>
        listings.remove(path)
        requests.remove(path)
        failures.remove(path)
      case None       =>
        listings.clear()
        requests.clear()
        failures.clear()
