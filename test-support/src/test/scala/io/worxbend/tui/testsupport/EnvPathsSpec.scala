package io.worxbend.tui.testsupport

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Path

/** Pins the rule `GoldenFrames` and `Tape` read their output directories by: unset or blank is "not set", and a
  * relative path fails rather than resolving against the forked test JVM's sandbox, where the files would be lost.
  */
final class EnvPathsSpec extends AnyFunSuite:

  test("an unset variable names no directory"):
    assert(EnvPaths.absoluteDirectory("GLYPHORA_GOLDEN_UPDATE", None).isEmpty)

  test("a blank variable names no directory"):
    assert(EnvPaths.absoluteDirectory("GLYPHORA_GOLDEN_UPDATE", Some("")).isEmpty)

  test("an absolute path is returned as given"):
    val root = Path.of("/tmp/glyphora-resources").toAbsolutePath
    assert(EnvPaths.absoluteDirectory("GLYPHORA_GOLDEN_UPDATE", Some(root.toString)).contains(root))

  test("a relative path fails, naming the variable and the value, instead of writing into the sandbox"):
    val error = intercept[AssertionError](EnvPaths.absoluteDirectory("GLYPHORA_GOLDEN_UPDATE", Some("golden-rel")))
    assert(error.getMessage.contains("GLYPHORA_GOLDEN_UPDATE must be an absolute path"))
    assert(error.getMessage.endsWith("got golden-rel"))

  test("a relative-path failure attributes its top stack frame to the caller"):
    val error = intercept[AssertionError](EnvPaths.absoluteDirectory("GLYPHORA_GOLDEN_UPDATE", Some("golden-rel")))
    val top   = error.getStackTrace.head
    assert(top.getClassName == classOf[EnvPathsSpec].getName)
    assert(top.getFileName == "EnvPathsSpec.scala")
