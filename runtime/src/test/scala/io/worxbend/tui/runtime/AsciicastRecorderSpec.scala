package io.worxbend.tui.runtime

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.scalatest.funsuite.AnyFunSuite

import java.io.StringWriter

/** The asciicast v2 writer on its own, fed frames by hand with a hand-turned clock: a header, then one output event per
  * frame that changed something, timestamps counted from the first frame.
  */
final class AsciicastRecorderSpec extends AnyFunSuite:

  private val Event = """^\[(\d+\.\d{6}),"o","(.*)"\]$""".r

  private def frame(count: Long, text: String): CompletedFrame =
    val area   = Rect(0, 0, 6, 2)
    val buffer = Buffer(area)
    buffer.setString(0, 0, text, Style.Default)
    CompletedFrame(buffer, area, count)

  test("jsonString escapes quotes, backslashes and control characters, and passes the rest through"):
    val text = "a\"b\\c\n\r\t\u001b\u0001\u001f é世"
    assert(AsciicastRecorder.jsonString(text) == "\"a\\\"b\\\\c\\n\\r\\t\\u001b\\u0001\\u001f é世\"")

  test("three changing frames give a v2 header and three events with non-decreasing timestamps"):
    val out      = StringWriter()
    var now      = 1_000_000_000L
    val recorder = AsciicastRecorder(out, () => now, () => 1_700_000_000L)
    recorder(frame(0, "one"))
    now += 500_000_000L
    recorder(frame(1, "two"))
    now += 250_000_000L
    recorder(frame(2, "three"))
    recorder.close()
    val lines    = out.toString.split("\n").toSeq
    assert(lines.length == 4)
    assert(lines.head.startsWith("""{"version":2,"width":6,"height":2,"timestamp":1700000000"""))
    val events   = lines.tail.map { case Event(time, data) => (time.toDouble, data) }
    assert(events.map(_._1) == Seq(0.0, 0.5, 0.75))
    assert(events.head._2.startsWith("\\u001b[H\\u001b[2J\\u001b[?25l"), "the first frame clears and hides the cursor")
    assert(events.head._2.contains("one"))
    assert(events(1)._2.contains("two") && !events(1)._2.contains("\\u001b[2J"), "later frames are diffs")
    assert(!out.toString.contains("\u001b"), "control characters are JSON-escaped, never written raw")

  test("a frame that changes nothing writes no event, and nothing is written after close"):
    val out      = StringWriter()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    recorder(frame(0, "same"))
    recorder(frame(1, "same"))
    recorder.close()
    recorder(frame(2, "after"))
    assert(out.toString.split("\n").length == 2)

  test("a resize restarts from a full repaint under a new size, and the data escapes quotes and backslashes"):
    val out      = StringWriter()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    recorder(frame(0, "a\"b\\c"))
    val wider    = Buffer(Rect(0, 0, 8, 2))
    wider.setString(0, 0, "resized", Style.Default)
    recorder(CompletedFrame(wider, wider.area, 1))
    recorder.close()
    val lines    = out.toString.split("\n").toSeq
    assert(lines(1).contains("""a\"b\\c"""))
    assert(lines(2) == """[0.000000,"r","8x2"]""")
    assert(lines(3).contains("\\u001b[2J"), "resize precedes the full repaint")

  test("an inline-viewport strip is recorded on a screen tall enough for the rows its frames address"):
    val out      = StringWriter()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    val strip    = Rect(0, 21, 10, 3)
    recorder(CompletedFrame(Buffer(strip), strip, 0))
    recorder.close()
    assert(out.toString.startsWith("""{"version":2,"width":10,"height":24,"""))

  test("a terminal-height change under an inline viewport is recorded as a resize"):
    val out      = StringWriter()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    val before   = Rect(0, 21, 10, 3)
    val after    = Rect(0, 37, 10, 3)
    recorder(CompletedFrame(Buffer(before), before, 0))
    recorder(CompletedFrame(Buffer(after), after, 1))
    recorder.close()
    assert(out.toString.split("\n").toSeq.contains("""[0.000000,"r","10x40"]"""))

  /** A writer that records which thread wrote to it and can be made to fail. */
  private final class ThreadNoting(failing: Boolean = false) extends java.io.Writer:
    val text                                                      = StringBuilder()
    @volatile var writers: Set[String]                            = Set.empty
    @volatile var closedCleanly                                   = false
    def write(chars: Array[Char], offset: Int, length: Int): Unit =
      writers += Thread.currentThread().getName
      if failing then throw java.io.IOException("disk full")
      text.synchronized { val _ = text.appendAll(chars, offset, length) }
    def flush(): Unit                                             = ()
    def close(): Unit                                             = closedCleanly = true

  test("frames are encoded and written on a background writer thread, never the caller's"):
    val out      = ThreadNoting()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    recorder(frame(0, "one"))
    recorder(frame(1, "two"))
    recorder.close()
    assert(out.closedCleanly)
    assert(out.writers.nonEmpty && !out.writers.contains(Thread.currentThread().getName))
    assert(out.text.toString.split("\n").length == 3, "close waits until every queued frame is written")

  test("flush returns once every frame handed in so far is in the writer"):
    val out      = ThreadNoting()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    (0 until 50).foreach(i => recorder(frame(i.toLong, s"f$i")))
    recorder.flush()
    assert(out.text.toString.split("\n").length == 51)
    recorder.close()

  test("a write failure on the writer thread surfaces on the caller at the next frame or at close"):
    val out      = ThreadNoting(failing = true)
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    recorder(frame(0, "one"))
    val failure  = intercept[java.io.IOException](recorder.close())
    assert(failure.getMessage == "disk full")

  test("i3-29 flush returns rather than hanging once a fatal error has ended the writer thread"):
    val out      = new java.io.Writer:
      def write(chars: Array[Char], offset: Int, length: Int): Unit = throw StackOverflowError("deep frame")
      def flush(): Unit                                             = ()
      def close(): Unit                                             = ()
    val recorder = AsciicastRecorder(out, () => 0L, () => 0L)
    recorder(frame(0, "one"))
    // a plain thread, not a Future: `Try` and `Future` both let a fatal error escape without completing
    val outcome  = java.util.concurrent.atomic.AtomicReference(Option.empty[Throwable])
    val flusher  = Thread { () =>
      try recorder.flush()
      catch
        case error: Throwable => outcome.set(Some(error)) // the error under test is fatal, so NonFatal would miss it
    }
    flusher.setDaemon(true)
    flusher.start()
    flusher.join(2000)
    assert(!flusher.isAlive, "flush must not hang once the writer thread is gone")
    assert(outcome.get.collect { case error: StackOverflowError => error.getMessage } == Some("deep frame"))
