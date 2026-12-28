package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Event, GlyphSupport, Position, Size, Widget}

import java.io.{IOException, InputStream, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.duration.Duration
import scala.util.control.NonFatal

/** Transport-agnostic [[Backend]] over an arbitrary `(InputStream, OutputStream)` pair — for SSH channels, WebSocket
  * bridges, loopback pipes, and multi-session server hosting.
  *
  * Unlike [[JLine3Backend]], this backend performs **zero** process-global mutations: it never touches `System.in`,
  * `System.out`, `System.err`, controlling TTY attributes, `TerminalBuilder` system properties, or OS signals. Multiple
  * sessions may run concurrently in the same JVM with completely independent environments, sizes, baselines, and input
  * decoders.
  *
  * Reuses [[InputDecoder]], [[FrameEncoder]], [[FrameBaseline]], and [[GraphicsLayer]] directly.
  *
  * '''Threading and ownership.''' Every write to `out` is strictly serialized under a private lock, so concurrent
  * [[wake]], [[emergencyRestore]], or [[close]] calls cannot interleave ANSI sequences. [[postResize]], [[wake]],
  * [[requestFullRedraw]], [[emergencyRestore]], and [[close]] are safe from any thread; [[readEvent]] and [[draw]] run
  * on the owning session's render thread.
  */
final class StreamBackend(
    in: InputStream,
    out: OutputStream,
    initialSize: Size,
    env: Map[String, String] = Map.empty,
    colorDepth: Option[ColorDepth] = None,
    glyphs: Option[GlyphSupport] = None,
) extends Backend:

  private val resolvedColorDepth: ColorDepth = colorDepth.getOrElse(ColorDepth.detect(env))

  /** The glyph floor established for this session (explicit override, else detected from `env`). */
  val glyphSupport: GlyphSupport = glyphs.getOrElse(TerminalGlyphs.detect(env))

  private val resolvedCapabilities: TerminalCapabilities =
    JLine3Backend.gatedByEnvironment(TerminalCapabilities.unknown, env)

  private val notificationProtocol: Option[DesktopNotificationProtocol] = DesktopNotificationProtocol.detect(env)

  private val writeLock  = Object()
  private val wakeSignal = Object()

  private val closed              = AtomicBoolean(false)
  private val woken               = AtomicBoolean(false)
  private val pendingResize       = AtomicReference[Option[Size]](None)
  private val fullRedrawRequested = RedrawRequest()

  @volatile private var terminalSize: Size                     = initialSize
  @volatile private var rawMode: Boolean                       = false
  @volatile private var alternateScreen: Boolean               = false
  @volatile private var mouseCapture: Option[MouseCaptureMode] = None
  @volatile private var cursorHidden: Boolean                  = false
  @volatile private var cursorBlinkSuppressed: Boolean         = false
  @volatile private var keyEventTypesActive: Boolean           = false
  @volatile private var keyboardOwned: Boolean                 = false
  @volatile private var cursorShape: CursorShape               = CursorShape.Default
  @volatile private var pointerShape: PointerShape             = PointerShape.Default
  @volatile private var taskbarState: TaskbarState             = TaskbarState.Cleared
  @volatile private var inlineRows: Int                        = 0
  @volatile private var lastDeliveredResize: Option[Size]      = None

  private val baseline     = FrameBaseline()
  private val graphics     = GraphicsLayer()
  private val frameEncoder = FrameEncoder(resolvedColorDepth)
  private val titleStack   = TitleStack(sequence => Backend.attempt(write(sequence)))

  // Render-thread-only UTF-8 decoder + lazy daemon reader feeding a bounded byte queue.
  // A daemon reader guarantees exact EOF detection on every InputStream (including ByteArrayInputStream and
  // PipedInputStream) with zero idle polling wakeups, while keeping wake()/postResize()/close() sub-millisecond.
  private val utf8Decoder                      = StreamBackend.Utf8CharDecoder()
  private val readerStarted                    = AtomicBoolean(false)
  private val readerThread                     = AtomicReference[Option[Thread]](None)
  private val byteBuf                          = new Array[Byte](StreamBackend.ReadBufferSize)
  private var bufHead                          = 0     // guarded by wakeSignal
  private var bufCount                         = 0     // guarded by wakeSignal
  private var streamEof                        = false // guarded by wakeSignal
  private var readFailure: Option[IOException] = None  // guarded by wakeSignal
  private val decoder                          = InputDecoder(
    timeoutMillis => readCodeUnit(timeoutMillis),
    escapeTimeoutMillis = EnvironmentOverrides.escapeDelayMillis(env),
  )

  override def usesProcessStdio: Boolean = false

  override def capabilities: TerminalCapabilities = resolvedCapabilities

  override def size: Either[BackendError, Size] = Right(terminalSize)

  override def draw(buffer: Buffer): Either[BackendError, Unit] =
    val forced  = fullRedrawRequested.claim()
    val erasing = baseline.clearsOnShrink(buffer.area)
    val result  = Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        val erase       =
          if !erasing then ""
          else if alternateScreen then AnsiSequences.ClearScreen
          else if inlineRows > 0 then
            AnsiSequences.moveTo(0, math.max(0, terminalSize.height - inlineRows)) +
              AnsiSequences.clear(ClearType.AfterCursor)
          else ""
        val source      = baseline.prepareFor(buffer.area, forced || erasing)
        val passthrough = EnvironmentOverrides.tmuxPassthroughActive(env)
        val pictures    = graphics.compose(
          buffer,
          ImageProtocol.select(resolvedCapabilities),
          repaintAll = source == FrameSource.RepaintAll,
          tmuxPassthrough = passthrough,
        )
        val body        = source match
          case FrameSource.DiffAgainst(previous) => frameEncoder.encode(previous, buffer)
          case FrameSource.RepaintAll            => frameEncoder.encodeAll(buffer)
        val frame       =
          if body.nonEmpty || erasing || !pictures.isEmpty then
            AnsiSequences.frame(
              erase + pictures.before + body + pictures.after,
              resolvedCapabilities.synchronizedOutput.usable,
            )
          else ""
        if frame.nonEmpty then writeUnlocked(frame)
        pictures.commit()
        baseline.commit(buffer)
      }
    }
    if result.isLeft then requestFullRedraw()
    result

  override def enableRawMode(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        if !rawMode then
          writeUnlocked(AnsiSequences.SaveCursor)
          rawMode = true
        if resolvedCapabilities.bracketedPaste.usable then writeUnlocked(AnsiSequences.EnableBracketedPaste)
        if resolvedCapabilities.focusReporting.usable then writeUnlocked(AnsiSequences.EnableFocusReporting)
        acquireKeyboardUnlocked()
        if resolvedCapabilities.colorSchemeUpdates.usable then writeUnlocked(AnsiSequences.EnableColorSchemeUpdates)
        if resolvedCapabilities.unicodeWidth.usable then writeUnlocked(AnsiSequences.EnableUnicodeWidth)
        if resolvedCapabilities.inBandResize == Support.Yes then writeUnlocked(AnsiSequences.EnableInBandResize)
      }
    }

  override def disableRawMode(): Either[BackendError, Unit] =
    writeLock.synchronized {
      if !rawMode then Left(BackendError.NotInRawMode)
      else
        var failure                      = Option.empty[BackendError]
        def release(step: => Unit): Unit =
          Backend.attempt(step).left.foreach(error => if failure.isEmpty then failure = Some(error))
        release(releaseKeyboardUnlocked())
        release(writeUnlocked(AnsiSequences.DisableFocusReporting))
        release(writeUnlocked(AnsiSequences.DisableBracketedPaste))
        release(writeUnlocked(AnsiSequences.DisableColorSchemeUpdates))
        release(writeUnlocked(AnsiSequences.DisableUnicodeWidth))
        release(writeUnlocked(AnsiSequences.DisableInBandResize))
        release(writeUnlocked(AnsiSequences.RestoreCursor))
        if failure.isEmpty then
          rawMode = false
          keyEventTypesActive = false
        failure.fold[Either[BackendError, Unit]](Right(()))(Left(_))
    }

  override def enableKeyEventTypes(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        if resolvedCapabilities.kittyKeyboard.usable then
          releaseKeyboardUnlocked()
          writeUnlocked(AnsiSequences.PushKittyKeyboardEvents)
          keyboardOwned = true
          keyEventTypesActive = true
      }
    }

  override def enterAlternateScreen(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        releaseKeyboardUnlocked()
        writeUnlocked(AnsiSequences.EnterAlternateScreen)
        alternateScreen = true
        if rawMode then acquireKeyboardUnlocked()
        writeUnlocked(AnsiSequences.clear(ClearType.All))
        requestFullRedraw()
      }
    }

  override def leaveAlternateScreen(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        releaseKeyboardUnlocked()
        writeUnlocked(AnsiSequences.LeaveAlternateScreen)
        alternateScreen = false
        if rawMode then acquireKeyboardUnlocked()
      }
    }

  override def reserveInlineRows(rows: Int): Either[BackendError, Unit] =
    if rows <= 0 then Right(())
    else
      val bounded = math.min(rows, InputDecoder.MaxWindowDimension)
      Backend.attempt {
        writeLock.synchronized {
          ensureOpen()
          writeUnlocked("\n".repeat(bounded))
          inlineRows = bounded
          requestFullRedraw()
        }
      }

  override def enableMouseCapture(): Either[BackendError, Unit] = enableMouseCapture(MouseCaptureMode.Buttons)

  override def enableMouseCapture(mode: MouseCaptureMode): Either[BackendError, Unit] =
    EnvironmentOverrides.mouseMode(mode, env) match
      case MouseCaptureMode.Off if mode == MouseCaptureMode.Off => disableMouseCapture()
      case MouseCaptureMode.Off                                 => Right(())
      case allowed                                              =>
        Backend.attempt {
          writeLock.synchronized {
            ensureOpen()
            val sequence =
              if mouseCapture.contains(MouseCaptureMode.AllMotion) && allowed == MouseCaptureMode.Buttons then
                AnsiSequences.disablePrivateMode(1003) + AnsiSequences.enableMouseCapture(allowed)
              else AnsiSequences.enableMouseCapture(allowed)
            writeUnlocked(sequence)
            mouseCapture = Some(allowed)
          }
        }

  override def disableMouseCapture(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        writeUnlocked(AnsiSequences.DisableMouseCapture)
        mouseCapture = None
      }
    }

  override def hideCursor(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        writeUnlocked(AnsiSequences.HideCursor)
        cursorHidden = true
      }
    }

  override def showCursor(): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        writeUnlocked(AnsiSequences.ShowCursor)
        cursorHidden = false
      }
    }

  override def setCursorPosition(position: Position): Either[BackendError, Unit] =
    Backend.attempt(write(AnsiSequences.moveTo(position.x, position.y)))

  override def setCursorBlink(blinking: Boolean): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        writeUnlocked(if blinking then AnsiSequences.EnableCursorBlink else AnsiSequences.DisableCursorBlink)
        cursorBlinkSuppressed = !blinking
      }
    }

  override def setCursorShape(shape: CursorShape): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        writeUnlocked(AnsiSequences.cursorShape(shape))
        cursorShape = shape
      }
    }

  override def setPointerShape(shape: PointerShape): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        if resolvedCapabilities.pointerShapes.usable then writeUnlocked(AnsiSequences.pointerShape(shape))
        pointerShape = shape
      }
    }

  override def notifyDesktop(title: String, body: String): Either[BackendError, Unit] =
    Backend.attempt {
      if resolvedCapabilities.desktopNotifications.usable then
        notificationProtocol.foreach(protocol => write(AnsiSequences.desktopNotification(protocol, title, body)))
    }

  override def setTaskbarProgress(progress: Option[Double]): Either[BackendError, Unit] =
    setTaskbarState(TaskbarState.fromProgress(progress))

  override def setTaskbarState(state: TaskbarState): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        if resolvedCapabilities.taskbarProgress.usable then writeUnlocked(AnsiSequences.taskbarState(state))
        taskbarState = state
      }
    }

  override def clearRegion(kind: ClearType): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        try writeUnlocked(AnsiSequences.clear(kind))
        finally requestFullRedraw()
      }
    }

  override def scrollRegionUp(region: RowRange, lines: Int): Either[BackendError, Unit] =
    scrollRegion(region, lines, ScrollDirection.Up)

  override def scrollRegionDown(region: RowRange, lines: Int): Either[BackendError, Unit] =
    scrollRegion(region, lines, ScrollDirection.Down)

  override def scrollRegion(region: RowRange, lines: Int, direction: ScrollDirection): Either[BackendError, Unit] =
    if lines <= 0 then Right(())
    else
      val result = writeLock.synchronized {
        ScrollRegions.fits(region, terminalSize).flatMap { _ =>
          Backend.attempt {
            ensureOpen()
            val pictures = graphics.forgetAll(
              ImageProtocol.select(resolvedCapabilities),
              tmuxPassthrough = EnvironmentOverrides.tmuxPassthroughActive(env),
            )
            if !pictures.isEmpty then writeUnlocked(pictures.before)
            pictures.commit()
            writeUnlocked(
              AnsiSequences.setScrollRegion(region.top, region.bottom) +
                ScrollDirection.sequence(direction, lines) +
                AnsiSequences.ResetScrollRegion
            )
            baseline.shift(region, lines, direction)
          }
        }
      }
      if result.isLeft then requestFullRedraw()
      result

  override def appendLines(n: Int): Either[BackendError, Unit] =
    if n <= 0 then Right(())
    else
      Backend.attempt {
        writeLock.synchronized {
          ensureOpen()
          try writeUnlocked(AnsiSequences.scrollUp(n))
          finally requestFullRedraw()
        }
      }

  override def copyToClipboard(text: String): Either[BackendError, Unit] =
    Backend.attempt(write(AnsiSequences.clipboardCopy(text)))

  override def setTitle(title: String): Either[BackendError, Unit] = titleStack.set(title)

  override def writeRaw(sequence: String): Either[BackendError, Unit] =
    Backend.attempt(write(sequence))

  override def printAbove(lines: Seq[String]): Either[BackendError, Unit] =
    Backend.attempt {
      writeLock.synchronized {
        ensureOpen()
        val buf = StringBuilder()
        lines.foreach { line =>
          buf ++= AnsiSequences.stripControls(line)
          buf ++= "\r\n"
        }
        writeUnlocked(buf.result())
      }
    }

  override def insertBefore(height: Int, widget: Widget): Either[BackendError, Unit] =
    if height <= 0 then Right(())
    else
      val bounded = math.min(height, InputDecoder.MaxWindowDimension)
      Backend.attempt(Backend.renderBlock(terminalSize.width, bounded, widget)).flatMap { buffer =>
        Backend.attempt {
          writeLock.synchronized {
            ensureOpen()
            val buf = StringBuilder()
            var y   = 0
            while y < bounded do
              buf ++= frameEncoder.encodeRow(buffer, y)
              buf ++= "\r\n"
              y += 1
            writeUnlocked(buf.result())
          }
        }
      }

  override def requestFullRedraw(): Unit = fullRedrawRequested.raise()

  override def redrawOwed: Boolean = fullRedrawRequested.isPending

  /** Updates the session's reported size, coalesces an `Event.Resize(size)` for the next [[readEvent]], and wakes any
    * waiting reader promptly. Safe from any thread.
    */
  def postResize(size: Size): Unit =
    if size.width > 0 && size.height > 0 && size.width <= InputDecoder.MaxWindowDimension &&
      size.height <= InputDecoder.MaxWindowDimension
    then
      terminalSize = size
      pendingResize.set(Some(size))
      wakeSignal.synchronized(wakeSignal.notifyAll())

  private def takePendingResize(): Option[Event] =
    pendingResize.getAndSet(None).flatMap { resized =>
      if lastDeliveredResize.contains(resized) then None
      else
        lastDeliveredResize = Some(resized)
        Some(Event.Resize(resized))
    }

  override def readEvent(timeout: Duration): Either[BackendError, Option[Event]] =
    Backend.requirePositiveTimeout(timeout)
    takePendingResize() match
      case some @ Some(_) => Right(some)
      case None           =>
        if woken.getAndSet(false) then Right(None)
        else if closed.get() then Right(Some(Event.EndOfInput))
        else
          val timeoutMillis = if timeout.isFinite then math.max(1L, timeout.toMillis) else Long.MaxValue
          Backend.attempt {
            decoder.decode(timeoutMillis) match
              case Some(Event.Resize(resized)) if lastDeliveredResize.contains(resized) => None
              case Some(Event.Resize(resized))                                          =>
                lastDeliveredResize = Some(resized)
                terminalSize = resized
                Some(Event.Resize(resized))
              case None                                                                 => takePendingResize()
              case other                                                                => other
          }

  /** Interrupts an in-flight [[readEvent]] so the caller re-checks its state promptly. Safe from any thread. */
  override def wake(): Unit =
    woken.set(true)
    wakeSignal.synchronized(wakeSignal.notifyAll())

  /** Writes idempotent teardown resets without throwing. Safe from any thread. */
  override def emergencyRestore(): Unit =
    try
      writeLock.synchronized {
        if !closed.get() then
          val keyboard =
            if keyboardOwned then AnsiSequences.EndSynchronized + AnsiSequences.PopKittyKeyboard else ""
          val restore  = keyboard + AnsiSequences.RestoreAll +
            (if cursorBlinkSuppressed then AnsiSequences.EnableCursorBlink else "")
          writeUnlocked(restore)
          keyboardOwned = false
          keyEventTypesActive = false
          alternateScreen = false
          cursorBlinkSuppressed = false
      }
    catch case NonFatal(_) => ()

  /** Restores active session modes, flushes `out`, and closes `out` and `in`. Idempotent and safe from any thread. */
  override def close(): Either[BackendError, Unit] =
    if !closed.compareAndSet(false, true) then Right(())
    else
      wake()
      readerThread.get().foreach(_.interrupt())
      var firstFailure                                     = Option.empty[BackendError]
      def record(result: Either[BackendError, Unit]): Unit =
        result.left.foreach(err => if firstFailure.isEmpty then firstFailure = Some(err))
      writeLock.synchronized {
        if rawMode || alternateScreen || mouseCapture.nonEmpty || cursorHidden || cursorShape != CursorShape.Default ||
          pointerShape != PointerShape.Default || taskbarState != TaskbarState.Cleared || keyboardOwned ||
          cursorBlinkSuppressed
        then
          record(Backend.attempt {
            val restore = StringBuilder()
            if keyboardOwned then
              restore ++= AnsiSequences.EndSynchronized
              restore ++= AnsiSequences.PopKittyKeyboard
            if mouseCapture.nonEmpty then restore ++= AnsiSequences.DisableMouseCapture
            if cursorShape != CursorShape.Default then restore ++= AnsiSequences.ResetCursorShape
            if cursorHidden then restore ++= AnsiSequences.ShowCursor
            if pointerShape != PointerShape.Default then restore ++= AnsiSequences.ResetPointerShape
            if taskbarState != TaskbarState.Cleared then restore ++= AnsiSequences.taskbarState(TaskbarState.Cleared)
            if alternateScreen then restore ++= AnsiSequences.LeaveAlternateScreen
            if rawMode then
              restore ++= AnsiSequences.DisableFocusReporting
              restore ++= AnsiSequences.DisableBracketedPaste
              restore ++= AnsiSequences.DisableColorSchemeUpdates
              restore ++= AnsiSequences.DisableInBandResize
              restore ++= AnsiSequences.DisableUnicodeWidth
              restore ++= AnsiSequences.RestoreCursor
            if cursorBlinkSuppressed then restore ++= AnsiSequences.EnableCursorBlink
            restore ++= AnsiSequences.ResetStyle
            if restore.nonEmpty then writeUnlocked(restore.result())
            keyboardOwned = false
            keyEventTypesActive = false
            alternateScreen = false
            mouseCapture = None
            cursorHidden = false
            cursorShape = CursorShape.Default
            pointerShape = PointerShape.Default
            taskbarState = TaskbarState.Cleared
            cursorBlinkSuppressed = false
            rawMode = false
            inlineRows = 0
          })
        titleStack
          .releaseWith(sequence => Backend.attempt(writeUnlocked(sequence)))
          .foreach(err => if firstFailure.isEmpty then firstFailure = Some(err))
        record(Backend.attempt(out.close()))
      }
      record(Backend.attempt(in.close()))
      firstFailure.fold[Either[BackendError, Unit]](Right(()))(Left(_))

  private def acquireKeyboardUnlocked(): Unit =
    if !keyboardOwned && resolvedCapabilities.kittyKeyboard.usable then
      writeUnlocked(
        if keyEventTypesActive then AnsiSequences.PushKittyKeyboardEvents else AnsiSequences.PushKittyKeyboard
      )
      keyboardOwned = true

  private def releaseKeyboardUnlocked(): Unit =
    if keyboardOwned then
      writeUnlocked(AnsiSequences.PopKittyKeyboard)
      keyboardOwned = false

  private def write(sequence: String): Unit =
    writeLock.synchronized {
      ensureOpen()
      writeUnlocked(sequence)
    }

  private def writeUnlocked(sequence: String): Unit =
    out.write(sequence.getBytes(UTF_8))
    out.flush()

  private def ensureOpen(): Unit =
    if closed.get() then throw IOException("StreamBackend is closed")

  private def startReaderIfNeeded(): Unit =
    if readerStarted.compareAndSet(false, true) then
      val t = new Thread(
        () => pumpInput(),
        "glyphora-stream-reader",
      )
      t.setDaemon(true)
      readerThread.set(Some(t))
      if closed.get() then t.interrupt()
      t.start()

  private def pumpInput(): Unit =
    val chunk = new Array[Byte](1024)
    var done  = false
    while !done && !closed.get() do
      val n =
        try in.read(chunk)
        catch
          case err: IOException =>
            wakeSignal.synchronized {
              if !closed.get() then readFailure = Some(err)
              streamEof = true
              wakeSignal.notifyAll()
            }
            -2
          case NonFatal(err)    =>
            wakeSignal.synchronized {
              if !closed.get() then readFailure = Some(IOException(err))
              streamEof = true
              wakeSignal.notifyAll()
            }
            -2
      if n == -1 then
        wakeSignal.synchronized {
          streamEof = true
          wakeSignal.notifyAll()
        }
        done = true
      else if n < 0 then done = true
      else if n > 0 then
        var offset = 0
        while offset < n && !closed.get() && !done do
          wakeSignal.synchronized {
            while bufCount == byteBuf.length && !closed.get() && !done do
              try wakeSignal.wait()
              catch
                case _: InterruptedException =>
                  Thread.currentThread().interrupt()
                  done = true
                  offset = n
            if !closed.get() && !done && offset < n then
              val space  = byteBuf.length - bufCount
              val toCopy = math.min(space, n - offset)
              var i      = 0
              while i < toCopy do
                val idx = (bufHead + bufCount) % byteBuf.length
                byteBuf(idx) = chunk(offset + i)
                bufCount += 1
                i += 1
              offset += toCopy
              wakeSignal.notifyAll()
          }

  /** Reads the next UTF-16 code unit from the daemon-pumped byte queue, waiting up to `timeoutMillis` so [[wake]],
    * [[postResize]], and [[close]] return immediately without polling while preserving exact EOF semantics on every
    * `InputStream`.
    */
  private def readCodeUnit(timeoutMillis: Long): Int =
    utf8Decoder.poll() match
      case Some(ch) => ch
      case None     =>
        startReaderIfNeeded()
        val unbounded = timeoutMillis == Long.MaxValue
        val deadline  =
          if unbounded then Long.MaxValue
          else System.nanoTime() + math.min(timeoutMillis, StreamBackend.MaxWaitMillis) * StreamBackend.NanosPerMilli
        var result    = InputDecoder.ReadExpired
        var done      = false
        while !done do
          wakeSignal.synchronized {
            while !done && bufCount == 0 && !streamEof && !closed.get() && !woken.get() &&
              pendingResize.get().isEmpty
            do
              val remainingMillis =
                if unbounded then 0L
                else
                  val leftNanos = deadline - System.nanoTime()
                  if leftNanos <= 0L then -1L
                  else StreamBackend.ceilNanosToMillis(leftNanos)
              if remainingMillis < 0L then done = true
              else
                try wakeSignal.wait(remainingMillis)
                catch
                  case _: InterruptedException =>
                    Thread.currentThread().interrupt()
                    done = true
            if !done then
              if bufCount > 0 then
                val b = byteBuf(bufHead) & 0xff
                bufHead = (bufHead + 1) % byteBuf.length
                bufCount -= 1
                wakeSignal.notifyAll()
                utf8Decoder.push(b)
                utf8Decoder.poll().foreach { ch =>
                  result = ch
                  done = true
                }
              else if pendingResize.get().nonEmpty || woken.get() then
                result = InputDecoder.ReadExpired
                done = true
              else if readFailure.isDefined then
                readFailure match
                  case Some(err) =>
                    readFailure = None
                    throw err
                  case None      => ()
              else if streamEof || closed.get() then
                result = InputDecoder.EndOfStream
                done = true
          }
        result

object StreamBackend:

  private val ReadBufferSize: Int           = 8192
  private[terminal] val NanosPerMilli: Long = 1_000_000L
  private[terminal] val MaxWaitMillis: Long = Long.MaxValue / NanosPerMilli

  /** Overflow-free ceiling conversion for a positive nanosecond duration to milliseconds. */
  private[terminal] def ceilNanosToMillis(nanos: Long): Long =
    (nanos - 1L) / NanosPerMilli + 1L

  /** Minimal incremental UTF-8 byte-to-UTF-16-code-unit decoder confined to one reader thread. Invalid or truncated
    * sequences produce U+FFFD rather than throwing or stalling.
    */
  private[terminal] final class Utf8CharDecoder:
    private val out = scala.collection.mutable.ArrayDeque.empty[Int]
    private var cp  = 0
    private var rem = 0
    private var min = 0

    def poll(): Option[Int] = if out.nonEmpty then Some(out.removeHead()) else None

    def push(byte: Int): Unit =
      val b = byte & 0xff
      if rem == 0 then
        if b < 0x80 then out.append(b)
        else if (b & 0xe0) == 0xc0 then
          cp = b & 0x1f
          rem = 1
          min = 0x80
        else if (b & 0xf0) == 0xe0 then
          cp = b & 0x0f
          rem = 2
          min = 0x800
        else if (b & 0xf8) == 0xf0 then
          cp = b & 0x07
          rem = 3
          min = 0x10000
        else out.append(0xfffd)
      else if (b & 0xc0) == 0x80 then
        cp = (cp << 6) | (b & 0x3f)
        rem -= 1
        if rem == 0 then
          if cp < min || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff) then out.append(0xfffd)
          else if cp <= 0xffff then out.append(cp)
          else
            val adj = cp - 0x10000
            out.append(0xd800 + (adj >> 10))
            out.append(0xdc00 + (adj & 0x3ff))
      else
        out.append(0xfffd)
        rem = 0
        push(b)
