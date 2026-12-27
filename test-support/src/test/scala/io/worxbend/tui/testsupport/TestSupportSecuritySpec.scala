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

  test("GoldenFrames, StyledGoldens, and Tape refuse symlink escapes"):
    val root    = Files.createTempDirectory("glyphora-symlink-sec")
    val outDir  = root.resolve("out")
    val outside = root.resolve("outside.txt")
    val buffer  = Buffer(Rect(0, 0, 2, 1))
    try
      Files.createDirectories(outDir)
      Files.writeString(outside, "untouched")

      val goldenDir = outDir.resolve("golden")
      Files.createDirectories(goldenDir)
      val fileLink  = goldenDir.resolve("sym.txt")
      Files.createSymbolicLink(fileLink, outside)
      assertThrows[java.io.IOException](GoldenFrames.writeFixture(outDir, "sym", buffer))
      assert(Files.readString(outside) == "untouched")

      val reportLink = outDir.resolve("rep.diff.html")
      Files.createSymbolicLink(reportLink, outside)
      assertThrows[java.io.IOException](StyledGoldens.writeReport(outDir, "rep", buffer, buffer))
      assert(Files.readString(outside) == "untouched")

      val castLink = outDir.resolve("rec.cast")
      Files.createSymbolicLink(castLink, outside)
      assertThrows[java.io.IOException](Tape.run(Tape(Seq.empty), outDir, "rec")(_ => Right(())))
      assert(Files.readString(outside) == "untouched")
    finally
      val _ = Files.deleteIfExists(outDir.resolve("golden").resolve("sym.txt"))
      val _ = Files.deleteIfExists(outDir.resolve("golden"))
      val _ = Files.deleteIfExists(outDir.resolve("rep.expected.svg"))
      val _ = Files.deleteIfExists(outDir.resolve("rep.actual.svg"))
      val _ = Files.deleteIfExists(outDir.resolve("rep.diff.html"))
      val _ = Files.deleteIfExists(outDir.resolve("rec.cast"))
      val _ = Files.deleteIfExists(outDir)
      val _ = Files.deleteIfExists(outside)
      val _ = Files.deleteIfExists(root)

  test("Tape rejects catastrophic Wait regexes and oversized terminal dimensions"):
    assert(Tape.parse("Wait /(?:a?|b?){40}c/").isLeft)
    assert(Tape.parse("Wait /(a+)+$/").isLeft)
    assert(Tape.parse("Wait /(a|aa)+b/").isLeft)
    assert(Tape.parse("Wait /a{1000}/").isLeft)
    assert(Tape.parse("Wait /sa+ved/").isRight)
    assert(Tape.parse("Set Width 20000").isLeft)
    assert(Tape.parse("Set Height 20000").isLeft)
    assert(Tape.parse("Set Width 120\nSet Height 40").isRight)
