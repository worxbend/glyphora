package io.worxbend.tui.dsl

import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions

/** Security hardening regressions for `tui-dsl`: argument-injection prevention in `ExternalEditor.open` and secret
  * undo/clipboard isolation in masked/hidden inputs.
  */
final class DslSecuritySpec extends AnyFunSuite:

  test("ExternalEditor.open normalizes relative paths starting with - or + and ignores non-positive line numbers"):
    val dir      = Files.createTempDirectory("glyphora-ext-sec")
    val recorded = dir.resolve("argv.txt")
    val script   = dir.resolve("editor.sh")
    try
      Files.writeString(script, s"""#!/usr/bin/env sh\nprintf '%s\\n' "$$@" > "$recorded"\n""")
      Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
      val hostilePath = Path.of("+!id")
      ExternalEditor.open(Seq(script.toString), hostilePath, line = Some(-3), suspend = body => body)
      val args        = Files.readString(recorded).linesIterator.toSeq
      assert(args.size == 1)
      assert(args.head == hostilePath.toAbsolutePath.normalize.toString)
      assert(!args.head.startsWith("+") && !args.head.startsWith("-"))
    finally
      val _ = Files.deleteIfExists(recorded)
      val _ = Files.deleteIfExists(script)
      val _ = Files.deleteIfExists(dir)

  test("masked InputElement and hidden TextAreaElement never retain secrets in undo history"):
    val inputState = TextInputState()
    val areaState  = TextAreaState()
    val app        = new TuiApp:
      def view(using ReactiveScope, Theme): Element =
        column(
          input(inputState).masked().autofocus,
          textArea(areaState).hidden,
        )
    Pilot.using(Size(30, 6))(app.runWith(_)) { pilot =>
      pilot.typeText("s3cret")
      pilot.press("ctrl+u")
      assert(inputState.value.isEmpty)
      pilot.press("ctrl+z")
      assert(inputState.value.isEmpty, "Ctrl+Z must not restore a killed secret")

      pilot.press("tab")
      pilot.typeText("hidden-secret")
      assert(!pilot.screenText.contains("hidden-secret"))
      pilot.press("ctrl+u")
      pilot.press("ctrl+z")
      assert(areaState.value.isEmpty, "Ctrl+Z must not restore a hidden textArea secret")
    }
