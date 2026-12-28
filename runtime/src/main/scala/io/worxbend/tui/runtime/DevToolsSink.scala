package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Event, KeyCode}

import java.io.IOException
import java.net.{StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.{SelectionKey, Selector, ServerSocketChannel, SocketChannel}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.{BasicFileAttributes, PosixFileAttributes, PosixFilePermission, PosixFilePermissions}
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
  *     the writer and other healthy clients keep moving. When [[MaxClients]] are already connected, new connections are
  *     rejected rather than evicting healthy clients.
  *   - Socket creation refuses symlinks (both parent directory and socket file), requires existing parent directories
  *     to be owner-owned with `0700` permissions (creating missing ones with `0700`), and restricts the bound socket
  *     file to `0600` (`rw-------`) where POSIX permissions are supported.
  */
final class DevToolsSink private (
    val socketPath: Path,
    server: ServerSocketChannel,
    selector: Selector,
    nanoTime: () => Long,
    socketFileKey: Option[AnyRef],
) extends AutoCloseable:

  import DevToolsSink.{MaxClients, MaxMessageBytes, MaxPending}

  private val queueLock = Object()
  private val ring      = new Array[Array[Byte]](MaxPending)
  private var head      = 0 // guarded by queueLock
  private var count     = 0 // guarded by queueLock

  private val closed     = AtomicBoolean(false)
  private val cleanedUp  = AtomicBoolean(false)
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

  /** Enqueues an `event` NDJSON record without blocking. Character payloads are redacted to avoid leaking typed
    * secrets.
    */
  def emitEvent(event: Event): Unit =
    if !closed.get() then
      val rawDetail = DevToolsSink.eventDetail(event)
      if rawDetail.length > MaxMessageBytes then
        val _ = dropped.incrementAndGet()
      else
        val kind   = DevToolsSink.eventKind(event)
        val detail = AsciicastRecorder.jsonString(rawDetail)
        enqueue(s"""{"type":"event","tsNanos":${nanoTime()},"kind":"$kind","detail":$detail}\n""")

  /** Enqueues a `focus` NDJSON record without blocking. */
  def emitFocus(key: Option[String]): Unit =
    if !closed.get() then
      key match
        case Some(k) if k.length > MaxMessageBytes =>
          val _ = dropped.incrementAndGet()
        case other                                 =>
          val encoded = other.fold("null")(AsciicastRecorder.jsonString)
          enqueue(s"""{"type":"focus","tsNanos":${nanoTime()},"key":$encoded}\n""")

  /** Enqueues a `log` NDJSON record without blocking. */
  def emitLog(level: LogLevel, source: String, message: String): Unit =
    if !closed.get() then
      if source.length > MaxMessageBytes || message.length > MaxMessageBytes ||
        source.length.toLong + message.length.toLong > MaxMessageBytes.toLong
      then
        val _ = dropped.incrementAndGet()
      else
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
            if clients.size >= MaxClients then closeQuietly(client)
            else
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
    if cleanedUp.compareAndSet(false, true) then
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
      if DevToolsSink.isOwnSocket(socketPath, socketFileKey) then
        val _ = Files.deleteIfExists(socketPath)
    catch case NonFatal(_) => ()

  /** Stops the writer thread, disconnects clients, closes the listening socket, and removes the socket file.
    * Idempotent.
    */
  override def close(): Unit =
    if closed.compareAndSet(false, true) then
      val _           = selector.wakeup()
      closeQuietly(server)
      var interrupted = false
      try writer.join(DevToolsSink.CloseJoinMillis)
      catch
        case _: InterruptedException =>
          interrupted = true
          Thread.currentThread().interrupt()
      if writer.isAlive then
        writer.interrupt()
        if !interrupted then
          try writer.join(DevToolsSink.CloseJoinMillis)
          catch case _: InterruptedException => Thread.currentThread().interrupt()
      if !writer.isAlive then cleanupChannels()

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
  private val UnixFileTypeMask: Int     = 0xf000
  private val UnixSocketMode: Int       = 0xc000

  /** The socket path named by `GLYPHORA_DEVTOOLS_SOCKET`, if set and non-empty. */
  def envPath(env: Map[String, String] = sys.env): Option[Path] =
    env.get(EnvVar).map(_.trim).filter(_.nonEmpty).map(Path.of(_))

  /** Safely creates and binds a private Unix domain socket at `path`.
    *
    * Rejects symbolic links for both the socket path and its parent directory, requires existing parent directories to
    * be owned by the current user with `0700` permissions, creates missing parent directories with owner-only `0700`
    * permissions, refuses to overwrite regular files, directories, FIFOs, or device nodes, and restricts the bound
    * socket file to `0600` (`rw-------`) on POSIX filesystems.
    */
  def open(path: Path, nanoTime: () => Long = () => System.nanoTime()): Either[IOException, DevToolsSink] =
    try
      val normalized = path.toAbsolutePath.normalize()
      prepareParentDirectory(normalized)
      prepareSocketSlot(normalized)

      val server        = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      val selector      = Selector.open()
      var bound         = false
      var socketFileKey = Option.empty[AnyRef]
      try
        server.configureBlocking(false)
        server.bind(UnixDomainSocketAddress.of(normalized))
        bound = true
        socketFileKey = readFileKey(normalized)
        restrictPermissions(normalized, "rw-------")
        val _ = server.register(selector, SelectionKey.OP_ACCEPT)
        Right(new DevToolsSink(normalized, server, selector, nanoTime, socketFileKey))
      catch
        case error: Throwable =>
          if bound then
            try
              if isOwnSocket(normalized, socketFileKey) then
                val _ = Files.deleteIfExists(normalized)
            catch case NonFatal(cleanup) => error.addSuppressed(cleanup)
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
        validateExistingParentDirectory(parent)
      else
        try
          val dirAttr = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
          val _       = Files.createDirectories(parent, dirAttr)
        catch
          case _: UnsupportedOperationException =>
            val _ = Files.createDirectories(parent)
        restrictPermissions(parent, "rwx------")
    }

  private def validateExistingParentDirectory(parent: Path): Unit =
    try
      val attrs       = Files.readAttributes(parent, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)
      val currentUser = Option(System.getProperty("user.name")).filter(_.nonEmpty)
      currentUser.foreach { user =>
        if attrs.owner().getName != user then
          throw IOException(s"DevTools socket parent directory is not owned by $user: $parent")
      }
      val perms       = attrs.permissions()
      if perms.contains(PosixFilePermission.GROUP_WRITE) || perms.contains(PosixFilePermission.OTHERS_WRITE) then
        throw IOException(s"DevTools socket parent directory is group/world-writable: $parent")
      if perms.contains(PosixFilePermission.GROUP_READ) || perms.contains(PosixFilePermission.GROUP_EXECUTE) ||
        perms.contains(PosixFilePermission.OTHERS_READ) || perms.contains(PosixFilePermission.OTHERS_EXECUTE)
      then throw IOException(s"DevTools socket parent directory must restrict group/other access (0700): $parent")
    catch case _: UnsupportedOperationException => ()

  private def prepareSocketSlot(path: Path): Unit =
    if Files.isSymbolicLink(path) then throw IOException(s"refusing to bind DevTools socket through symlink: $path")
    if Files.exists(path, LinkOption.NOFOLLOW_LINKS) then
      val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if !attrs.isOther || attrs.isRegularFile || attrs.isDirectory || attrs.isSymbolicLink then
        throw IOException(s"refusing to overwrite existing non-socket path: $path")
      if isUnixSocketMode(path).contains(false) then
        throw IOException(s"refusing to remove non-socket special file: $path")
      if !isOwnedByCurrentUser(path) then throw IOException(s"refusing to remove socket owned by another user: $path")
      val _     = Files.deleteIfExists(path)

  private def isUnixSocketMode(path: Path): Option[Boolean] =
    try
      Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) match
        case mode: java.lang.Integer => Some((mode.intValue & UnixFileTypeMask) == UnixSocketMode)
        case _                       => None
    catch
      case _: UnsupportedOperationException => None
      case _: IllegalArgumentException      => None

  private def isOwnedByCurrentUser(path: Path): Boolean =
    try
      val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).getName
      Option(System.getProperty("user.name")).filter(_.nonEmpty).forall(_ == owner)
    catch case _: UnsupportedOperationException => true

  private def readFileKey(path: Path): Option[AnyRef] =
    try Option(Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey())
    catch case NonFatal(_) => None

  private def isOwnSocket(path: Path, expectedKey: Option[AnyRef]): Boolean =
    try
      if !Files.exists(path, LinkOption.NOFOLLOW_LINKS) then false
      else
        val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if !attrs.isOther || attrs.isRegularFile || attrs.isDirectory || attrs.isSymbolicLink then false
        else if isUnixSocketMode(path).contains(false) then false
        else expectedKey.forall(key => Option(attrs.fileKey()).contains(key))
    catch case NonFatal(_) => false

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

  private def keyCodeDetail(code: KeyCode): String =
    code match
      case _: KeyCode.Char => "Char"
      case other           => other.toString

  private def eventDetail(event: Event): String =
    event match
      case Event.Key(key)                   => s"${keyCodeDetail(key.code)}:${key.modifiers.show}"
      case Event.KeyRelease(key)            => s"${keyCodeDetail(key.code)}:${key.modifiers.show}"
      case Event.Mouse(mouse)               => s"${mouse.kind}@${mouse.position.x},${mouse.position.y}"
      case Event.Paste(text)                => s"len=${text.length}"
      case Event.Resize(size)               => s"${size.width}x${size.height}"
      case Event.ColorSchemeChanged(scheme) => scheme.toString
      case Event.FocusGained                => "gained"
      case Event.FocusLost                  => "lost"
      case Event.Tick                       => "tick"
      case Event.Interrupt                  => "interrupt"
      case Event.EndOfInput                 => "eof"
