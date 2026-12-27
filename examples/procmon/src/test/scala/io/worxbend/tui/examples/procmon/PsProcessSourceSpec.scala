package io.worxbend.tui.examples.procmon

import org.scalatest.funsuite.AnyFunSuite

final class PsProcessSourceSpec extends AnyFunSuite:
  test("real ps output parses this JVM's PID, user and numeric columns"):
    val source = PsProcessSource()
    assert(source.name == "ps")
    val rows   = source.sample()
    assert(rows.nonEmpty)
    val self   = rows.find(_.pid.toLong == ProcessHandle.current().pid()).get
    assert(self.user.nonEmpty)
    assert(self.command.nonEmpty)
    assert(self.cpuPercent >= 0.0)
    assert(self.memPercent >= 0.0)

  test("ps runs under the C locale, so pcpu and pmem print with a decimal point the parser accepts"):
    assert(PsProcessSource.command.environment().get("LC_ALL") == "C")

  test("a comma-decimal row, as ps prints under a de_DE locale, is rejected"):
    val process = ProcessBuilder("sh", "-c", "printf '%s\\n' ' 1842 alice 28,4 1,9 firefox'").start()
    assert(PsProcessSource.read(process, 2L, java.util.concurrent.TimeUnit.SECONDS).isEmpty)

  test("process output keeps spaced commands and rejects malformed numeric rows"):
    val process = ProcessBuilder(
      "sh",
      "-c",
      "printf '%s\\n' ' 1842 alice 128.4 1.9 command with spaces' 'bad root 2 3 x' '1 root nope 3 x' '2 root 2 nope x' 'short row'",
    ).start()
    assert(
      PsProcessSource.read(process, 2L, java.util.concurrent.TimeUnit.SECONDS) ==
        Vector(ProcessInfo(1842, "alice", 128.4, 1.9, "command with spaces"))
    )

  test("a process that exits non-zero is a failed sample, not the rows it printed first"):
    val process = ProcessBuilder("sh", "-c", "printf '%s\\n' ' 1842 alice 28.4 1.9 firefox'; exit 3").start()
    val failure = intercept[java.io.IOException] {
      PsProcessSource.read(process, 2L, java.util.concurrent.TimeUnit.SECONDS)
    }
    assert(failure.getMessage.contains("status 3"))

  test("a process that closes stdout but remains alive is forcibly stopped at the timeout"):
    val process = ProcessBuilder("sh", "-c", "exec 1>&-; read answer").start()
    try
      val _ = intercept[java.io.IOException] {
        PsProcessSource.read(process, 0L, java.util.concurrent.TimeUnit.NANOSECONDS)
      }
      assert(process.waitFor(5L, java.util.concurrent.TimeUnit.SECONDS))
      assert(!process.isAlive)
    finally { val _ = process.destroyForcibly() }

  test("a process that keeps stdout open without writing is killed at the timeout, so the read returns"):
    val process = ProcessBuilder("sh", "-c", "exec sleep 30").start()
    try
      val read    = java.util.concurrent.CompletableFuture.supplyAsync { () =>
        PsProcessSource.read(process, 200L, java.util.concurrent.TimeUnit.MILLISECONDS)
      }
      val failure = intercept[java.util.concurrent.ExecutionException] {
        read.get(10L, java.util.concurrent.TimeUnit.SECONDS)
      }
      failure.getCause match
        case _: java.io.IOException => succeed
        case other                  => fail(s"expected an IOException, got $other")
      assert(!process.isAlive)
    finally { val _ = process.destroyForcibly() }

  test("command strips ps formatting env vars and read rejects oversized stdout or non-finite values"):
    val env = PsProcessSource.command.environment()
    assert(!env.containsKey("PS_PERSONALITY"))
    assert(!env.containsKey("PS_FORMAT"))
    assert(!env.containsKey("COLUMNS"))

    val nonFinite =
      ProcessBuilder("printf", "1 root NaN 1.0 a\n2 root 1.0 Infinity b\n-5 root 1.0 1.0 c\n3 root 1.0 2.0 ok\n")
        .start()
    val parsed    = PsProcessSource.read(nonFinite, 2L, java.util.concurrent.TimeUnit.SECONDS)
    assert(parsed == Seq(ProcessInfo(3, "root", 1.0, 2.0, "ok")))

    val oversized = ProcessBuilder("head", "-c", (PsProcessSource.MaxOutputBytes + 1024).toString, "/dev/zero").start()
    try
      val _ = intercept[java.io.IOException] {
        PsProcessSource.read(oversized, 5L, java.util.concurrent.TimeUnit.SECONDS)
      }
    finally { val _ = oversized.destroyForcibly() }
