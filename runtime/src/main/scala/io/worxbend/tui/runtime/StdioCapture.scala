package io.worxbend.tui.runtime

import java.io.{ByteArrayOutputStream, OutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.logging.{ConsoleHandler, Logger, StreamHandler}

/** The stream swap behind [[CaptureStdio]], for the lifetime of one [[TerminalRunner.run]].
  *
  * [[install]] replaces `System.out`/`System.err` with line-buffered streams whose completed lines go to `outSink` and
  * `errSink`; [[restore]] returns to the newest surviving capture, or the original streams after the last capture, and
  * flushes whatever partial line was still buffered to this capture's predecessors. [[passthrough]] routes writes
  * straight to the originals for the duration of its body — what `suspend` needs.
  *
  * Scala's `Console.out` is a dynamic variable initialised from `System.out` once, so `System.setOut` alone misses
  * every Scala `println`; the runner therefore also binds `Console.withOut(outStream)`/`Console.withErr(errStream)`
  * around the whole lifecycle. Toolkit executor threads inherit a stable forwarding binding, so a reused worker does
  * not retain the capture of its first run. Third-party existing pools must opt in with Console.withOut/withErr.
  *
  * The two `PrintStream`s are created with autoflush on, and the underlying stream's `flush` deliberately does nothing
  * while capturing: `print("a"); println("b")` must arrive as one line `ab`, not as `a` flushed to the original and `b`
  * captured. Restoration is defensive about ownership — a stream is put back only if ours is still the one installed —
  * and a stream left installed by an overlapping run keeps passing writes through to its original after [[restore]].
  *
  * Owned by the run that installed it; [[install]] and [[restore]] are called on the render thread, the streams
  * themselves are written from any thread and synchronise internally.
  */
private[runtime] final class StdioCapture(outSink: String => Unit, errSink: String => Unit):

  /** The construction-time predecessors used for passthrough and writes through retired stream references. */
  val priorOut: PrintStream = System.out
  val priorErr: PrintStream = System.err

  private val out = StdioCapture.LineStream(outSink, priorOut)
  private val err = StdioCapture.LineStream(errSink, priorErr)

  val outStream: PrintStream = PrintStream(out, true, UTF_8)
  val errStream: PrintStream = PrintStream(err, true, UTF_8)

  // Guarded by the process-global stream and JUL lock, not by a particular render thread.
  private var installed = false

  def install(): Unit = StdioCapture.processStreamsLock.synchronized {
    if !installed then
      // Force lazy root-handler initialization before swapping stderr.
      val root     = Logger.getLogger("")
      val handlers = root.getHandlers.collect { case handler: ConsoleHandler => handler }.toVector
      StdioCapture.acquireProcessStreams(this, root, handlers)
      System.setOut(outStream)
      System.setErr(errStream)
      installed = true
  }

  /** Runs `body` with both streams passing straight through to the originals, the buffered partial lines flushed to
    * them first.
    */
  def passthrough[A](body: => A): A =
    out.beginPassthrough()
    err.beginPassthrough()
    try body
    finally
      out.endPassthrough()
      err.endPassthrough()

  /** Returns installed streams to the newest live capture or their original owner, flushes partial lines to this
    * capture's predecessors and leaves ours passing through for good, so stale references still reach the terminal.
    */
  def restore(): Unit = StdioCapture.processStreamsLock.synchronized {
    if installed then
      StdioCapture.releaseProcessStreams(this)
      installed = false
    out.release()
    err.release()
  }

private[runtime] object StdioCapture:

  /** The most bytes one captured line buffers before it is emitted as a line of its own, so output that never prints a
    * newline cannot grow the buffer for the whole run. A split waits for a character boundary, so a line may exceed
    * this by up to three continuation bytes.
    */
  val MaxLineBytes: Int = 64 * 1024

  // Guards System.out/err and the root ConsoleHandler swap; only the first capture replaces them, only the last
  // restores them. Per-run snapshots would reinstall raw or already-retired handlers when concurrent runners finish
  // out of order.
  private val processStreamsLock = Object()
  private var liveCaptures       = Vector.empty[StdioCapture]
  private var priorStreams       = Option.empty[(PrintStream, PrintStream)]
  private var julHandlers        = Vector.empty[(ConsoleHandler, StreamHandler)]

  private def acquireProcessStreams(capture: StdioCapture, root: Logger, handlers: Vector[ConsoleHandler]): Unit =
    if liveCaptures.isEmpty then
      priorStreams = Some((System.out, System.err))
      julHandlers = handlers.map { original =>
        // ConsoleHandler pins stderr at construction. Route each write instead so the surviving capture receives
        // records regardless of teardown order. Never close a handler here: that could close a caller-owned stream.
        val replacement = new StreamHandler(currentErr, original.getFormatter):
          override def publish(record: java.util.logging.LogRecord): Unit =
            // A bridge owns records directly, without a second text copy.
            if !JulBridge.attachedTo(root) then
              super.publish(record)
              flush() // match ConsoleHandler's per-record flush
        replacement.setLevel(original.getLevel)
        replacement.setFilter(original.getFilter)
        replacement.setEncoding(original.getEncoding)
        root.removeHandler(original)
        root.addHandler(replacement)
        (original, replacement)
      }
    liveCaptures :+= capture

  private def releaseProcessStreams(capture: StdioCapture): Unit =
    liveCaptures = liveCaptures.filterNot(_ eq capture)
    // Restore the newest *live* capture, not this run's construction-time snapshot (which may be raw or retired).
    // Leave caller-installed streams alone, just as the individual capture did before coordination.
    priorStreams.foreach { (out, err) =>
      if System.out eq capture.outStream then System.setOut(liveCaptures.lastOption.fold(out)(_.outStream))
      if System.err eq capture.errStream then System.setErr(liveCaptures.lastOption.fold(err)(_.errStream))
    }
    if liveCaptures.isEmpty then
      val root = Logger.getLogger("")
      julHandlers.foreach { (original, replacement) =>
        root.removeHandler(replacement)
        root.addHandler(original)
      }
      julHandlers = Vector.empty
      priorStreams = None

  // Toolkit-owned process-lifetime executors must not retain the capture inherited from their first run.
  // Delegation happens per write, so child threads inherit a stable router rather than a retired capture.
  private def forwarding(stream: () => PrintStream): PrintStream =
    PrintStream(
      new OutputStream:
        override def write(value: Int): Unit                                   = stream().write(value)
        override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = stream().write(bytes, offset, length)
        override def flush(): Unit                                             = stream().flush()
      ,
      true,
      UTF_8,
    )

  private val currentOut = forwarding(() => System.out)
  private val currentErr = forwarding(() => System.err)

  def withCurrentSystemStreams[A](body: => A): A =
    Console.withOut(currentOut)(Console.withErr(currentErr)(body))

  /** Runs `body` under `capture`'s passthrough when there is one, plainly otherwise. */
  def passingThrough[A](capture: Option[StdioCapture])(body: => A): A =
    capture match
      case Some(active) => active.passthrough(body)
      case None         => body

  /** Buffers bytes until a newline, then hands the decoded line (without its terminator) to `sink`. A carriage return
    * starts a new update of the same line: the bytes before it are dropped as soon as the next update begins, and a
    * `\r` directly before the newline terminates the preceding update rather than an empty one. A line reaching
    * [[MaxLineBytes]] is emitted early. In passthrough mode every byte goes straight to `original` instead. All methods
    * synchronise on the stream, so lines written concurrently from two threads come out whole, if interleaved by line.
    */
  private final class LineStream(sink: String => Unit, original: PrintStream) extends OutputStream:

    private val pending     = new ByteArrayOutputStream
    // carriage returns seen since the last other byte, capped at 2: one before a newline is a CRLF terminator, two or
    // more leave an empty final update
    private var pendingCrs  = 0
    private var passthrough = false
    private var released    = false

    override def write(b: Int): Unit = synchronized {
      if passthrough then original.write(b) else accept(b.toByte)
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = synchronized {
      if passthrough then original.write(bytes, offset, length)
      else
        var index = offset
        val end   = offset + length
        while index < end do
          accept(bytes(index))
          index += 1
    }

    private def accept(b: Byte): Unit =
      if b == '\n' then
        if pendingCrs > 1 then pending.reset()
        emitPending()
      else if b == '\r' then pendingCrs = math.min(pendingCrs + 1, 2)
      else
        if pendingCrs > 0 then
          pending.reset()
          pendingCrs = 0
        if pending.size() >= MaxLineBytes && (!isContinuationByte(b) || pending.size() >= MaxLineBytes + 3) then
          emitPending()
        pending.write(b.toInt)

    private def isContinuationByte(b: Byte): Boolean = (b & 0xc0) == 0x80

    /** Nothing to do while capturing: a flush must not break a line that is still being written. */
    override def flush(): Unit = synchronized { if passthrough then original.flush() }

    def beginPassthrough(): Unit = synchronized {
      flushPendingToOriginal(terminate = true)
      passthrough = true
    }

    def endPassthrough(): Unit = synchronized { if !released then passthrough = false }

    def release(): Unit = synchronized {
      flushPendingToOriginal()
      passthrough = true
      released = true
    }

    private def emitPending(): Unit =
      val text = pending.toString(UTF_8)
      pending.reset()
      pendingCrs = 0
      sink(text)

    private def flushPendingToOriginal(terminate: Boolean = false): Unit =
      if pending.size() > 0 || pendingCrs > 0 then
        pending.writeTo(original)
        (0 until pendingCrs).foreach(_ => original.write('\r'))
        pending.reset()
        pendingCrs = 0
        if terminate then original.println()
        original.flush()
