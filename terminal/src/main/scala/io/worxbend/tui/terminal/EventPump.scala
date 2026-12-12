package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, Position, Size}

import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.control.NonFatal

/** The wake/poll machinery behind [[JLine3Backend.readEvent]] and [[JLine3Backend.wake]]: the pending events the signal
  * handlers post, and the interruptible blocking read they are posted to.
  *
  * Threading: [[poll]] and the reply-query reads run on the render thread alone — `EventPump` is the one reader of the
  * decoder. [[postResize]], [[postInterrupt]] and [[wake]] are safe from any thread, which is what JLine's
  * signal-dispatch thread and the runner's background work call them from.
  */
private[terminal] final class EventPump(
    decoder: InputDecoder,
    beforeInterrupt: Thread => Unit,
    nanoTime: () => Long = () => System.nanoTime(),
):

  /** The production pump. The one-argument constructor exists for callers that need neither the interrupt test hook nor
    * an injected clock.
    */
  def this(decoder: InputDecoder) = this(decoder, _ => (), () => System.nanoTime())

  private val pendingResize    = AtomicReference[Option[EventPump.PendingResize]](None)
  private val pendingInterrupt = AtomicBoolean(false)
  private val woken            = AtomicBoolean(false)
  // the thread currently parked in `blockingRead` or `readReply`, if any, so `wake` knows whom to interrupt
  private val pollingThread    = AtomicReference[Option[EventPump.ActiveReader]](None)
  // Makes `wake`'s find-then-interrupt atomic with `blockingRead`'s clear-then-drop-interrupt, so an interrupt lands
  // while the read is still registered (and is then cleared) or not at all — never on a thread that has moved on.
  private val interruptGuard   = Object()

  /** The size of the last `Event.Resize` [[poll]] delivered. Read and written by [[poll]] alone, so render-thread
    * confined.
    *
    * One resize on a mode 2048 terminal arrives twice — as `SIGWINCH` and as the in-band report on the input stream —
    * in either order. A resize to the size the runner was just told about is that second copy: delivering it composes
    * one extra frame for nothing, so it is dropped here, whichever of the two sources it came from.
    */
  private var lastDelivered: Option[Size] = None

  private val readerOwnership  = Object()
  @volatile private var paused = false
  // what a paused [[poll]] waits on, so it sleeps out its timeout instead of spinning; notified by `resume` and `wake`
  private val pauseGate        = Object()

  /** Stop admitting reads, interrupt the current decoder read, and wait for that reader to relinquish ownership.
    * Decoder state and posted signals deliberately survive the handover, including an interrupted paste.
    */
  def pause(): Unit =
    paused = true
    signalWake(interruptReplies = true)
    readerOwnership.synchronized(())

  def resume(): Unit =
    paused = false
    wake()

  /** Queues the coalesced resize the next [[poll]] reports, and wakes an in-flight poll so it is seen promptly. Safe
    * from any thread. A forced resize still pending stays forced: a `SIGWINCH` landing just after `SIGCONT` must not
    * cancel the post-suspend repaint.
    */
  def postResize(size: Size): Unit =
    val _ =
      pendingResize.getAndUpdate(previous => Some(EventPump.PendingResize(size, forced = previous.exists(_.forced))))
    wake()

  /** Like [[postResize]], but delivered even when the size is the one the runner already has: `SIGCONT` posts this so a
    * terminal handed back after a suspend is repainted although its size never changed. Safe from any thread.
    */
  def postForcedResize(size: Size): Unit =
    pendingResize.set(Some(EventPump.PendingResize(size, forced = true)))
    wake()

  /** Queues the interrupt the next [[poll]] reports, and wakes an in-flight poll so it is seen promptly. Safe from any
    * thread.
    */
  def postInterrupt(): Unit =
    pendingInterrupt.set(true)
    wake()

  /** Blocks up to `timeout` for the next input event, draining anything posted while the caller was away first;
    * `Right(None)` means nothing arrived.
    *
    * `timeout` must be strictly positive, or infinite to block until an event arrives — [[Backend.readEvent]] documents
    * the contract, and the check lives here so it cannot be skipped by reaching for the read directly.
    */
  def poll(timeout: Duration): Either[BackendError, Option[Event]] =
    Backend.requirePositiveTimeout(timeout)
    if paused then awaitResume(timeout)
    else if pendingInterrupt.getAndSet(false) then Right(Some(Event.Interrupt))
    else
      pendingResize.getAndSet(None) match
        case Some(EventPump.PendingResize(resized, forced)) =>
          if forced || !lastDelivered.contains(resized) then deliverResize(resized) else Right(None)
        case None                                           =>
          // something queued render-thread work while we were away: go round the loop instead of blocking again
          if woken.getAndSet(false) then Right(None)
          else
            blockingRead(timeout).map {
              case Some(Event.Resize(resized)) if lastDelivered.contains(resized) => None
              case Some(Event.Resize(resized)) => deliverResize(resized).toOption.flatten
              case other                       => other
            }

  /** Waits while input is handed back, up to `timeout`, for a [[resume]] or a [[wake]]; always `Right(None)`.
    *
    * Returning at once instead would let the render loop spin at full speed for as long as the terminal belongs to the
    * shell. A wake is consumed here, as on the reading path, so the caller goes round once to drain the work it
    * announced and then waits again.
    */
  private def awaitResume(timeout: Duration): Either[BackendError, Option[Event]] =
    try
      pauseGate.synchronized {
        if timeout.isFinite then
          val startedAt  = nanoTime()
          val totalNanos = TimeUnit.MILLISECONDS.toNanos(EventPump.readTimeoutMillis(timeout))
          var remaining  = totalNanos - (nanoTime() - startedAt)
          while paused && remaining > 0L && !woken.getAndSet(false) do
            pauseGate.wait(remaining / EventPump.NanosPerMilli, (remaining % EventPump.NanosPerMilli).toInt)
            remaining = totalNanos - (nanoTime() - startedAt)
        else while paused && !woken.getAndSet(false) do pauseGate.wait(0L)
      }
    catch case _: InterruptedException => () // a stray interrupt is "nothing arrived", as on the reading path
    Right(None)

  private def deliverResize(size: Size): Either[BackendError, Option[Event]] =
    lastDelivered = Some(size)
    Right(Some(Event.Resize(size)))

  private def blockingRead(timeout: Duration): Either[BackendError, Option[Event]] = readerOwnership.synchronized {
    pollingThread.set(Some(EventPump.ActiveReader(Thread.currentThread(), isReply = false)))
    // Re-checked *after* registering, closing the window this registration opens: a wake that landed between `poll`'s
    // check and this registration found nobody to interrupt, so without this second look the render thread parks for
    // the whole timeout — up to a tick interval, or 100 ms with no tick rate — before draining the work that wake was
    // announcing. That is exactly the latency `wake()` exists to remove.
    try
      if paused || woken.getAndSet(false) then Right(None)
      else Right(decoder.decode(EventPump.readTimeoutMillis(timeout)))
    catch
      // The decoder keeps every interrupted sequence for itself — a paste or a control-string skip retains its
      // progress, a half-read sequence re-queues its prefix — so the only interrupt that reaches this boundary is one
      // on the read of an event's first byte, where nothing was consumed and a wake is also "nothing arrived", never an
      // I/O failure.
      case _: InterruptedIOException => Right(None)
      case NonFatal(error)           => Left(BackendError.Io(error))
    finally
      interruptGuard.synchronized {
        pollingThread.set(None) // no read is in flight any more: `wake` has nobody to interrupt
        val _ = Thread.interrupted() // drop an interrupt that landed after the read completed
      }
  }

  /** Reads the capability probe report under reader ownership, returning [[TerminalCapabilities.unknown]] if paused or
    * interrupted.
    */
  def readCapabilityReport(timeout: FiniteDuration): TerminalCapabilities =
    readReply(TerminalCapabilities.unknown)(decoder.readCapabilityReport(timeout))

  /** Reads a cursor-position report under reader ownership, returning `None` if paused or interrupted. */
  def readCursorReport(timeout: Duration): Option[Position] =
    readReply(None)(decoder.readCursorReport(timeout))

  /** Reads a text-area pixel-size report under reader ownership, returning `None` if paused or interrupted. */
  def readTextAreaSize(timeout: FiniteDuration): Option[Size] =
    readReply(None)(decoder.readTextAreaSize(timeout))

  /** Collects the pixel size carried by the last in-band resize report, once. */
  def takeInBandPixels(): Option[Size] =
    readerOwnership.synchronized(decoder.takeInBandPixels())

  private def readReply[A](fallback: => A)(read: => A): A = readerOwnership.synchronized {
    pollingThread.set(Some(EventPump.ActiveReader(Thread.currentThread(), isReply = true)))
    try
      if paused then fallback
      else read
    catch case _: InterruptedIOException => fallback
    finally
      interruptGuard.synchronized {
        pollingThread.set(None)
        val _ = Thread.interrupted()
      }
  }

  /** Cuts short an in-flight [[poll]]; a reply read is interrupted only by [[pause]].
    *
    * JLine's reader waits on a monitor and converts an interrupt into an `InterruptedIOException` that it throws *and
    * clears* (`NonBlockingReaderImpl.read`), so the reader stays usable and no buffered input is lost.
    */
  def wake(): Unit =
    signalWake(interruptReplies = false)

  private def signalWake(interruptReplies: Boolean): Unit =
    woken.set(true)
    pauseGate.synchronized(pauseGate.notifyAll())
    // a thread never interrupts its own read: the `woken` flag above already sends it back round the loop
    interruptGuard.synchronized {
      pollingThread
        .get()
        .filter(reader => (reader.thread ne Thread.currentThread()) && (interruptReplies || !reader.isReply))
        .foreach { reader =>
          beforeInterrupt(reader.thread)
          reader.thread.interrupt()
        }
    }

private[terminal] object EventPump:

  private val NanosPerMilli: Long = 1_000_000L

  /** The millisecond timeout to hand JLine's reader for a [[Backend.readEvent]] timeout.
    *
    * `Duration.Infinite.toMillis` *throws*, so an infinite timeout — which [[Backend.readEvent]] documents and
    * `HeadlessBackend` implements as "block until an event arrives" — used to be caught as an I/O failure and reported
    * as `BackendError.Io`, which the runner treats as fatal. JLine reads a non-positive timeout as an unbounded
    * blocking read, which is exactly what was asked for — and for the same reason a positive timeout shorter than a
    * millisecond rounds *up* to one: truncated to `0` it would turn a bounded poll into that unbounded read.
    *
    * That encoding is JLine's, not `InputDecoder.awaitReply`'s, which reads `Duration.Inf` as unbounded and a
    * non-positive wait as "already expired". Do not feed this result to the reply round trips.
    */
  private[terminal] def readTimeoutMillis(timeout: Duration): Long =
    if timeout.isFinite then math.max(1L, timeout.toMillis) else 0L

  /** A resize a signal handler posted: the size it read, and whether it must be delivered even unchanged. */
  final case class PendingResize(size: Size, forced: Boolean)

  private final case class ActiveReader(thread: Thread, isReply: Boolean)
