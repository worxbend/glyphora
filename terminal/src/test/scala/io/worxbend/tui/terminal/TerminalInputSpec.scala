package io.worxbend.tui.terminal

import org.jline.utils.NonBlockingInputStream
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicInteger

final class TerminalInputSpec extends AnyFunSuite:

  test("polledStream(1L) re-checks availability after its 1 ms sleep and reads arriving bytes"):
    val checks = AtomicInteger(0)
    val stream = TerminalInput.polledStream(
      available = () => if checks.incrementAndGet() >= 2 then 1 else 0,
      readByte = () => 'x'.toInt,
      isTty = () => true,
    )
    assert(stream.read(1L, false) == 'x'.toInt)
    assert(checks.get() >= 2)

  test("polledStream(1L) returns READ_EXPIRED when no byte arrives after the final availability check"):
    val checks = AtomicInteger(0)
    val stream = TerminalInput.polledStream(
      available = () =>
        val _ = checks.incrementAndGet()
        0
      ,
      readByte = () => fail("readByte must not be called when no byte is available"),
      isTty = () => true,
    )
    assert(stream.read(1L, false) == NonBlockingInputStream.READ_EXPIRED)
    assert(checks.get() >= 2)

  test("polledStream(1L) detects TTY hangup after its final sleep"):
    val ttyChecks = AtomicInteger(0)
    val stream    = TerminalInput.polledStream(
      available = () => 0,
      readByte = () => fail("readByte must not be called on EOF"),
      isTty = () => ttyChecks.incrementAndGet() < 2,
    )
    assert(stream.read(1L, false) == NonBlockingInputStream.EOF)
    assert(ttyChecks.get() >= 2)

  test("polledStream peek caches a byte across reads without re-polling"):
    val checks    = AtomicInteger(0)
    val stream    = TerminalInput.polledStream(
      available = () => if checks.incrementAndGet() >= 2 then 1 else 0,
      readByte = () => 'z'.toInt,
      isTty = () => true,
    )
    assert(stream.read(1L, true) == 'z'.toInt)
    val afterPeek = checks.get()
    assert(stream.read(1L, false) == 'z'.toInt)
    assert(checks.get() == afterPeek)
