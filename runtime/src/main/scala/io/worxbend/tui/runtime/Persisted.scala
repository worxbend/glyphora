package io.worxbend.tui.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.locks.LockSupport
import scala.util.control.NonFatal

/** A [[Signal]] whose value survives a restart: loaded from a file when the signal is created, written back whenever
  * the signal changes.
  *
  * {{{
  * private val layout = Persisted.signal(configDir.resolve("layout.txt"), Layout.Default)(codec.encode, codec.decode)
  * }}}
  *
  * The result is an ordinary `Signal` — read it, write it and subscribe to it like any other. What is added is a
  * subscriber that, on every change, hands the *encoded* current value to [[Async]] and writes it on a worker thread,
  * so the render thread never blocks on disk. Writes coalesce: a burst of changes produces at most one write in flight
  * and one pending, and the pending one always carries the newest value, so the file ends holding the last state and
  * never an intermediate one. Each write goes to a sibling temporary file and is moved into place atomically, so a
  * crash mid-write leaves the previous file intact rather than a truncated one. Missing parent directories are created.
  *
  * Loading is synchronous, on the thread creating the signal — a constructor or `onStart`, before the first frame. A
  * missing file, an unreadable one or text `decode` rejects (or throws on) all yield `initial`: a persisted value is a
  * convenience the app must be able to run without, so the file is never a reason not to start. Text that was read but
  * did not decode (a file from a newer app version, a hand-edit typo) is first moved aside to a sibling
  * `<name>.unreadable`, replacing any earlier one, so the first write does not destroy it; if that move fails the
  * fallback still applies and the original is left for the first write to replace. A write failure is reported the way
  * a failing `Async.run` is — to the render loop that owns the signal, which surfaces it as `RunnerError.QueuedTask`
  * when the app exits — and the signal keeps its in-memory value regardless. A drain reports its first write failure,
  * attempts newer pending values, and releases its gate so later changes can recover; it does not retain an unbounded
  * list of failures during a burst. A write the async owner refuses at admission (its callback capacity is full) never
  * throws out of `set`: the value stays pending, the next change retries it, and that drain reports the refusal. An
  * `encode` that throws is treated the same way: `set` completes, nothing is written for that value, and the next
  * write's drain reports the error.
  *
  * Ownership and threads: the render-thread rules of `Signal` are unchanged; `set` is a render-thread call. The encoded
  * text is produced on the render thread at change time, so `encode` sees a consistent value, and only the finished
  * `String` crosses to the worker. The file is this signal's: two signals on one path would overwrite each other.
  *
  * Exit: `Async` workers are daemons, so nothing else would keep the JVM alive for a write still queued or running when
  * the app returns from `main`. The first persisted signal therefore installs one JVM shutdown hook that waits — at
  * most [[ExitFlushBudgetNanos]] across every persisted signal — for each in-flight write to finish, then writes any
  * value still pending synchronously, so a change made just before quitting still reaches the file. A write that fails
  * there has no render loop left to report to and is dropped; the previous file stays intact.
  */
object Persisted:

  /** A signal bound to `path`. `encode` and `decode` are the two halves of the file format — `Codec.encode`/`decode`
    * from `tui-macros` fit, and so does any pair that round-trips through a `String`.
    */
  def signal[A](path: Path, initial: A)(encode: A => String, decode: String => Either[String, A])(using
      SignalEquality[A]
  ): Signal[A] =
    val loaded = load(path) match
      case Some(text) => decoded(text, decode).getOrElse { keepUnreadable(path); initial }
      case None       => initial
    val value  = Signal(loaded)
    val writer = new Writer(path)
    value.subscribe(new Subscriber:
      // `encode` is caller code; a throw here would escape `set` and silence every later subscriber
      def markStale(): Unit =
        try writer.schedule(encode(value.peek))
        catch case NonFatal(error) => writer.retain(error))
    value

  /** The most the exit hook waits for every persisted signal's writes together: 2 seconds. */
  private val ExitFlushBudgetNanos: Long = 2_000_000_000L

  /** Maximum persisted file size loaded into memory (16 MiB) so a corrupted/oversized file cannot OOM startup. */
  private[runtime] val MaxFileBytes: Int = 16 * 1024 * 1024

  /** Waits until `deadlineNanos` (a `System.nanoTime` instant) for every in-flight write, then writes each pending
    * value on the calling thread. What the exit hook runs; callable directly so a test can see the effect without
    * exiting.
    */
  private[runtime] def flushPendingWrites(deadlineNanos: Long): Unit = PendingWrites.flushAll(deadlineNanos)

  /** Writers that currently have a pending or in-flight write, plus the one shutdown hook that flushes them. Writers
    * are tracked only while active and removed once idle so ephemeral persisted signals never leak for the JVM's life.
    */
  private object PendingWrites:
    private val writers = ConcurrentHashMap.newKeySet[Writer]()

    private lazy val hook: Unit =
      Runtime.getRuntime.addShutdownHook(
        Thread(() => flushAll(System.nanoTime() + ExitFlushBudgetNanos), "glyphora-persisted-flush")
      )

    def track(writer: Writer): Unit =
      hook
      val _ = writers.add(writer)

    def untrack(writer: Writer): Unit =
      val _ = writers.remove(writer)

    def flushAll(deadlineNanos: Long): Unit = writers.forEach(_.flushBlocking(deadlineNanos))

  // `decode` is caller code (a hand-written parser, a case-class `require`): a throw is a rejection like any `Left`
  private def decoded[A](text: String, decode: String => Either[String, A]): Option[A] =
    try decode(text).toOption
    catch case NonFatal(_) => None

  // Best effort: the file is a convenience, so a failed move must not stop the app from starting either.
  private def keepUnreadable(path: Path): Unit =
    val aside = path.resolveSibling(s"${path.getFileName}.unreadable")
    try { val _ = Files.move(path, aside, StandardCopyOption.REPLACE_EXISTING) }
    catch case NonFatal(_) => ()

  private def load(path: Path): Option[String] =
    try
      if !Files.isRegularFile(path) then None
      else
        val stream = Files.newInputStream(path)
        try
          val bytes = stream.readNBytes(MaxFileBytes + 1)
          Option.when(bytes.length <= MaxFileBytes)(String(bytes, StandardCharsets.UTF_8))
        finally stream.close()
    catch case NonFatal(_) => None

  /** Single-flight, latest-wins file writer. `pending` holds the newest text not yet on disk; `inFlight` is whether a
    * worker is currently draining it; `refused` is an admission or encode failure not yet reported. All are atomics
    * because `schedule` runs on the render thread and `drain` on a worker.
    */
  private final class Writer(path: Path):
    private val pending  = AtomicReference(Option.empty[String])
    private val inFlight = AtomicBoolean(false)
    private val refused  = AtomicReference(Option.empty[Throwable])

    /** Runs inside `Signal.set`'s subscriber notification, so it never throws: a throw would stop every later
      * subscriber (the view, a `Computed`) from hearing the change. A refused `Async.run` keeps the text pending and
      * the error retained; the next change retries the write and its drain reports the refusal.
      */
    def schedule(text: String): Unit =
      pending.set(Some(text))
      PendingWrites.track(this)
      if inFlight.compareAndSet(false, true) then
        try Async.run(drain())(_ => ())
        catch
          case NonFatal(error) =>
            inFlight.set(false)
            val _ = refused.compareAndSet(None, Some(error))

    /** Keeps `error` (an `encode` throw) for the next drain to report, as a refusal is kept. Only the first unreported
      * error is retained, so a burst of failures holds one.
      */
    def retain(error: Throwable): Unit =
      val _ = refused.compareAndSet(None, Some(error))

    /** Waits until no worker drains this writer or `deadlineNanos` passes, then claims the gate and writes the pending
      * value on the calling thread. Gives up, writing nothing, if the deadline passes first. Exit-time only: a failure
      * has nowhere left to be reported, so it is dropped and the previous file stays intact.
      */
    def flushBlocking(deadlineNanos: Long): Unit =
      while inFlight.get() && deadlineNanos - System.nanoTime() > 0L do LockSupport.parkNanos(Writer.PollNanos)
      if inFlight.compareAndSet(false, true) then
        try pending.getAndSet(None).foreach(write)
        catch case NonFatal(_) => ()
        finally
          inFlight.set(false)
          if pending.get().isEmpty then PendingWrites.untrack(this)

    private def drain(): Unit =
      var failure  = refused.getAndSet(None)
      var draining = true
      try
        while draining do
          pending.getAndSet(None) match
            case Some(text) =>
              try write(text)
              catch
                case NonFatal(error) =>
                  failure match
                    case None    => failure = Some(error)
                    case Some(_) => () // one reported failure per coalesced drain; error retention is bounded too
            case None       =>
              inFlight.set(false)
              // Close the empty-read/release race without scheduling worker work under the wrong render owner.
              draining = pending.get().isDefined && inFlight.compareAndSet(false, true)
              if !draining && pending.get().isEmpty then
                PendingWrites.untrack(this)
                if pending.get().isDefined then PendingWrites.track(this)
      catch
        case error: Throwable =>
          inFlight.set(false)
          throw error
      // Report the first failure through this Async invocation, after releasing the gate and attempting newer values.
      failure.foreach(error => throw error)

    private def write(text: String): Unit =
      Option(path.toAbsolutePath.getParent).foreach(parent => { val _ = Files.createDirectories(parent) })
      val temp = Files.createTempFile(path.toAbsolutePath.getParent, s".${path.getFileName}-tmp-", ".tmp")
      try
        Files.writeString(temp, text, StandardCharsets.UTF_8)
        val _ = Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      finally
        val _ = Files.deleteIfExists(temp)

  private object Writer:
    /** How often an exit flush rechecks a write still in flight: 1 millisecond. */
    val PollNanos: Long = 1_000_000L
