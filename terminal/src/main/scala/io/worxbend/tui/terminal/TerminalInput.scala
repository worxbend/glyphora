package io.worxbend.tui.terminal

import org.jline.nativ.CLibrary
import org.jline.terminal.Terminal
import org.jline.terminal.impl.{AbstractUnixSysTerminal, PosixSysTerminal}
import org.jline.utils.{NonBlocking, NonBlockingInputStream, NonBlockingReader}

import java.io.{FileDescriptor, FileInputStream, InterruptedIOException}
import scala.annotation.tailrec

/** A synchronous reader cannot steal a subprocess's first key after its caller has stopped polling.
  *
  * JLine 4's flattened Unix terminal uses a background pump even with software signals disabled. In 4.4.5 its declared
  * JNI pollForInput method is missing from the shipped native library, so the pump can remain blocked indefinitely.
  * Poll the JDK descriptor's available bytes synchronously instead, with interruptible bounded waits and JLine's
  * incremental charset decoder. isatty distinguishes a hung-up terminal from an idle one. This path is only for Unix
  * system terminals; the older PTY terminal already exposes a timed stream. Glyphora handles control keys/signals.
  * Other implementations retain their reader and use Terminal.pause(true) where supported during handover.
  */
private[terminal] object TerminalInput:
  private val PollSliceMillis: Long = 5L
  private val NanosPerMilli: Long   = 1_000_000L
  private val StdinFd: Int          = 0
  private val NoPeeked: Int         = -1

  // Never close this shared descriptor; one wrapper for the process, not one retained FileDescriptor parent per run.
  private lazy val stdin = FileInputStream(FileDescriptor.in)

  def readerFor(terminal: Terminal): NonBlockingReader =
    terminal match
      case _: AbstractUnixSysTerminal =>
        NonBlocking.nonBlocking(terminal.getName, polledStream(), terminal.inputEncoding())
      case system: PosixSysTerminal   =>
        system.getPty.getSlaveInput match
          case input: NonBlockingInputStream =>
            NonBlocking.nonBlocking(terminal.getName, input, terminal.inputEncoding())
          case _                             => terminal.reader()
      case _                          => terminal.reader()

  private[terminal] def polledStream(): NonBlockingInputStream =
    polledStream(() => stdin.available(), () => stdin.read(), () => CLibrary.isatty(StdinFd) != 0)

  private[terminal] def polledStream(
      available: () => Int,
      readByte: () => Int,
      isTty: () => Boolean,
  ): NonBlockingInputStream =
    PolledStdin(available, readByte, isTty)

  private final class PolledStdin(
      available: () => Int,
      readByte: () => Int,
      isTty: () => Boolean,
  ) extends NonBlockingInputStream:
    private var peeked: Int = NoPeeked

    override def read(timeout: Long, peek: Boolean): Int =
      val next = if peeked >= 0 then peeked else poll(timeout)
      peeked = if peek && next >= 0 then next else NoPeeked
      next

    private def poll(timeout: Long): Int =
      val started = System.nanoTime()

      @tailrec
      def loop(remaining: Long): Int =
        if Thread.interrupted() then throw InterruptedIOException()
        if available() > 0 then readByte()
        else if !isTty() then NonBlockingInputStream.EOF
        else if timeout > 0 && remaining <= 0 then NonBlockingInputStream.READ_EXPIRED
        else
          val slice         = if timeout <= 0 then PollSliceMillis else math.min(PollSliceMillis, remaining)
          try Thread.sleep(slice)
          catch case _: InterruptedException => throw InterruptedIOException()
          val nextRemaining =
            if timeout > 0 then timeout - (System.nanoTime() - started) / NanosPerMilli else remaining
          loop(nextRemaining)

      loop(timeout)
