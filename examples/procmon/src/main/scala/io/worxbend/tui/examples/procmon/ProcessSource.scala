package io.worxbend.tui.examples.procmon

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.util.{Random, Try, Using}

/** One row of the process table, in the units the screen shows them in.
  *
  * `cpuPercent` and `memPercent` are percentages of one CPU and of total RAM respectively, so on a multi-core machine
  * the CPU column can legitimately exceed 100.
  */
final case class ProcessInfo(pid: Int, user: String, cpuPercent: Double, memPercent: Double, command: String)

/** Where procmon's rows come from.
  *
  * Everything the app cannot control lives behind this one method, so the whole UI can be driven from a deterministic
  * fake — the same shape `examples/weather` uses for its HTTP client. `sample()` is allowed to block; the app never
  * calls it on the render thread.
  */
trait ProcessSource:

  /** Shown in the header, so a reader can tell live data from the fallback at a glance. */
  def name: String

  /** The current process list; throws rather than returning an empty or partial list when it cannot be read. */
  def sample(): Seq[ProcessInfo]

object ProcessSource:

  /** Live data if this machine can provide it, synthetic data otherwise.
    *
    * The probe is a real sample rather than a `File("/proc").exists()` style guess: `ps` can be present and still fail
    * (a stripped container image, a sandbox that forbids `fork`), and finding that out at startup is much kinder than
    * finding it out once a second for the lifetime of the app.
    */
  def detect(): ProcessSource =
    val live = PsProcessSource()
    if Try(live.sample()).toOption.exists(_.sizeIs > 1) then live else SyntheticProcessSource()

/** Live process data, read by shelling out to `ps` once per refresh.
  *
  * Why `ps` and not `/proc` directly: `/proc` is Linux-only, and building these five fields from it means reading
  * `/proc/<pid>/stat` for jiffy counters, `/proc/<pid>/statm` for resident pages, `/proc/meminfo` for the total to
  * divide by, and the file owner for the user name — roughly eighty lines of kernel-format parsing that teach nothing
  * about the toolkit. `ps` computes all of it, and the same command works on macOS, so more readers see live rows
  * instead of the fallback.
  *
  * The cost, stated plainly: `ps` reports `%cpu` as an average over each process's whole lifetime, not as a delta since
  * the last sample the way `top` does, so the numbers drift rather than jump. A real monitor would read
  * `/proc/<pid>/stat` twice and divide.
  */
final class PsProcessSource extends ProcessSource:

  def name: String = "ps"

  def sample(): Seq[ProcessInfo] =
    PsProcessSource.read(PsProcessSource.command.start(), 2L, TimeUnit.SECONDS)

object PsProcessSource:

  /** Upper bound on buffered `ps` stdout (4 MiB) so runaway output cannot exhaust heap. */
  private[procmon] val MaxOutputBytes: Int = 4 * 1024 * 1024

  private val StrippedEnvVars: Seq[String] = Seq("PS_PERSONALITY", "PS_FORMAT", "COLUMNS", "CMD_ENV", "UNIX95")

  /** The trailing `=` on each field suppresses its header, so every line of output is a row. stderr goes to the bin:
    * nothing here would read it, and an undrained pipe is a place a sample can hang for ever. `LC_ALL=C` because `ps`
    * prints `%cpu`/`%mem` in the user's numeric locale — `28,4` under de_DE — which `parse` rejects, and a sample with
    * no rows makes [[ProcessSource.detect]] fall back to synthetic data with no word of why.
    */
  private[procmon] def command: ProcessBuilder =
    val psBinary = Seq("/usr/bin/ps", "/bin/ps").find(p => Files.isExecutable(Path.of(p))).getOrElse("/usr/bin/ps")
    val builder  =
      ProcessBuilder(psBinary, "-eo", "pid=,user=,pcpu=,pmem=,comm=").redirectError(ProcessBuilder.Redirect.DISCARD)
    val env      = builder.environment()
    StrippedEnvVars.foreach(env.remove)
    val _        = env.put("LC_ALL", "C")
    builder

  private[procmon] def read(process: Process, timeout: Long, unit: TimeUnit): Seq[ProcessInfo] =
    // Armed before the read: a `ps` that stalls with stdout open would otherwise block the read for ever and the
    // `waitFor` below would never run. Killing the process closes the pipe, which ends the read. The timer is
    // cancelled when the process exits first. The kill also closes the stream under a read in flight, so an
    // `IOException` after the watchdog fired is the timeout, not an I/O failure; any other one propagates.
    val killed  = AtomicBoolean(false)
    val _       = process
      .onExit()
      .orTimeout(timeout, unit)
      .whenComplete { (_, failure) =>
        Option(failure).foreach { _ =>
          killed.set(true)
          val _ = process.destroyForcibly()
        }
      }
    val bytes   =
      try
        Using.resource(process.getInputStream) { stream =>
          val raw = stream.readNBytes(MaxOutputBytes + 1)
          if raw.length > MaxOutputBytes then
            val _ = process.destroyForcibly()
            throw IOException(s"ps output exceeded $MaxOutputBytes bytes")
          raw
        }
      catch
        case _: IOException if killed.get       => Array.emptyByteArray
        case scala.util.control.NonFatal(error) =>
          val _ = process.destroyForcibly()
          throw error
    // A timed-out or failed `ps` is a failed sample, not an empty or partial table: throwing lets `Async.runCatching`
    // report it, where returning the rows read so far would blank the screen and call it "0 processes".
    if !process.waitFor(timeout, unit) || killed.get then
      val _ = process.destroyForcibly()
      throw IOException(s"ps did not finish within $timeout ${unit.toString.toLowerCase(Locale.ROOT)}")
    val status  = process.exitValue()
    if status != 0 then throw IOException(s"ps exited with status $status")
    val decoder = StandardCharsets.UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE)
      .onUnmappableCharacter(CodingErrorAction.REPLACE)
    val text    = decoder.decode(ByteBuffer.wrap(bytes)).toString
    text.linesIterator.flatMap(parse).toVector

  /** `"  1842 worxbend   28.4  1.9 firefox"` — the limit of 5 keeps a command containing spaces in one piece. */
  private def parse(line: String): Option[ProcessInfo] =
    line.trim.split("\\s+", 5) match
      case Array(pid, user, cpu, mem, command) =>
        for
          parsedPid <- pid.toIntOption.filter(_ >= 0)
          parsedCpu <- cpu.toDoubleOption.filter(_.isFinite)
          parsedMem <- mem.toDoubleOption.filter(_.isFinite)
        yield ProcessInfo(parsedPid, user, parsedCpu, parsedMem, command)
      case _                                   => None

/** A stand-in process list: plausible rows whose CPU and memory drift slowly, with no machine underneath.
  *
  * Two different kinds of determinism, and the split matters. The *shape* of the table — how many rows, which pids,
  * users and commands, and how busy each process is on average — comes from a seeded [[Random]], so two runs with the
  * same seed produce the same table. The *movement* is a pure function of the sample number, not of the RNG, so a test
  * can take three samples and know exactly what it is comparing. Values wander far enough to reorder a CPU-sorted table
  * between refreshes, which is the situation the app exists to survive.
  */
final class SyntheticProcessSource(seed: Long = 20260807L, processCount: Int = 48) extends ProcessSource:

  def name: String = "synthetic"

  // `sample()` runs on an Async worker thread, so the counter must not be a plain `var`
  private val samplesTaken = AtomicLong(0L)

  private val processes: Vector[SyntheticProcessSource.Template] =
    val random = Random(seed)
    Vector.tabulate(processCount) { index =>
      SyntheticProcessSource.Template(
        // strictly increasing across the vector, so every row has a distinct pid to pin a selection to
        pid = 100 + index * 7 + random.nextInt(6),
        user = SyntheticProcessSource.Users(random.nextInt(SyntheticProcessSource.Users.size)),
        command = SyntheticProcessSource.Commands(index % SyntheticProcessSource.Commands.size),
        // A handful of named busy processes over a steep long tail, which is what a real machine looks like: one
        // browser eating a third of a core and three hundred things at 0.0. The magnitudes matter as well as the
        // shape — the header sums this column, so a tail with a fat mean would report a permanently pegged 600%.
        baseCpu = SyntheticProcessSource.BusyProcesses.getOrElse(index, math.pow(random.nextDouble(), 4) * 1.5),
        baseMem = 0.4 + math.pow(random.nextDouble(), 3) * 4.0,
        phase = random.nextDouble() * math.Pi * 2,
      )
    }

  def sample(): Seq[ProcessInfo] =
    val step = samplesTaken.incrementAndGet()
    processes.map { template =>
      ProcessInfo(
        pid = template.pid,
        user = template.user,
        cpuPercent = SyntheticProcessSource.drift(template.baseCpu, template.phase, step),
        memPercent = SyntheticProcessSource.drift(template.baseMem, template.phase * 0.5, step),
        command = template.command,
      )
    }

object SyntheticProcessSource:

  private final case class Template(
      pid: Int,
      user: String,
      command: String,
      baseCpu: Double,
      baseMem: Double,
      phase: Double,
  )

  private val Users = Vector("root", "worxbend", "postgres", "www-data", "systemd")

  /** Row index to base CPU percentage. Index 7 is `chrome` and indices 22 and 38 are `java`, which is exactly the shape
    * of a working laptop.
    */
  private val BusyProcesses = Map(7 -> 34.0, 22 -> 12.5, 38 -> 5.5)

  private val Commands = Vector(
    "systemd",
    "kthreadd",
    "sshd",
    "postgres",
    "nginx",
    "node",
    "java",
    "chrome",
    "zsh",
    "dockerd",
    "containerd",
    "Xorg",
    "pipewire",
    "code",
    "rustc",
    "mill",
  )

  /** A sine wobble around `base`, plus a small absolute term so idle processes still move a little. */
  private def drift(base: Double, phase: Double, step: Long): Double =
    val swing = math.sin(step * 0.35 + phase)
    math.max(0.0, base * (1.0 + 0.3 * swing) + 0.15 * swing)
