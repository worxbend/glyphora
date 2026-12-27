package io.worxbend.tui.testsupport

import io.worxbend.tui.core.{Buffer, Rect}

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files

/** Security hardening regressions for `tui-test`: path-traversal rejection in fixture, report, and tape names. */
final class TestSupportSecuritySpec extends AnyFunSuite:

  test("GoldenFrames, StyledGoldens, and Tape reject traversal and absolute names"):
    val dir    = Files.createTempDirectory("glyphora-testsupport-sec")
    val buffer = Buffer(Rect(0, 0, 2, 1))
    try
      for hostile <- Seq("../escape", "/etc/passwd", "sub/nested", "..", ".hidden", "") do
        assertThrows[IllegalArgumentException](GoldenFrames.fixtureFile(dir, hostile))
        assertThrows[IllegalArgumentException](GoldenFrames.styledFixtureFile(dir, hostile))
        assertThrows[IllegalArgumentException](StyledGoldens.writeReport(dir, hostile, buffer, buffer))
        assertThrows[IllegalArgumentException](
          Tape.run(Tape(Seq.empty), dir, hostile)(_ => Right(()))
        )
    finally
      val _ = Files.deleteIfExists(dir)

  test("Tape.parse rejects dot-dot screenshot labels"):
    assert(Tape.parse("Screenshot ../escape").isLeft)
    assert(Tape.parse("Screenshot ..").isLeft)
    assert(Tape.parse("Screenshot .hidden").isLeft)
    assert(Tape.parse("Screenshot valid-1.shot").isRight)
