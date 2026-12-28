package io.worxbend.tui.zio

import zio.{Duration, Fiber, Promise, Scope, Semaphore, UIO, ZIO, durationInt}

import java.io.{Closeable, IOException, InputStream, OutputStream}
import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CharsetDecoder, CodingErrorAction, StandardCharsets}
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.{ArrayBlockingQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.jdk.CollectionConverters.*

/** Lifecycle status of a managed [[ZioProcess]]. */
enum ProcessStatus:
  case Running
  case Exited(exitCode: Int)
  case Terminated(exitCode: Int)

/** Configuration for spawning a subprocess via [[ZioProcess.spawn]].
  *
  * `command` is passed directly to `ProcessBuilder` as explicit argv — it is never shell-interpolated. Boundary
  * constraints (`command`, `chunkSize`, `flushInterval`, `shutdownGrace`, `inputQueueCapacity`, `maxPendingChars`) are
  * validated when spawning before any OS process is created.
  */
final case class ZioProcessConfig(
    command: Seq[String],
    workingDirectory: Option[Path] = None,
    environment: Map[String, String] = Map.empty,
    inheritEnvironment: Boolean = true,
    redirectErrorStream: Boolean = true,
    chunkSize: Int = 4096,
    flushInterval: Duration = 16.millis,
    shutdownGrace: Duration = 2.seconds,
    inputQueueCapacity: Int = 256,
    maxPendingChars: Int = ZioProcess.DefaultMaxPendingChars,
)

/** Handle to a scoped subprocess whose stdout (and stderr when unmerged) is decoded incrementally as UTF-8 and fed in
  * coalesced batches onto a `ZioBridge` render thread.
  *
  * Every operation is safe to call from any fiber:
  *   - [[send]] and [[sendInput]] perform non-blocking bounded enqueue onto a single stdin writer fiber.
  *   - [[awaitExit]] waits on a `Promise` that completes only after the process exits, reader fibers drain, and the
  *     final output batch has been flushed on the render thread (if the bridge is stopping, saturated, or the target
  *     throws on the final flush, the remaining batch is dropped rather than hanging teardown).
  *   - [[terminate]] is idempotent and follows `destroy() -> wait(shutdownGrace) -> destroyForcibly()`.
  */
final class ZioProcess private[zio] (
    private val process: Process,
    private val config: ZioProcessConfig,
    private val statusRef: AtomicReference[ProcessStatus],
    private val exitPromise: Promise[Nothing, Int],
    private val stdinClosed: AtomicBoolean,
    private val stdinLock: AnyRef,
    private val inputQueue: ArrayBlockingQueue[Array[Byte]],
    private val terminatedFlag: AtomicBoolean,
    private val terminateStarted: AtomicBoolean,
    private val terminateDone: Promise[Nothing, Int],
    private val abortSignal: Promise[Nothing, Unit],
):

  /** Operating-system process identifier. */
  def pid: Long = process.pid()

  /** Current lifecycle status of the subprocess. */
  def status: UIO[ProcessStatus] = ZIO.succeed(statusRef.get())

  /** Waits for the subprocess to exit and for all pending output to be flushed to the target. */
  def awaitExit: UIO[Int] = exitPromise.await

  /** Non-blockingly enqueues UTF-8 encoded `text` onto the bounded stdin writer queue.
    *
    * Returns `true` if queued, or `false` if the queue is full or stdin is already closed.
    */
  def send(text: String): UIO[Boolean] =
    ZIO.suspendSucceed {
      if text.isEmpty then ZIO.succeed(!stdinClosed.get())
      else sendInput(text.getBytes(StandardCharsets.UTF_8))
    }

  /** Non-blockingly enqueues a defensive copy of `bytes` onto the bounded stdin writer queue.
    *
    * Returns `true` if queued, or `false` if the queue is full or stdin is already closed.
    */
  def sendInput(bytes: Array[Byte]): UIO[Boolean] =
    ZIO.succeed {
      stdinLock.synchronized {
        if stdinClosed.get() then false
        else if bytes.isEmpty then true
        else inputQueue.offer(bytes.clone())
      }
    }

  /** Idempotently terminates the subprocess: `destroy()`, wait up to `shutdownGrace`, then `destroyForcibly()`.
    *
    * If the process has already exited naturally, leaves [[status]] as [[ProcessStatus.Exited]] and returns its exit
    * code without invoking `destroy()`.
    */
  def terminate: UIO[Int] =
    ZIO.suspendSucceed {
      if terminateStarted.compareAndSet(false, true) then
        ZIO.uninterruptible {
          for
            alreadyDone <- exitPromise.poll
            code        <- alreadyDone match
              case Some(done) => done
              case None       =>
                for
                  _      <- ZIO.succeed {
                    stdinLock.synchronized {
                      stdinClosed.set(true)
                      inputQueue.clear()
                      val _ = inputQueue.offer(ZioProcess.StdinCloseSentinel)
                    }
                  }
                  alive  <- ZIO.succeed {
                    if process.isAlive then
                      terminatedFlag.set(true)
                      process.destroy()
                      true
                    else false
                  }
                  // Always signal bounded reader draining (even when parent already exited) so inherited FDs cannot hang.
                  _      <- abortSignal.succeed(())
                  result <-
                    if !alive then exitPromise.await
                    else
                      waitForGracefulExit(config.shutdownGrace).flatMap { exited =>
                        if exited then exitPromise.await
                        else
                          ZIO.succeed { val _ = process.destroyForcibly() } *>
                            exitPromise.await
                      }
                yield result
            _           <- terminateDone.succeed(code)
          yield code
        }
      else terminateDone.await
    }

  private def waitForGracefulExit(grace: Duration): UIO[Boolean] =
    if grace.isZero then ZIO.succeed(!process.isAlive)
    else
      ZIO
        .attemptBlockingInterrupt(process.waitFor(grace.toNanos, TimeUnit.NANOSECONDS))
        .catchAll(_ => ZIO.succeed(!process.isAlive))

/** Managed, scoped `ProcessBuilder` bridge feeding subprocess output into [[TerminalEmulator]] or [[TerminalViewState]]
  * on a [[ZioBridge]] render thread.
  */
object ZioProcess:

  private[zio] val DefaultMaxPendingChars: Int = 1024 * 1024
  private val MaxChunkSize: Int                = 1024 * 1024
  private val MaxInputQueueCapacity: Int       = 65_536
  private val MaxPendingCharsLimit: Int        = 16 * 1024 * 1024
  private val MaxFlushInterval: Duration       = 1.minute
  private val MaxShutdownGrace: Duration       = 5.minutes
  private val StdinCloseSentinel: Array[Byte]  = Array.emptyByteArray
  private val MinTerminatedDrainNanos: Long    = 250_000_000L

  /** Spawns a scoped subprocess whose decoded output is fed into `target` on the bridge's render thread. */
  def spawn(
      config: ZioProcessConfig,
      target: io.worxbend.tui.core.TerminalEmulator,
  )(using bridge: ZioBridge[Any]): _root_.zio.ZIO[_root_.zio.Scope, Throwable, ZioProcess] =
    spawnWith(config, batch => target.feed(batch))

  /** Spawns a scoped subprocess whose decoded output is fed into `target.emulator` on the bridge's render thread. */
  def spawn(
      config: ZioProcessConfig,
      target: io.worxbend.tui.widgets.TerminalViewState,
  )(using bridge: ZioBridge[Any]): _root_.zio.ZIO[_root_.zio.Scope, Throwable, ZioProcess] =
    spawnWith(config, batch => target.emulator.feed(batch))

  private def validateConfig(config: ZioProcessConfig): Either[IllegalArgumentException, Vector[String]] =
    val argv = config.command.toVector
    if argv.isEmpty then Left(IllegalArgumentException("command must not be empty"))
    else if argv.head.isEmpty then Left(IllegalArgumentException("command executable must not be empty"))
    else if argv.exists(_.indexOf('\u0000') >= 0) then
      Left(IllegalArgumentException("command arguments must not contain NUL bytes"))
    else if config.chunkSize <= 0 || config.chunkSize > MaxChunkSize then
      Left(IllegalArgumentException(s"chunkSize must be in 1..$MaxChunkSize, got ${config.chunkSize}"))
    else if config.flushInterval.isZero || config.flushInterval.isNegative ||
      config.flushInterval.compareTo(MaxFlushInterval) > 0
    then
      Left(
        IllegalArgumentException(
          s"flushInterval must be positive and at most $MaxFlushInterval, got ${config.flushInterval}"
        )
      )
    else if config.shutdownGrace.isNegative || config.shutdownGrace.compareTo(MaxShutdownGrace) > 0 then
      Left(
        IllegalArgumentException(
          s"shutdownGrace must be between 0 and $MaxShutdownGrace, got ${config.shutdownGrace}"
        )
      )
    else if config.inputQueueCapacity <= 0 || config.inputQueueCapacity > MaxInputQueueCapacity then
      Left(
        IllegalArgumentException(
          s"inputQueueCapacity must be in 1..$MaxInputQueueCapacity, got ${config.inputQueueCapacity}"
        )
      )
    else if config.maxPendingChars <= 0 || config.maxPendingChars > MaxPendingCharsLimit then
      Left(
        IllegalArgumentException(
          s"maxPendingChars must be in 1..$MaxPendingCharsLimit, got ${config.maxPendingChars}"
        )
      )
    else Right(argv)

  private def buildProcessBuilder(config: ZioProcessConfig, argv: Vector[String]): ProcessBuilder =
    val builder = new ProcessBuilder(argv.asJava)
    builder.redirectErrorStream(config.redirectErrorStream)
    config.workingDirectory.foreach(dir => builder.directory(dir.toFile))
    val env     = builder.environment()
    if !config.inheritEnvironment then env.clear()
    config.environment.foreach { case (key, value) => val _ = env.put(key, value) }
    builder

  private[zio] def spawnWith(
      config: ZioProcessConfig,
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): ZIO[Scope, Throwable, ZioProcess] =
    ZIO.fromEither(validateConfig(config)).flatMap { argv =>
      val snapshot = config.copy(command = argv, environment = config.environment.toMap)
      ZIO
        .acquireRelease(acquireProcess(snapshot, argv, feedTarget)) { running =>
          for
            _ <- running.handle.terminate
            _ <- running.monitorFiber.join
          yield ()
        }
        .map(_.handle)
    }

  private final case class RunningProcess(
      handle: ZioProcess,
      monitorFiber: Fiber.Runtime[Nothing, Unit],
  )

  private final class StartedFibers:
    private val ref = AtomicReference[List[Fiber.Runtime[Nothing, Unit]]](Nil)

    def track(fiber: Fiber.Runtime[Nothing, Unit]): fiber.type =
      val _ = ref.updateAndGet(fiber :: _)
      fiber

    def interruptAllFork: UIO[Unit] =
      ZIO.foreachDiscard(ref.getAndSet(Nil))(_.interruptFork.unit)

  private final case class ProcessState(
      statusRef: AtomicReference[ProcessStatus],
      exitPromise: Promise[Nothing, Int],
      stdinClosed: AtomicBoolean,
      inputQueue: ArrayBlockingQueue[Array[Byte]],
      terminatedFlag: AtomicBoolean,
      terminateStarted: AtomicBoolean,
      terminateDone: Promise[Nothing, Int],
      abortSignal: Promise[Nothing, Unit],
      coalescer: OutputCoalescer,
      flushLock: Semaphore,
      stdoutDone: CountDownLatch,
      stderrDone: CountDownLatch,
      writerDone: CountDownLatch,
      stdinLock: AnyRef,
  )

  private def acquireProcess(
      config: ZioProcessConfig,
      argv: Vector[String],
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): ZIO[Any, Throwable, RunningProcess] =
    for
      // Allocate bounded JVM structures before spawning so allocation failure never leaks an OS process.
      statusRef        <- ZIO.succeed(AtomicReference[ProcessStatus](ProcessStatus.Running))
      exitPromise      <- Promise.make[Nothing, Int]
      stdinClosed      <- ZIO.succeed(AtomicBoolean(false))
      inputQueue       <- ZIO.succeed(new ArrayBlockingQueue[Array[Byte]](config.inputQueueCapacity))
      terminatedFlag   <- ZIO.succeed(AtomicBoolean(false))
      terminateStarted <- ZIO.succeed(AtomicBoolean(false))
      terminateDone    <- Promise.make[Nothing, Int]
      abortSignal      <- Promise.make[Nothing, Unit]
      coalescer        <- ZIO.succeed(
        new OutputCoalescer(
          config.maxPendingChars,
          math.max(OutputCoalescer.DefaultIdleFlushNanos, config.flushInterval.toNanos * 4L),
        )
      )
      flushLock        <- Semaphore.make(1)
      stdoutDone       <- ZIO.succeed(CountDownLatch(1))
      stderrDone       <- ZIO.succeed(CountDownLatch(1))
      writerDone       <- ZIO.succeed(CountDownLatch(1))
      stdinLock        <- ZIO.succeed(new AnyRef)
      state = ProcessState(
        statusRef = statusRef,
        exitPromise = exitPromise,
        stdinClosed = stdinClosed,
        inputQueue = inputQueue,
        terminatedFlag = terminatedFlag,
        terminateStarted = terminateStarted,
        terminateDone = terminateDone,
        abortSignal = abortSignal,
        coalescer = coalescer,
        flushLock = flushLock,
        stdoutDone = stdoutDone,
        stderrDone = stderrDone,
        writerDone = writerDone,
        stdinLock = stdinLock,
      )
      process <- ZIO.attemptBlocking(buildProcessBuilder(config, argv).start())
      started <- ZIO.succeed(new StartedFibers)
      running <- startRunningProcess(process, config, state, started, feedTarget).catchAllCause { cause =>
        started.interruptAllFork *>
          ZIO.succeed(cleanupFailedStart(process, coalescer)) *>
          ZIO.refailCause(cause)
      }
    yield running

  private def cleanupFailedStart(process: Process, coalescer: OutputCoalescer): Unit =
    coalescer.close()
    closeQuietly(process.getOutputStream)
    closeQuietly(process.getInputStream)
    closeQuietly(process.getErrorStream)
    val _ = process.destroyForcibly()

  private def startRunningProcess(
      process: Process,
      config: ZioProcessConfig,
      state: ProcessState,
      started: StartedFibers,
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): UIO[RunningProcess] =
    for
      // ZIO.acquireRelease executes acquire uninterruptibly; opt child fibers back in so teardown interrupts work.
      writerFiber <- startStdinWriter(
        process.getOutputStream,
        state.inputQueue,
        state.stdinClosed,
        state.stdinLock,
        state.writerDone,
      ).interruptible.forkDaemon.map(started.track)
      stdoutFiber <- startReader(
        process.getInputStream,
        config.chunkSize,
        state.coalescer,
        state.stdoutDone,
        if config.redirectErrorStream then None else Some(OutputCoalescer.StreamKind.Stdout),
      ).interruptible.forkDaemon.map(started.track)
      stderrFiber <-
        if config.redirectErrorStream then
          ZIO.succeed(closeQuietly(process.getErrorStream)) *>
            ZIO.succeed(state.stderrDone.countDown()).as(Option.empty[Fiber.Runtime[Nothing, Unit]])
        else
          startReader(
            process.getErrorStream,
            config.chunkSize,
            state.coalescer,
            state.stderrDone,
            Some(OutputCoalescer.StreamKind.Stderr),
          ).interruptible.forkDaemon
            .map(fiber => Some(started.track(fiber)))
      flushOnce = makeFlushOnce(state.coalescer, state.flushLock, feedTarget)
      tickerFiber <- (ZIO.sleep(config.flushInterval) *> flushOnce).forever.interruptible.forkDaemon.map(started.track)
      closeStdinAction = ZIO.uninterruptible {
        ZIO.succeed {
          state.stdinLock.synchronized {
            state.stdinClosed.set(true)
            state.inputQueue.clear()
            val _ = state.inputQueue.offer(StdinCloseSentinel)
          }
        } *> awaitBoundedClose(process.getOutputStream, writerFiber, state.writerDone, config.shutdownGrace)
      }
      monitorFiber <- startMonitor(
        process = process,
        config = config,
        state = state,
        closeStdinAction = closeStdinAction,
        stdoutStream = process.getInputStream,
        stdoutFiber = stdoutFiber,
        stderrStream = process.getErrorStream,
        stderrFiber = stderrFiber,
        tickerFiber = tickerFiber,
        flushOnce = flushOnce,
      ).interruptible.forkDaemon.map(started.track)
      handle           = new ZioProcess(
        process = process,
        config = config,
        statusRef = state.statusRef,
        exitPromise = state.exitPromise,
        stdinClosed = state.stdinClosed,
        stdinLock = state.stdinLock,
        inputQueue = state.inputQueue,
        terminatedFlag = state.terminatedFlag,
        terminateStarted = state.terminateStarted,
        terminateDone = state.terminateDone,
        abortSignal = state.abortSignal,
      )
    yield RunningProcess(handle, monitorFiber)

  private[zio] def makeFlushOnce(
      coalescer: OutputCoalescer,
      flushLock: Semaphore,
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): UIO[Unit] =
    flushLock.withPermit {
      ZIO.uninterruptibleMask { restore =>
        ZIO.succeed(coalescer.drain()).flatMap {
          case None        => ZIO.unit
          case Some(batch) =>
            val delivered = AtomicBoolean(false)
            restore(
              bridge.onRenderThread {
                if delivered.compareAndSet(false, true) then
                  try feedTarget(batch.text)
                  finally coalescer.ack(batch)
              }
            ).catchAllCause { cause =>
              if cause.isInterruptedOnly then
                ZIO.succeed {
                  // CAS guarantees at most one of render-thread delivery or requeue can win.
                  if delivered.compareAndSet(false, true) then coalescer.requeueFront(batch)
                } *> ZIO.refailCause(cause)
              else
                ZIO.succeed {
                  if delivered.compareAndSet(false, true) then coalescer.requeueFront(batch)
                  else coalescer.ack(batch)
                } *> bridge.reportCause(cause)
            }
        }
      }
    }

  private def startStdinWriter(
      out: OutputStream,
      queue: ArrayBlockingQueue[Array[Byte]],
      stdinClosed: AtomicBoolean,
      stdinLock: AnyRef,
      done: CountDownLatch,
  ): UIO[Unit] =
    def writeLoop: UIO[Unit] =
      ZIO
        .attemptBlockingInterrupt {
          val first = queue.take()
          if first eq StdinCloseSentinel then false
          else
            out.write(first)
            var keepGoing = true
            var next      = Option(queue.poll())
            while keepGoing && next.isDefined do
              next match
                case Some(chunk) if chunk eq StdinCloseSentinel => keepGoing = false
                case Some(chunk)                                =>
                  out.write(chunk)
                  next = Option(queue.poll())
                case None                                       => next = None
            out.flush()
            keepGoing
        }
        .flatMap(keepGoing => if keepGoing then writeLoop else ZIO.unit)
        .catchAll { _ =>
          ZIO.succeed {
            stdinLock.synchronized {
              stdinClosed.set(true)
              queue.clear()
            }
          }
        }
    writeLoop.ensuring(
      ZIO.succeed {
        closeQuietly(out)
        done.countDown()
      }
    )

  private def startReader(
      stream: InputStream,
      chunkSize: Int,
      coalescer: OutputCoalescer,
      done: CountDownLatch,
      streamKind: Option[OutputCoalescer.StreamKind],
  ): UIO[Unit] =
    ZIO
      .suspendSucceed {
        val buffer  = Array.ofDim[Byte](chunkSize)
        val decoder = new IncrementalUtf8Decoder

        def appendDecoded(text: String): UIO[Unit] =
          if text.isEmpty then ZIO.unit
          else
            streamKind match
              case Some(kind) =>
                ZIO.attemptBlockingInterrupt(coalescer.appendStream(kind, text)).catchAll(_ => ZIO.unit)
              case None       => ZIO.attemptBlockingInterrupt(coalescer.append(text)).catchAll(_ => ZIO.unit)

        def finishStream(): UIO[Unit] =
          streamKind match
            case Some(kind) => ZIO.succeed(coalescer.finishStream(kind))
            case None       => ZIO.unit

        def readLoop: UIO[Unit] =
          ZIO
            .attemptBlockingInterrupt(stream.read(buffer))
            .flatMap { count =>
              if count < 0 then appendDecoded(decoder.finish()) *> finishStream()
              else if count == 0 then readLoop
              else appendDecoded(decoder.decodeChunk(buffer, count)) *> readLoop
            }
            .catchAll(_ => appendDecoded(decoder.finish()) *> finishStream())

        readLoop
      }
      .ensuring(
        ZIO.succeed {
          streamKind.foreach(coalescer.finishStream)
          closeQuietly(stream)
          done.countDown()
        }
      )

  private def startMonitor(
      process: Process,
      config: ZioProcessConfig,
      state: ProcessState,
      closeStdinAction: UIO[Unit],
      stdoutStream: InputStream,
      stdoutFiber: Fiber.Runtime[Nothing, Unit],
      stderrStream: InputStream,
      stderrFiber: Option[Fiber.Runtime[Nothing, Unit]],
      tickerFiber: Fiber.Runtime[Nothing, Unit],
      flushOnce: UIO[Unit],
  ): UIO[Unit] =
    val waitForExit: UIO[Int] =
      ZIO
        .attemptBlockingInterrupt(process.waitFor())
        .catchAllCause(_ => ZIO.succeed(if process.isAlive then -1 else process.exitValue()))

    for
      exitCode <- waitForExit
      _        <- (
        for
          _ <- closeStdinAction
          _ <- awaitReader(stdoutStream, stdoutFiber, state.stdoutDone, state.abortSignal, config.shutdownGrace)
            .zipPar(
              stderrFiber match
                case Some(fiber) =>
                  awaitReader(stderrStream, fiber, state.stderrDone, state.abortSignal, config.shutdownGrace)
                case None        => ZIO.unit
            )
            .unit
          _ <- tickerFiber.interrupt
          _ <- ZIO.succeed(state.coalescer.flushAllPartials())
          // If the render bridge is stopping, saturated, or target throws, still finalize cleanly without hanging.
          _ <- flushOnce.catchAllCause(_ => ZIO.unit)
        yield ()
      ).ensuring(
        ZIO.succeed {
          state.coalescer.close()
          val next =
            if state.terminatedFlag.get() then ProcessStatus.Terminated(exitCode)
            else ProcessStatus.Exited(exitCode)
          val _    = state.statusRef.compareAndSet(ProcessStatus.Running, next)
        } *> state.exitPromise.succeed(exitCode).unit
      )
    yield ()

  private def boundedDrainNanos(grace: Duration): Long =
    math.max(MinTerminatedDrainNanos, grace.toNanos)

  private def awaitBoundedClose(
      resource: Closeable,
      fiber: Fiber.Runtime[Nothing, Unit],
      done: CountDownLatch,
      grace: Duration,
  ): UIO[Unit] =
    val waitNanos = boundedDrainNanos(grace)
    ZIO
      .attemptBlockingInterrupt(done.await(waitNanos, TimeUnit.NANOSECONDS))
      .catchAll(_ => ZIO.succeed(false))
      .flatMap { finished =>
        if finished then fiber.join
        else ZIO.succeed(closeQuietly(resource)) *> fiber.interruptFork.unit
      }

  private def awaitReader(
      stream: InputStream,
      fiber: Fiber.Runtime[Nothing, Unit],
      done: CountDownLatch,
      abortSignal: Promise[Nothing, Unit],
      grace: Duration,
  ): UIO[Unit] =
    val waitDone = ZIO.attemptBlockingInterrupt(done.await()).catchAll(_ => ZIO.unit) *> fiber.join
    abortSignal.isDone.flatMap { aborted =>
      if aborted then awaitBoundedClose(stream, fiber, done, grace)
      else waitDone.raceFirst(abortSignal.await *> awaitBoundedClose(stream, fiber, done, grace))
    }

  private def closeQuietly(resource: Closeable): Unit =
    try resource.close()
    catch case _: IOException => ()

/** Synchronized bounded decoded-output buffer shared between reader fibers and the periodic/final flusher.
  *
  * Enforces `pendingChars + inFlightChars <= maxPendingChars` so fast producers block on backpressure rather than
  * exhausting heap memory, and stores requeued batches in an `ArrayDeque` for O(1) front requeue.
  */
private[zio] object OutputCoalescer:
  enum StreamKind:
    case Stdout, Stderr

  private[zio] val DefaultIdleFlushNanos: Long = 100_000_000L

private[zio] final class OutputCoalescer(
    private val maxPendingChars: Int,
    private val idleFlushNanos: Long = OutputCoalescer.DefaultIdleFlushNanos,
):
  import OutputCoalescer.StreamKind

  final class Batch private[OutputCoalescer] (val text: String):
    private val settled                           = AtomicBoolean(false)
    private[OutputCoalescer] def claim(): Boolean = settled.compareAndSet(false, true)

  private final class PartialLine:
    val buffer: java.lang.StringBuilder = new java.lang.StringBuilder()
    var lastAppendNanos: Long           = 0L

  private val lock          = new AnyRef
  private val requeued      = new ArrayDeque[String]()
  private val pending       = new java.lang.StringBuilder()
  private val stdoutPartial = new PartialLine
  private val stderrPartial = new PartialLine
  private var pendingChars  = 0
  private var partialChars  = 0
  private var inFlightChars = 0
  private var closed        = false

  private def partialSlot(kind: StreamKind): PartialLine =
    kind match
      case StreamKind.Stdout => stdoutPartial
      case StreamKind.Stderr => stderrPartial

  private def safeTake(chunk: String, offset: Int, maxTake: Int): Int =
    if maxTake > 1 && Character.isHighSurrogate(chunk.charAt(offset + maxTake - 1)) then maxTake - 1
    else maxTake

  private def flushPartialLocked(slot: PartialLine): Unit =
    val slotLen = slot.buffer.length
    if slotLen > 0 then
      val _ = pending.append(slot.buffer)
      pendingChars += slotLen
      partialChars -= slotLen
      slot.buffer.setLength(0)

  private def flushPartialPrefixLocked(slot: PartialLine, chunk: String, start: Int, end: Int): Unit =
    flushPartialLocked(slot)
    val added = end - start
    if added > 0 then
      val _ = pending.append(chunk, start, end)
      pendingChars += added

  private def flushAllPartialsLocked(): Unit =
    flushPartialLocked(stdoutPartial)
    flushPartialLocked(stderrPartial)

  private def flushIdlePartialsLocked(nowNanos: Long): Unit =
    if stdoutPartial.buffer.length > 0 && nowNanos - stdoutPartial.lastAppendNanos >= idleFlushNanos then
      flushPartialLocked(stdoutPartial)
    if stderrPartial.buffer.length > 0 && nowNanos - stderrPartial.lastAppendNanos >= idleFlushNanos then
      flushPartialLocked(stderrPartial)

  def append(chunk: String): Unit =
    if chunk.nonEmpty then
      lock.synchronized {
        var offset = 0
        while offset < chunk.length && !closed do
          val space = maxPendingChars - pendingChars - inFlightChars - partialChars
          if space <= 0 then lock.wait()
          else
            val remaining = chunk.length - offset
            if remaining <= space then
              val _ = pending.append(chunk, offset, chunk.length)
              pendingChars += remaining
              offset = chunk.length
            else
              val take = safeTake(chunk, offset, space)
              val end  = offset + take
              val _    = pending.append(chunk, offset, end)
              pendingChars += take
              offset = end
      }

  /** Appends decoded output for one stream when stdout and stderr are unmerged.
    *
    * Complete `\n`-terminated prefixes are moved into the shared queue atomically under `lock` so competing streams
    * cannot splice mid-line. Trailing incomplete fragments remain buffered until `\n`, [[finishStream]], idle expiry
    * during [[drain]], or full-buffer saturation (to prevent backpressure deadlock).
    */
  def appendStream(kind: StreamKind, chunk: String): Unit =
    if chunk.nonEmpty then
      lock.synchronized {
        val slot   = partialSlot(kind)
        var offset = 0
        while offset < chunk.length && !closed do
          val used = pendingChars + inFlightChars + partialChars
          if used >= maxPendingChars then
            if pendingChars == 0 && inFlightChars == 0 && partialChars > 0 then flushAllPartialsLocked()
            else lock.wait()
          else
            val space = maxPendingChars - used
            val nlIdx = chunk.indexOf('\n', offset)
            if nlIdx >= 0 && nlIdx - offset + 1 <= space then
              flushPartialPrefixLocked(slot, chunk, offset, nlIdx + 1)
              offset = nlIdx + 1
            else if nlIdx >= 0 then
              val take = safeTake(chunk, offset, space)
              flushPartialPrefixLocked(slot, chunk, offset, offset + take)
              offset += take
            else
              val remaining = chunk.length - offset
              val take      =
                if remaining <= space then remaining
                else safeTake(chunk, offset, space)
              val _         = slot.buffer.append(chunk, offset, offset + take)
              partialChars += take
              slot.lastAppendNanos = System.nanoTime()
              offset += take
      }

  def finishStream(kind: StreamKind): Unit =
    lock.synchronized {
      if !closed then flushPartialLocked(partialSlot(kind))
    }

  def flushAllPartials(): Unit =
    lock.synchronized {
      if !closed then flushAllPartialsLocked()
    }

  def requeueFront(batch: Batch): Unit =
    if batch.claim() then
      lock.synchronized {
        inFlightChars = math.max(0, inFlightChars - batch.text.length)
        if !closed && batch.text.nonEmpty then
          requeued.addFirst(batch.text)
          pendingChars += batch.text.length
        else lock.notifyAll()
      }

  def ack(batch: Batch): Unit =
    if batch.claim() then
      lock.synchronized {
        inFlightChars = math.max(0, inFlightChars - batch.text.length)
        lock.notifyAll()
      }

  def drain(): Option[Batch] = drain(System.nanoTime())

  def drain(nowNanos: Long): Option[Batch] =
    lock.synchronized {
      flushIdlePartialsLocked(nowNanos)
      if pendingChars == 0 then None
      else
        val text =
          if requeued.isEmpty then pending.toString()
          else
            val out = new StringBuilder(pendingChars)
            while !requeued.isEmpty do
              val _ = out.append(requeued.pollFirst())
            if !pending.isEmpty then
              val _ = out.append(pending)
            out.toString()
        requeued.clear()
        pending.setLength(0)
        pendingChars = 0
        inFlightChars += text.length
        Some(new Batch(text))
    }

  def close(): Unit =
    lock.synchronized {
      closed = true
      requeued.clear()
      pending.setLength(0)
      pendingChars = 0
      stdoutPartial.buffer.setLength(0)
      stderrPartial.buffer.setLength(0)
      partialChars = 0
      lock.notifyAll()
    }

/** Single-threaded incremental UTF-8 decoder preserving incomplete trailing multi-byte sequences across read chunks and
  * substituting malformed bytes with U+FFFD (`CodingErrorAction.REPLACE`).
  */
private final class IncrementalUtf8Decoder:
  private val decoder: CharsetDecoder =
    StandardCharsets.UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE)
      .onUnmappableCharacter(CodingErrorAction.REPLACE)

  private var carry: Array[Byte] = Array.emptyByteArray

  def decodeChunk(bytes: Array[Byte], length: Int): String =
    if length <= 0 then ""
    else
      val combined =
        if carry.isEmpty then ByteBuffer.wrap(bytes, 0, length)
        else
          val merged = Array.ofDim[Byte](carry.length + length)
          System.arraycopy(carry, 0, merged, 0, carry.length)
          System.arraycopy(bytes, 0, merged, carry.length, length)
          ByteBuffer.wrap(merged)

      val charBuf = CharBuffer.allocate(math.max(16, combined.remaining()))
      val out     = new StringBuilder()
      drainDecode(combined, charBuf, out, endOfInput = false)

      if combined.hasRemaining then
        val remaining = Array.ofDim[Byte](combined.remaining())
        combined.get(remaining)
        carry = remaining
      else carry = Array.emptyByteArray

      out.toString()

  def finish(): String =
    val combined = ByteBuffer.wrap(carry)
    carry = Array.emptyByteArray
    val charBuf  = CharBuffer.allocate(16)
    val out      = new StringBuilder()
    drainDecode(combined, charBuf, out, endOfInput = true)

    var flushing = true
    while flushing do
      val result = decoder.flush(charBuf)
      charBuf.flip()
      if charBuf.hasRemaining then
        val _ = out.append(charBuf)
      charBuf.clear()
      if result.isUnderflow then flushing = false

    decoder.reset()
    out.toString()

  private def drainDecode(
      input: ByteBuffer,
      output: CharBuffer,
      target: StringBuilder,
      endOfInput: Boolean,
  ): Unit =
    var decoding = true
    while decoding do
      val result = decoder.decode(input, output, endOfInput)
      output.flip()
      if output.hasRemaining then
        val _ = target.append(output)
      output.clear()
      if result.isUnderflow || result.isError then decoding = false
