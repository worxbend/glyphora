package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.terminal.StreamBackend
import io.worxbend.tui.testsupport.FuzzHarness

import org.scalatest.funsuite.AnyFunSuite

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.UTF_8

final class StylesheetFuzzSpec extends AnyFunSuite:

  test("fuzz Stylesheet.parse on arbitrary CSS-like, Unicode, and malformed inputs"):
    val tokens = IndexedSeq(
      "$fg",
      "$bg",
      ":focus",
      ":hover",
      ":pressed",
      ":disabled",
      ".card",
      "#root",
      "button",
      "/* comment */",
      "// line\n",
      "{",
      "}",
      ";",
      ":",
      "fg: #ff00aa;",
      "bg: rgb(1, 2, 3);",
      "opacity: 0.5;",
      "bold: true;",
      "$a: $b; $b: $a;",
    )
    FuzzHarness.check("Stylesheet.parse", iterations = 400) { gen =>
      val input =
        if gen.nextBoolean() then Vector.fill(gen.nextIntBetween(0, 16))(gen.choose(tokens)).mkString(" ")
        else gen.nextUnicodeString(48)
      val _     = Stylesheet.parse(input)
    }

  test("TuiApp does not hijack global System.out when running on StreamBackend"):
    val origOut = System.out
    val in      = ByteArrayInputStream("q".getBytes(UTF_8))
    val out     = ByteArrayOutputStream()
    val backend = new StreamBackend(in, out, Size(20, 4))
    var seenOut = origOut
    val app     = new TuiApp:
      override def onStart(): Unit                           =
        seenOut = System.out
        quit()
      override def view(using ReactiveScope, Theme): Element = text("stream")
    val result  = app.runWith(backend)
    assert(result == Right(()))
    assert(seenOut eq origOut, "TuiApp must not redirect process-global System.out for StreamBackend")
