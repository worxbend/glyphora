package io.worxbend.tui.zio

import zio.{Duration, Fiber, Promise, Scope, Semaphore, UIO, ZIO, durationInt}

import java.io.{Closeable, IOException, InputStream, OutputStream}
import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CharsetDecoder, CodingErrorAction, StandardCharsets}
import java.nio.file.Path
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
  * constraints (`command`, `chunkSize`, `flushInterval`, `shutdownGrace`, `inputQueueCapacity`) are validated when
  * spawning before any OS process is created.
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
)

/** Handle to a scoped subprocess whose stdout (and stderr when unmerged) is decoded incrementally as UTF-8 and fed in
  * coalesced batches onto a `ZioBridge` render thread.
  *
  * Every operation is safe to call from any fiber:
  *   - [[send]] and [[sendInput]] perform non-blocking bounded enqueue onto a single stdin writer fiber.
  *   - [[awaitExit]] waits on a `Promise` that completes only after the process exits, reader fibers drain, and the
  *     final output batch has been flushed on the render thread (or skipped if the bridge is already stopping).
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

  private val StdinCloseSentinel: Array[Byte] = Array.emptyByteArray
  private val MinTerminatedDrainNanos: Long   = 250_000_000L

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
    else if config.chunkSize <= 0 then
      Left(IllegalArgumentException(s"chunkSize must be positive, got ${config.chunkSize}"))
    else if config.flushInterval.isZero || config.flushInterval.isNegative then
      Left(IllegalArgumentException(s"flushInterval must be positive, got ${config.flushInterval}"))
    else if config.shutdownGrace.isNegative then
      Left(IllegalArgumentException(s"shutdownGrace must not be negative, got ${config.shutdownGrace}"))
    else if config.inputQueueCapacity <= 0 then
      Left(IllegalArgumentException(s"inputQueueCapacity must be positive, got ${config.inputQueueCapacity}"))
    else Right(argv)

  private def buildProcessBuilder(config: ZioProcessConfig, argv: Vector[String]): ProcessBuilder =
    val builder = new ProcessBuilder(argv.asJava)
    builder.redirectErrorStream(config.redirectErrorStream)
    config.workingDirectory.foreach(dir => builder.directory(dir.toFile))
    val env     = builder.environment()
    if !config.inheritEnvironment then env.clear()
    config.environment.foreach { case (key, value) => val _ = env.put(key, value) }
    builder

  private def spawnWith(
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

  private def acquireProcess(
      config: ZioProcessConfig,
      argv: Vector[String],
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): ZIO[Any, Throwable, RunningProcess] =
    for
      process          <- ZIO.attemptBlocking(buildProcessBuilder(config, argv).start())
      statusRef        <- ZIO.succeed(AtomicReference[ProcessStatus](ProcessStatus.Running))
      exitPromise      <- Promise.make[Nothing, Int]
      stdinClosed      <- ZIO.succeed(AtomicBoolean(false))
      inputQueue       <- ZIO.succeed(new ArrayBlockingQueue[Array[Byte]](config.inputQueueCapacity))
      terminatedFlag   <- ZIO.succeed(AtomicBoolean(false))
      terminateStarted <- ZIO.succeed(AtomicBoolean(false))
      terminateDone    <- Promise.make[Nothing, Int]
      coalescer        <- ZIO.succeed(new OutputCoalescer)
      flushLock        <- Semaphore.make(1)
      stdoutDone       <- ZIO.succeed(CountDownLatch(1))
      stderrDone       <- ZIO.succeed(CountDownLatch(1))
      stdinLock        <- ZIO.succeed(new AnyRef)
      // ZIO.acquireRelease executes acquire uninterruptibly; opt child fibers back in so teardown interrupts work.
      writerFiber      <- startStdinWriter(
        process.getOutputStream,
        inputQueue,
        stdinClosed,
        stdinLock,
      ).interruptible.forkDaemon
      stdoutFiber      <- startReader(
        process.getInputStream,
        config.chunkSize,
        coalescer,
        stdoutDone,
      ).interruptible.forkDaemon
      stderrFiber      <-
        if config.redirectErrorStream then
          ZIO.succeed(closeQuietly(process.getErrorStream)) *>
            ZIO.succeed(stderrDone.countDown()).as(Option.empty[Fiber.Runtime[Nothing, Unit]])
        else
          startReader(process.getErrorStream, config.chunkSize, coalescer, stderrDone).interruptible.forkDaemon
            .map(Some(_))
      flushOnce = makeFlushOnce(coalescer, flushLock, feedTarget)
      tickerFiber <- (ZIO.sleep(config.flushInterval) *> flushOnce).forever.interruptible.forkDaemon
      closeStdinAction = ZIO.uninterruptible {
        ZIO.succeed {
          stdinLock.synchronized {
            stdinClosed.set(true)
            inputQueue.clear()
            val _ = inputQueue.offer(StdinCloseSentinel)
          }
        } *> writerFiber.join
      }
      monitorFiber <- startMonitor(
        process = process,
        config = config,
        statusRef = statusRef,
        exitPromise = exitPromise,
        terminatedFlag = terminatedFlag,
        closeStdinAction = closeStdinAction,
        stdoutStream = process.getInputStream,
        stdoutFiber = stdoutFiber,
        stdoutDone = stdoutDone,
        stderrStream = process.getErrorStream,
        stderrFiber = stderrFiber,
        stderrDone = stderrDone,
        tickerFiber = tickerFiber,
        flushOnce = flushOnce,
      ).interruptible.forkDaemon
      handle           = new ZioProcess(
        process = process,
        config = config,
        statusRef = statusRef,
        exitPromise = exitPromise,
        stdinClosed = stdinClosed,
        stdinLock = stdinLock,
        inputQueue = inputQueue,
        terminatedFlag = terminatedFlag,
        terminateStarted = terminateStarted,
        terminateDone = terminateDone,
      )
    yield RunningProcess(handle, monitorFiber)

  private def makeFlushOnce(
      coalescer: OutputCoalescer,
      flushLock: Semaphore,
      feedTarget: String => Unit,
  )(using bridge: ZioBridge[Any]): UIO[Unit] =
    flushLock.withPermit {
      ZIO.uninterruptibleMask { restore =>
        ZIO.succeed(coalescer.drain()).flatMap { batch =>
          if batch.isEmpty then ZIO.unit
          else
            val delivered = AtomicBoolean(false)
            restore(
              bridge.onRenderThread {
                if delivered.compareAndSet(false, true) then feedTarget(batch)
              }
            ).onInterrupt(ZIO.succeed {
              if !delivered.get() then coalescer.requeueFront(batch)
            })
        }
      }
    }

  private def startStdinWriter(
      out: OutputStream,
      queue: ArrayBlockingQueue[Array[Byte]],
      stdinClosed: AtomicBoolean,
      stdinLock: AnyRef,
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
    writeLoop.ensuring(ZIO.succeed(closeQuietly(out)))

  private def startReader(
      stream: InputStream,
      chunkSize: Int,
      coalescer: OutputCoalescer,
      done: CountDownLatch,
  ): UIO[Unit] =
    ZIO.suspendSucceed {
      val buffer  = Array.ofDim[Byte](chunkSize)
      val decoder = new IncrementalUtf8Decoder

      def readLoop: UIO[Unit] =
        ZIO
          .attemptBlockingInterrupt(stream.read(buffer))
          .flatMap { count =>
            if count < 0 then
              val tail = decoder.finish()
              if tail.nonEmpty then ZIO.succeed(coalescer.append(tail)) else ZIO.unit
            else if count == 0 then readLoop
            else
              val decoded = decoder.decodeChunk(buffer, count)
              val append  = if decoded.nonEmpty then ZIO.succeed(coalescer.append(decoded)) else ZIO.unit
              append *> readLoop
          }
          .catchAll { _ =>
            val tail = decoder.finish()
            if tail.nonEmpty then ZIO.succeed(coalescer.append(tail)) else ZIO.unit
          }

      readLoop.ensuring(
        ZIO.succeed {
          closeQuietly(stream)
          done.countDown()
        }
      )
    }

  private def startMonitor(
      process: Process,
      config: ZioProcessConfig,
      statusRef: AtomicReference[ProcessStatus],
      exitPromise: Promise[Nothing, Int],
      terminatedFlag: AtomicBoolean,
      closeStdinAction: UIO[Unit],
      stdoutStream: InputStream,
      stdoutFiber: Fiber.Runtime[Nothing, Unit],
      stdoutDone: CountDownLatch,
      stderrStream: InputStream,
      stderrFiber: Option[Fiber.Runtime[Nothing, Unit]],
      stderrDone: CountDownLatch,
      tickerFiber: Fiber.Runtime[Nothing, Unit],
      flushOnce: UIO[Unit],
  ): UIO[Unit] =
    val waitForExit: UIO[Int] =
      ZIO
        .attemptBlockingInterrupt(process.waitFor())
        .catchAll(_ => ZIO.succeed(if process.isAlive then -1 else process.exitValue()))

    for
      exitCode <- waitForExit
      _        <- closeStdinAction
      _        <- awaitReader(stdoutStream, stdoutFiber, stdoutDone, terminatedFlag, config.shutdownGrace)
      _        <- stderrFiber match
        case Some(fiber) => awaitReader(stderrStream, fiber, stderrDone, terminatedFlag, config.shutdownGrace)
        case None        => ZIO.unit
      _        <- tickerFiber.interrupt
      // If the render bridge is already stopping or retired, onRenderThread interrupts; exit cleanly without hanging.
      _        <- flushOnce.catchAllCause(cause => if cause.isInterruptedOnly then ZIO.unit else ZIO.refailCause(cause))
      _        <- ZIO.succeed {
        val next =
          if terminatedFlag.get() then ProcessStatus.Terminated(exitCode)
          else ProcessStatus.Exited(exitCode)
        val _    = statusRef.compareAndSet(ProcessStatus.Running, next)
      }
      _        <- exitPromise.succeed(exitCode)
    yield ()

  private def awaitReader(
      stream: InputStream,
      fiber: Fiber.Runtime[Nothing, Unit],
      done: CountDownLatch,
      terminatedFlag: AtomicBoolean,
      grace: Duration,
  ): UIO[Unit] =
    if !terminatedFlag.get() then fiber.join
    else
      val waitNanos = math.max(MinTerminatedDrainNanos, grace.toNanos)
      ZIO
        .attemptBlockingInterrupt(done.await(waitNanos, TimeUnit.NANOSECONDS))
        .catchAll(_ => ZIO.succeed(false))
        .flatMap { finished =>
          if finished then fiber.join
          else ZIO.succeed(closeQuietly(stream)) *> fiber.interrupt.unit
        }

  private def closeQuietly(resource: Closeable): Unit =
    try resource.close()
    catch case _: IOException => ()

/** Synchronized decoded-output buffer shared between reader fibers and the periodic/final flusher. */
private final class OutputCoalescer:
  private val lock    = new AnyRef
  private val pending = new StringBuilder()

  def append(chunk: String): Unit =
    lock.synchronized {
      val _ = pending.append(chunk)
    }

  def requeueFront(batch: String): Unit =
    lock.synchronized {
      val _ = pending.insert(0, batch)
    }

  def drain(): String =
    lock.synchronized {
      if pending.isEmpty then ""
      else
        val batch = pending.toString()
        pending.setLength(0)
        batch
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
