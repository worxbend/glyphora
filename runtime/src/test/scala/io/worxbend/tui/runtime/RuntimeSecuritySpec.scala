package io.worxbend.tui.runtime

import org.scalatest.funsuite.AnyFunSuite

import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Security hardening regressions for `tui-runtime`: bounded stdio print-above queue and persisted file-size caps. */
final class RuntimeSecuritySpec extends AnyFunSuite:

  test("PrintAboveBatch spills excess lines to fallback instead of growing unbounded"):
    val printed = scala.collection.mutable.ArrayBuffer.empty[String]
    val spilled = scala.collection.mutable.ArrayBuffer.empty[String]
    val loop    = RenderThread.register(Thread.currentThread(), () => ())
    try
      val batch    = PrintAboveBatch(loop, lines => printed ++= lines, (line, _) => spilled += line)
      val overflow = 50
      (0 until PrintAboveBatch.MaxPendingLines + overflow).foreach(i => batch.offer(s"line-$i"))
      assert(spilled.size == overflow)
      val _        = loop.drain()
      assert(printed.size == PrintAboveBatch.MaxPendingLines)
    finally RenderThread.unregister()

  test("Persisted.signal falls back to initial on oversized files instead of exhausting heap"):
    val dir  = Files.createTempDirectory("glyphora-persisted-cap")
    val file = dir.resolve("huge.txt")
    try
      Files.write(file, new Array[Byte](Persisted.MaxFileBytes + 1))
      val signal = Persisted.signal(file, "default")(identity, Right(_))
      assert(signal.peek == "default")
    finally
      val _ = Files.deleteIfExists(file)
      val _ = Files.deleteIfExists(dir)

  test("AsciicastRecorder.toFile creates owner-only files and refuses symbolic links"):
    val dir     = Files.createTempDirectory("glyphora-cast-sec")
    val target  = dir.resolve("session.cast")
    val outside = dir.resolve("outside.txt")
    val link    = dir.resolve("link.cast")
    try
      val recorder = AsciicastRecorder.toFile(target)
      recorder.close()
      val perms    = PosixFilePermissions.toString(Files.getPosixFilePermissions(target))
      assert(perms == "rw-------")

      Files.writeString(outside, "untouched")
      Files.createSymbolicLink(link, outside)
      assertThrows[IOException](AsciicastRecorder.toFile(link))
      assert(Files.readString(outside) == "untouched")
    finally
      val _ = Files.deleteIfExists(link)
      val _ = Files.deleteIfExists(outside)
      val _ = Files.deleteIfExists(target)
      val _ = Files.deleteIfExists(dir)
