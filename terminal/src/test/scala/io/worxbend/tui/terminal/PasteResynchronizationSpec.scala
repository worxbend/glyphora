package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Event, KeyEvent}

import org.scalatest.funsuite.AnyFunSuite

import io.worxbend.tui.terminal.ScriptedInput.interrupting

/** Exhausting a paste budget yields to the caller, never hands its untrusted remainder to key decoding. */
final class PasteResynchronizationSpec extends AnyFunSuite:

  test("drain exhaustion keeps bounded resynchronization across wakes and a split terminator"):
    val opening                     = "\u001b[200~"
    val limit                       = 1 << 20
    val drainLimit                  = limit * 16
    // The second drain ends halfway through the terminator. Its rolling tail must survive the yield and wake.
    val remaining                   = "1~x"
    val prefix                      = "\u001b[20"
    def entryAt(consumed: Int): Int =
      val at = consumed - opening.length
      if consumed < opening.length then opening.charAt(consumed).toInt
      else if at < drainLimit then 'a'.toInt
      else if at == drainLimit + 1 then '\n'.toInt
      else if at < 2 * drainLimit - prefix.length then 'q'.toInt
      else if at < 2 * drainLimit then prefix.charAt(at - (2 * drainLimit - prefix.length)).toInt
      else if at < 2 * drainLimit + remaining.length then remaining.charAt(at - 2 * drainLimit).toInt
      else InputDecoder.ReadExpired
    val script                      = interrupting(
      entryAt,
      List(opening.length + 100, opening.length + drainLimit + 1, opening.length + 2 * drainLimit),
    )
    val input                       = script.decoder
    assert(input.decode(10L).isEmpty)
    assert(input.decode(10L).contains(Event.Paste("a" * limit)))
    assert(script.consumed == opening.length + drainLimit)
    assert(input.decode(10L).isEmpty) // wake in the discarded payload
    assert(input.decode(10L).isEmpty) // the next bounded batch, not a q command or a second paste
    assert(script.consumed == opening.length + 2 * drainLimit)
    assert(input.decode(10L).isEmpty) // wake inside the terminator
    assert(input.decode(10L).isEmpty) // consume its remainder, without another paste event
    assert(input.decode(10L).contains(Event.Key(KeyEvent.char('x'))))

  test("late payload after stall exhaustion is discarded until the real terminator"):
    val opening   = "\u001b[200~half"
    val remaining = "q\n\u001b[201~x"
    val stalls    = Vector.fill(10)(InputDecoder.ReadExpired)
    // the wake lands inside the late terminator, five entries into the remainder
    val script    =
      interrupting(opening.map(_.toInt) ++ stalls ++ remaining.map(_.toInt), List(opening.length + 10 + 5), stalls.head)
    val input     = script.decoder
    assert(input.decode(10L).contains(Event.Paste("half")))
    assert(script.consumed == opening.length + 10)
    assert(input.decode(10L).isEmpty)
    assert(input.decode(10L).isEmpty)
    assert(input.decode(10L).contains(Event.Key(KeyEvent.char('x'))))

  test("EOF while resynchronizing a stalled paste latches without delivering the payload twice"):
    val script  =
      ("\u001b[200~half".map(_.toInt) ++ Vector.fill(10)(InputDecoder.ReadExpired) ++ "q\n".map(_.toInt)).iterator
    var reads   = 0
    val input   = InputDecoder { _ =>
      reads += 1
      if script.hasNext then script.next() else InputDecoder.EndOfStream
    }
    assert(input.decode(10L).contains(Event.Paste("half")))
    assert(input.decode(10L).isEmpty)
    val endedAt = reads
    assert(input.decode(10L).contains(Event.EndOfInput))
    assert(input.decode(10L).contains(Event.EndOfInput))
    assert(reads == endedAt)
