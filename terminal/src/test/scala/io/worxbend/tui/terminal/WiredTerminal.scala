package io.worxbend.tui.terminal

import org.jline.terminal.Terminal
import org.jline.terminal.impl.LineDisciplineTerminal

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8

/** A [[JLine3Backend]] over a real JLine terminal whose output is a byte sink and whose input never delivers.
  *
  * The terminal is a `LineDisciplineTerminal`: a real JLine terminal, with JLine's own terminfo parsing, attribute
  * handling and output encoder, whose "device" is a byte array. Two properties make it the right one and
  * `TerminalBuilder.streams(…)` the wrong one on JLine 4:
  *
  *   - the builder now hands non-system streams to a provider that opens an actual pty, so the bytes reach the sink on
  *     a pump thread (races) and JLine writes its own capability queries into the sink on construction (noise);
  *   - a `LineDisciplineTerminal` writes through synchronously and emits nothing of its own, so a byte in the sink is a
  *     byte this backend wrote.
  *
  * `env` is the environment the backend reads its `GLYPHORA_*` and multiplexer variables from — empty unless a test
  * names one, so the developer's own shell cannot change what a suite asserts. `knownCapabilities` skips the capability
  * probe, as [[JLine3Backend.create]]'s parameter of the same name does.
  *
  * Single-threaded: one test owns one harness.
  */
private[terminal] final class WiredTerminal(
    termType: String,
    env: Map[String, String],
    knownCapabilities: Option[TerminalCapabilities],
):

  private val sink = ByteArrayOutputStream()

  /** The JLine terminal under the backend, for a test that needs to resize it or read its attributes. */
  val terminal: Terminal =
    LineDisciplineTerminal("glyphora-contract", termType, sink, UTF_8, Terminal.SignalHandler.SIG_IGN)

  /** The backend under test. */
  val backend: JLine3Backend = JLine3Backend.wrapping(terminal, ColorDepth.TrueColor, env, knownCapabilities)

  /** Everything written to the terminal since the last [[forget]], decoded the way the terminal encoded it. */
  def written: String = sink.toString(UTF_8)

  /** Drops what has been written so far, so the next assertion reads one operation's output and not the set-up's. */
  def forget(): Unit = sink.reset()

private[terminal] object WiredTerminal:

  /** Runs `body` over a fresh harness and closes its backend afterwards, on the failure path too.
    *
    * Closing twice is part of the backend's contract — the shutdown hook races the runner's teardown — so a test that
    * has already closed the backend itself is not disturbed by this.
    */
  def using[A](
      termType: String,
      env: Map[String, String] = Map.empty,
      knownCapabilities: Option[TerminalCapabilities] = None,
  )(body: WiredTerminal => A): A =
    val harness = WiredTerminal(termType, env, knownCapabilities)
    try body(harness)
    finally
      val _ = harness.backend.close()
