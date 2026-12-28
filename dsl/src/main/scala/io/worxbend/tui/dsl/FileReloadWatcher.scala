package io.worxbend.tui.dsl

import io.worxbend.tui.runtime.RenderThread

import java.nio.charset.StandardCharsets
import java.nio.file.{
  ClosedWatchServiceException,
  FileSystems,
  Files,
  LinkOption,
  Path,
  StandardWatchEventKinds,
  WatchService,
}
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.Using
import scala.util.control.NonFatal

/** Daemon-thread `WatchService` watcher that reloads a single regular file with debouncing, canonical path and size
  * validation, and render-thread delivery onto the captured [[RenderThread.RenderLoop]].
  *
  * Ownership: construct on the render thread (or pass an explicit `loop`). Call [[close]] to interrupt the daemon
  * thread and release the underlying `WatchService`; [[close]] is idempotent and safe from any thread.
  */
final class FileReloadWatcher private (
    target: Path,
    watchService: WatchService,
    thread: Thread,
    closed: AtomicBoolean,
) extends AutoCloseable:

  /** The normalized absolute path being watched. */
  def path: Path = target

  /** True once [[close]] has been called. */
  def isClosed: Boolean = closed.get()

  /** Stops watching, interrupts the daemon thread, and closes the underlying `WatchService`. Idempotent. */
  override def close(): Unit =
    if closed.compareAndSet(false, true) then
      try watchService.close()
      catch case NonFatal(_) => ()
      thread.interrupt()
      if Thread.currentThread() ne thread then
        try thread.join(250L)
        catch case _: InterruptedException => Thread.currentThread().interrupt()

object FileReloadWatcher:

  /** Default maximum file size loaded by watchers and [[Stylesheet.fromFile]] (256 KiB). */
  val MaxFileBytes: Int = 256 * 1024

  /** Default debounce interval for coalescing rapid editor writes. */
  val DefaultDebounce: FiniteDuration = 100.millis

  /** Starts watching `path` on a daemon thread, debouncing rapid saves and delivering bounded UTF-8 file contents (or
    * validation errors) onto the captured [[RenderThread.RenderLoop]].
    *
    * Watches the target's parent directory and filters events to the exact normalized target filename. Symlinks,
    * directories, and files larger than `maxBytes` are rejected before reading into memory.
    */
  def watch(
      path: Path,
      onReload: Either[String, String] => Unit,
      debounce: FiniteDuration = DefaultDebounce,
      maxBytes: Int = MaxFileBytes,
      loop: RenderThread.RenderLoop = RenderThread.capture(),
  ): Either[String, FileReloadWatcher] =
    val normalized = path.toAbsolutePath.normalize
    val parent     = Option(normalized.getParent)
    val fileName   = Option(normalized.getFileName)
    (parent, fileName) match
      case (Some(dir), Some(name)) =>
        if !Files.isDirectory(dir) then Left(s"watch directory does not exist: $dir")
        else if maxBytes <= 0 then Left(s"maxBytes must be positive, was $maxBytes")
        else
          try
            val service       = FileSystems.getDefault.newWatchService()
            val _             = dir.register(
              service,
              StandardWatchEventKinds.ENTRY_CREATE,
              StandardWatchEventKinds.ENTRY_MODIFY,
            )
            val closed        = AtomicBoolean(false)
            val debounceNanos = math.max(0L, debounce.toNanos)
            val thread        = new Thread(
              () => runLoop(service, normalized, name, closed, debounceNanos, maxBytes, loop, onReload),
              s"glyphora-reload-${name.toString}",
            )
            thread.setDaemon(true)
            thread.start()
            Right(new FileReloadWatcher(normalized, service, thread, closed))
          catch
            case NonFatal(error) =>
              Left(
                s"could not start file watcher for $normalized: ${Option(error.getMessage).getOrElse(error.toString)}"
              )
      case _                       =>
        Left(s"cannot watch path without parent directory and filename: $normalized")

  /** Reads a regular, non-symlink file into a UTF-8 string, refusing paths outside their parent's canonical directory
    * or files larger than `maxBytes`.
    */
  def readBoundedUtf8(path: Path, maxBytes: Int = MaxFileBytes): Either[String, String] =
    val normalized = path.toAbsolutePath.normalize
    val parent     = Option(normalized.getParent)
    val fileName   = Option(normalized.getFileName)
    (parent, fileName) match
      case (Some(dir), Some(name)) =>
        try
          if !Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) then Left(s"file does not exist: $normalized")
          else if Files.isSymbolicLink(normalized) then Left(s"refusing to read symlink: $normalized")
          else
            val attrs = Files.readAttributes(normalized, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
            if !attrs.isRegularFile then Left(s"refusing to read non-regular file: $normalized")
            else if attrs.size() > maxBytes.toLong then
              Left(s"file exceeds maximum size of $maxBytes bytes: $normalized")
            else
              val realParent = dir.toRealPath()
              val realTarget = normalized.toRealPath(LinkOption.NOFOLLOW_LINKS)
              if realTarget != realParent.resolve(name) then Left(s"canonical path mismatch for $normalized")
              else readStreamBounded(realTarget, maxBytes)
        catch
          case NonFatal(error) =>
            Left(s"failed to read $normalized: ${Option(error.getMessage).getOrElse(error.toString)}")
      case _                       =>
        Left(s"invalid file path: $normalized")

  private def readStreamBounded(realTarget: Path, maxBytes: Int): Either[String, String] =
    Using.resource(Files.newInputStream(realTarget, LinkOption.NOFOLLOW_LINKS)) { stream =>
      val buffer = new Array[Byte](math.min(8192, maxBytes + 1))
      val out    = new java.io.ByteArrayOutputStream()
      var total  = 0
      var done   = false
      var tooBig = false
      while !done && !tooBig do
        val read = stream.read(buffer)
        if read < 0 then done = true
        else
          total += read
          if total > maxBytes then tooBig = true
          else out.write(buffer, 0, read)
      if tooBig then Left(s"file exceeds maximum size of $maxBytes bytes: $realTarget")
      else Right(new String(out.toByteArray, StandardCharsets.UTF_8))
    }

  private def runLoop(
      service: WatchService,
      target: Path,
      targetFileName: Path,
      closed: AtomicBoolean,
      debounceNanos: Long,
      maxBytes: Int,
      loop: RenderThread.RenderLoop,
      onReload: Either[String, String] => Unit,
  ): Unit =
    var pendingDeadline = Option.empty[Long]

    def drainKeyEvents(key: java.nio.file.WatchKey): Boolean =
      var relevant = false
      val events   = key.pollEvents()
      val iter     = events.iterator()
      while iter.hasNext do
        val event = iter.next()
        val kind  = event.kind()
        if kind == StandardWatchEventKinds.OVERFLOW then relevant = true
        else
          event.context() match
            case name: Path if name.getFileName == targetFileName => relevant = true
            case _                                                => ()
      val valid    = key.reset()
      if !valid then closed.set(true)
      relevant

    def deliver(): Unit =
      val result = readBoundedUtf8(target, maxBytes)
      if !closed.get() then
        try
          val _ = loop.execute(onReload(result))
        catch case _: RejectedExecutionException => ()

    try
      while !closed.get() do
        pendingDeadline match
          case None           =>
            val key = service.take()
            if drainKeyEvents(key) then
              if debounceNanos <= 0L then deliver()
              else pendingDeadline = Some(System.nanoTime() + debounceNanos)
          case Some(deadline) =>
            val remainingNanos = deadline - System.nanoTime()
            if remainingNanos <= 0L then
              pendingDeadline = None
              deliver()
            else
              val waitMs = math.max(1L, (remainingNanos + 999_999L) / 1_000_000L)
              val maybe  = Option(service.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS))
              maybe match
                case Some(key) =>
                  if drainKeyEvents(key) then pendingDeadline = Some(System.nanoTime() + debounceNanos)
                case None      =>
                  pendingDeadline = None
                  deliver()
    catch
      case _: ClosedWatchServiceException => ()
      case _: InterruptedException        => ()
    finally
      closed.set(true)
      try service.close()
      catch case NonFatal(_) => ()
