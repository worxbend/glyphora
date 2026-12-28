package io.worxbend.tui.runtime

import io.worxbend.tui.core.Event

import java.io.IOException
import java.net.{StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.{SelectionKey, Selector, ServerSocketChannel, SocketChannel}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermissions}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

/** Opt-in out-of-band NDJSON telemetry publisher over a private Unix domain socket (`StandardProtocolFamily.UNIX`).
  *
  * Designed so the TUI render thread **never blocks**:
  *   - All `emit*` methods serialize one bounded NDJSON line (`<= MaxMessageBytes`) and append it to a fixed-capacity
  *     drop-oldest ring buffer (`MaxPending = 1024`). When the buffer is full, the oldest entry is overwritten and
  *     [[droppedCount]] is incremented.
  *   - A single daemon writer thread accepts client connections and drains queued lines over non-blocking channels via
  *     a `Selector`. If a consumer stops reading and its socket send buffer fills up, that client is disconnected so
  *     the writer and other healthy clients keep moving.
  *   - Socket creation refuses symlinks (both parent directory and socket file), creates missing parent directories
  *     with `0700`, and restricts the bound socket file to `0600` (`rw-------`) where POSIX permissions are supported.
  */
final class DevToolsSink private (
    val socketPath: Path,
    server: ServerSocketChannel,
    selector: Selector,
    nanoTime: () => Long,
) extends AutoCloseable:

  import DevToolsSink.{MaxClients, MaxMessageBytes, MaxPending}

  private val queueLock = Object()
  private val ring      = new Array[Array[Byte]](MaxPending)
  private var head      = 0 // guarded by queueLock
  private var count     = 0 // guarded by queueLock

  private val closed     = AtomicBoolean(false)
  private val hasClients = AtomicBoolean(false)
  private val dropped    = AtomicLong(0L)
  private val clients    = ArrayBuffer.empty[SocketChannel] // writer-thread only

  private val writer: Thread = ToolkitThreads.startDaemon("glyphora-devtools-sink")(runLoop())

  /** Total number of telemetry messages dropped due to a full ring buffer or exceeding [[MaxMessageBytes]]. */
  def droppedCount: Long = dropped.get()

  /** Enqueues a `frame_timing` NDJSON record without blocking. */
  def emitFrameTiming(timing: FrameTiming): Unit =
    if !closed.get() then
      enqueue(
        s"""{"type":"frame_timing","tsNanos":${nanoTime()},"frame":${timing.count},"compositionNanos":${timing.compositionNanos},"drawNanos":${timing.drawNanos},"observerNanos":${timing.observerNanos}}\n"""
      )

  /** Enqueues an `event` NDJSON record without blocking. */
  def emitEvent(event: Event): Unit =
    if !closed.get() then
      val kind   = DevToolsSink.eventKind(event)
      val detail = AsciicastRecorder.jsonString(DevToolsSink.eventDetail(event))
      enqueue(s"""{"type":"event","tsNanos":${nanoTime()},"kind":"$kind","detail":$detail}\n""")

  /** Enqueues a `focus` NDJSON record without blocking. */
  def emitFocus(key: Option[String]): Unit =
    if !closed.get() then
      val encoded = key.fold("null")(AsciicastRecorder.jsonString)
      enqueue(s"""{"type":"focus","tsNanos":${nanoTime()},"key":$encoded}\n""")

  /** Enqueues a `log` NDJSON record without blocking. */
  def emitLog(level: LogLevel, source: String, message: String): Unit =
    if !closed.get() then
      val src = AsciicastRecorder.jsonString(source)
      val msg = AsciicastRecorder.jsonString(message)
      enqueue(s"""{"type":"log","tsNanos":${nanoTime()},"level":"${level.toString.toLowerCase(
          java.util.Locale.ROOT
        )}","source":$src,"message":$msg}\n""")

  private def enqueue(line: String): Unit =
    val bytes = line.getBytes(UTF_8)
    if bytes.length > MaxMessageBytes then
      val _ = dropped.incrementAndGet()
    else
      queueLock.synchronized {
        if count == MaxPending then
          ring(head) = bytes
          head = (head + 1) % MaxPending
          val _ = dropped.incrementAndGet()
        else
          val tail = (head + count) % MaxPending
          ring(tail) = bytes
          count += 1
      }
      if hasClients.get() then
        val _ = selector.wakeup()

  private def drainQueue(): Vector[Array[Byte]] =
    queueLock.synchronized {
      if count == 0 then Vector.empty
      else
        val out = Vector.newBuilder[Array[Byte]]
        var i   = 0
        while i < count do
          val idx = (head + i) % MaxPending
          out += ring(idx)
          ring(idx) = Array.emptyByteArray
          i += 1
        head = 0
        count = 0
        out.result()
    }

  private def runLoop(): Unit =
    try
      while !closed.get() do
        val ready =
          try selector.select(DevToolsSink.SelectTimeoutMillis)
          catch case _: IOException => 0
        if ready > 0 then
          val keys = selector.selectedKeys().iterator()
          while keys.hasNext do
            val key = keys.next()
            keys.remove()
            if key.isValid && key.isAcceptable then acceptPending()
        if clients.nonEmpty then
          val batch = drainQueue()
          if batch.nonEmpty then broadcast(batch)
    catch case NonFatal(_) => ()
    finally cleanupChannels()

  private def acceptPending(): Unit =
    var accepting = true
    while accepting && !closed.get() do
      val accepted =
        try Option(server.accept())
        catch case _: IOException => None
      accepted match
        case None         => accepting = false
        case Some(client) =>
          try
            client.configureBlocking(false)
            if clients.size >= MaxClients then
              val evicted = clients.remove(0)
              closeQuietly(evicted)
            clients += client
            hasClients.set(true)
          catch case NonFatal(_) => closeQuietly(client)

  private def broadcast(batch: Vector[Array[Byte]]): Unit =
    val dead = ArrayBuffer.empty[SocketChannel]
    clients.foreach { client =>
      var alive = true
      var i     = 0
      while alive && i < batch.size do
        val buf = ByteBuffer.wrap(batch(i))
        if !tryWriteAll(client, buf) then alive = false
        i += 1
      if !alive then dead += client
    }
    dead.foreach { client =>
      clients -= client
      closeQuietly(client)
    }
    hasClients.set(clients.nonEmpty)

  /** Writes `buf` non-blockingly within a tiny bounded retry budget; disconnects slow/stalled clients instead of
    * blocking the writer thread.
    */
  private def tryWriteAll(client: SocketChannel, buf: ByteBuffer): Boolean =
    var stalls = 0
    var ok     = true
    try
      while ok && buf.hasRemaining do
        val written = client.write(buf)
        if written == 0 then
          stalls += 1
          if stalls >= DevToolsSink.MaxWriteStalls then ok = false
          else Thread.onSpinWait()
        else stalls = 0
      ok
    catch case _: IOException => false

  private def cleanupChannels(): Unit =
    clients.foreach(closeQuietly)
    clients.clear()
    closeQuietly(selector)
    closeQuietly(server)
    deleteSocketIfOurs()

  private def closeQuietly(closeable: AutoCloseable): Unit =
    try closeable.close()
    catch case NonFatal(_) => ()

  private def deleteSocketIfOurs(): Unit =
    try
      if Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(socketPath) then
        val _ = Files.deleteIfExists(socketPath)
    catch case NonFatal(_) => ()

  /** Stops the writer thread, disconnects clients, closes the listening socket, and removes the socket file.
    * Idempotent.
    */
  override def close(): Unit =
    if closed.compareAndSet(false, true) then
      val _ = selector.wakeup()
      closeQuietly(server)
      try writer.join(DevToolsSink.CloseJoinMillis)
      catch case _: InterruptedException => Thread.currentThread().interrupt()
      cleanupChannels()

object DevToolsSink:

  /** Environment variable that enables `DevToolsSink` when `RunnerConfig.devToolsSocket` is unset. */
  val EnvVar: String = "GLYPHORA_DEVTOOLS_SOCKET"

  /** Maximum number of queued NDJSON lines retained before the oldest are dropped. */
  val MaxPending: Int = 1024

  /** Maximum serialized UTF-8 byte length of one NDJSON line. */
  val MaxMessageBytes: Int = 16_384

  private val MaxClients: Int           = 4
  private val SelectTimeoutMillis: Long = 50L
  private val CloseJoinMillis: Long     = 1000L
  private val MaxWriteStalls: Int       = 32

  /** The socket path named by `GLYPHORA_DEVTOOLS_SOCKET`, if set and non-empty. */
  def envPath(env: Map[String, String] = sys.env): Option[Path] =
    env.get(EnvVar).map(_.trim).filter(_.nonEmpty).map(Path.of(_))

  /** Safely creates and binds a private Unix domain socket at `path`.
    *
    * Rejects symbolic links for both the socket path and its parent directory, creates missing parent directories with
    * owner-only `0700` permissions, refuses to overwrite regular files or directories, and restricts the bound socket
    * file to `0600` (`rw-------`) on POSIX filesystems.
    */
  def open(path: Path, nanoTime: () => Long = () => System.nanoTime()): Either[IOException, DevToolsSink] =
    try
      val normalized = path.toAbsolutePath.normalize()
      prepareParentDirectory(normalized)
      prepareSocketSlot(normalized)

      val server   = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      val selector = Selector.open()
      try
        server.configureBlocking(false)
        server.bind(UnixDomainSocketAddress.of(normalized))
        restrictPermissions(normalized, "rw-------")
        val _ = server.register(selector, SelectionKey.OP_ACCEPT)
        Right(new DevToolsSink(normalized, server, selector, nanoTime))
      catch
        case error: Throwable =>
          try selector.close()
          catch case NonFatal(cleanup) => error.addSuppressed(cleanup)
          try server.close()
          catch case NonFatal(cleanup) => error.addSuppressed(cleanup)
          throw error
    catch
      case error: IOException => Left(error)
      case NonFatal(error)    => Left(IOException(s"failed to open DevTools socket $path: ${error.getMessage}", error))

  private def prepareParentDirectory(path: Path): Unit =
    Option(path.getParent).foreach { parent =>
      if Files.isSymbolicLink(parent) then throw IOException(s"refusing to bind DevTools socket under symlink: $parent")
      if Files.exists(parent, LinkOption.NOFOLLOW_LINKS) then
        if !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) then
          throw IOException(s"DevTools socket parent is not a directory: $parent")
      else
        try
          val dirAttr = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
          val _       = Files.createDirectories(parent, dirAttr)
        catch
          case _: UnsupportedOperationException =>
            val _ = Files.createDirectories(parent)
        restrictPermissions(parent, "rwx------")
    }

  private def prepareSocketSlot(path: Path): Unit =
    if Files.isSymbolicLink(path) then throw IOException(s"refusing to bind DevTools socket through symlink: $path")
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if attrs.isRegularFile || attrs.isDirectory || attrs.isSymbolicLink then
        throw IOException(s"refusing to overwrite existing non-socket path: $path")
      val _     = Files.deleteIfExists(path)

  private def restrictPermissions(path: Path, posixSpec: String): Unit =
    try
      val _ = Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(posixSpec))
    catch case _: UnsupportedOperationException => ()

  private def eventKind(event: Event): String =
    event match
      case _: Event.Key                => "key"
      case _: Event.KeyRelease         => "key_release"
      case _: Event.Mouse              => "mouse"
      case _: Event.Paste              => "paste"
      case _: Event.Resize             => "resize"
      case _: Event.ColorSchemeChanged => "color_scheme"
      case Event.FocusGained           => "focus_gained"
      case Event.FocusLost             => "focus_lost"
      case Event.Tick                  => "tick"
      case Event.Interrupt             => "interrupt"
      case Event.EndOfInput            => "end_of_input"

  private def eventDetail(event: Event): String =
    event match
      case Event.Key(key)                   => s"${key.code}:${key.modifiers}"
      case Event.KeyRelease(key)            => s"${key.code}:${key.modifiers}"
      case Event.Mouse(mouse)               => s"${mouse.kind}@${mouse.position.x},${mouse.position.y}"
      case Event.Paste(text)                => s"len=${text.length}"
      case Event.Resize(size)               => s"${size.width}x${size.height}"
      case Event.ColorSchemeChanged(scheme) => scheme.toString
      case Event.FocusGained                => "gained"
      case Event.FocusLost                  => "lost"
      case Event.Tick                       => "tick"
      case Event.Interrupt                  => "interrupt"
      case Event.EndOfInput                 => "eof"
