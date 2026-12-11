package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Event, Size}
import io.worxbend.tui.terminal.{BackendError, HeadlessBackend}
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.atomic.AtomicReference

import scala.collection.mutable.ArrayBuffer

final class PromptSpec extends AnyFunSuite with PilotFixture:

  /** Runs `ask` on the pilot's app thread against `backend`, keeping what it returned. */
  private def asking[A](backend: HeadlessBackend)(ask: PromptSession ?=> A): (Pilot, AtomicReference[Option[A]]) =
    val result  = AtomicReference(Option.empty[A])
    val session = PromptSession.on(backend)
    val pilot   = startPilot(backend) {
      result.set(Some(ask(using session)))
      Right(())
    }
    (pilot, result)

  test("a scripted text answer comes back, and its summary line is what the scrollback keeps"):
    val echoed          = ArrayBuffer.empty[String]
    given PromptSession = Prompt.answers(Seq("alpha"), echoed += _)
    assert(Prompt.text("Name") == Some("alpha"))
    assert(summon[PromptSession].transcript == Seq("? Name alpha"))
    assert(echoed.toSeq == Seq("? Name alpha"))

  test("a scripted answer the prompt rejects fails loudly instead of hanging"):
    given PromptSession = Prompt.answers(Seq("", "x"), _ => ())
    val error           = intercept[IllegalArgumentException](Prompt.text("Name", validate = Prompt.required))
    assert(error.getMessage.contains("Name"))
    val exhausted       = Prompt.answers(Nil, _ => ())
    assert(intercept[IllegalArgumentException](Prompt.confirm("Go?")(using exhausted)).getMessage.contains("Go?"))

  test("a rejected select answer that reads like a placeholder is echoed as typed, not expanded"):
    given PromptSession = Prompt.answers(Seq("{options}"), _ => ())
    val error           = intercept[IllegalArgumentException](Prompt.select("Pick", Seq("red", "green")))
    assert(error.getMessage.contains("'{options}' is not one of: red, green"), error.getMessage)

  test("scripted select, multiSelect, confirm and number parse their answers the way the controls would"):
    given PromptSession = Prompt.answers(Seq("beta", "1, gamma", "y", "", "42"), _ => ())
    assert(Prompt.select("Pick", Seq("alpha", "beta", "gamma")) == Some("beta"))
    assert(Prompt.multiSelect("Many", Seq("alpha", "beta", "gamma")) == Some(Seq("alpha", "gamma")))
    assert(Prompt.confirm("Sure?") == Some(true))
    assert(Prompt.confirm("Default?", default = true) == Some(true))
    assert(Prompt.number("Count", min = 1, max = 100) == Some(42L))
    assert(
      summon[PromptSession].transcript ==
        Seq("? Pick beta", "? Many alpha, gamma", "? Sure? yes", "? Default? yes", "? Count 42")
    )

  test("in a terminal, typing then Enter answers, and the strip collapses to the summary line"):
    val backend         = HeadlessBackend(Size(30, 6))
    val (pilot, result) = asking(backend)(Prompt.text("Name"))
    pilot.waitForIdle().typeText("alpha").press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("alpha")))
    assert(pilot.screenLines.contains("? Name alpha"))
    assert(backend.keptInlineRows.contains(1))

  test("a failed validation keeps the prompt open with the message under it"):
    val backend         = HeadlessBackend(Size(40, 6))
    val (pilot, result) = asking(backend)(Prompt.text("Name", validate = Prompt.required))
    pilot.waitForIdle().press("enter").waitForIdle()
    assert(pilot.screenText.contains("an answer is required"))
    pilot.typeText("ok").press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("ok")))

  test("select: Down Down Enter answers the third option"):
    val backend         = HeadlessBackend(Size(40, 8))
    val (pilot, result) = asking(backend)(Prompt.select("Tier", Seq("free", "pro", "team")))
    pilot.waitForIdle().press("down", "down", "enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("team")))
    assert(pilot.screenLines.contains("? Tier team"))
    assert(backend.keptInlineRows.contains(1))

  test("select: on a terminal shorter than the page, the cursor row stays on screen"):
    val backend         = HeadlessBackend(Size(40, 5))
    val (pilot, result) = asking(backend)(Prompt.select("Pick", (1 to 7).map(_.toString)))
    pilot.waitForIdle().press("down", "down", "down", "down", "down").waitForIdle()
    val pointer         = Messages.active.promptPointer
    assert(pilot.screenLines.filter(_.contains(pointer)).map(_.trim) == Seq(s"${pointer}6"), pilot.screenLines)
    pilot.press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("6")))

  test("select: past the page, the window scrolls so the cursor is its last row"):
    val backend         = HeadlessBackend(Size(40, 12))
    val (pilot, result) = asking(backend)(Prompt.select("Pick", (1 to 10).map(_.toString)))
    pilot.waitForIdle().press("down", "down", "down", "down", "down", "down", "down", "down").waitForIdle()
    val pointer         = Messages.active.promptPointer
    val shown           = pilot.screenLines.map(_.trim).filter(line => line.nonEmpty && line.forall(_.isDigit))
    assert(shown == (3 to 8).map(_.toString), pilot.screenLines)
    assert(pilot.screenLines.exists(_.startsWith(s"${pointer}9")), pilot.screenLines)
    pilot.press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("9")))

  test("select: Ctrl-C, as a signal or as a key, answers None"):
    val first         = HeadlessBackend(Size(40, 8))
    val (signal, one) = asking(first)(Prompt.select("Tier", Seq("free", "pro", "team")))
    signal.waitForIdle().press("down").interrupt()
    assert(signal.awaitTermination())
    assert(one.get.contains(None))
    assert(signal.screenLines.contains("? Tier (cancelled)"))
    val second        = HeadlessBackend(Size(40, 8))
    val (key, two)    = asking(second)(Prompt.select("Tier", Seq("free", "pro", "team")))
    key.waitForIdle().press("ctrl+c")
    assert(key.awaitTermination())
    assert(two.get.contains(None))

  test("multiSelect asking for more picks than it has options throws at the call"):
    given PromptSession = Prompt.answers(Seq("alpha, beta"), _ => ())
    val error           = intercept[IllegalArgumentException](Prompt.multiSelect("Many", Seq("alpha", "beta"), min = 3))
    assert(error.getMessage.contains("needs at least 3 of 2 options"), error.getMessage)

  test("select with no options throws at the call"):
    given PromptSession = Prompt.answers(Seq(""), _ => ())
    val error           = intercept[IllegalArgumentException](Prompt.select("Pick", Seq.empty[String]))
    assert(error.getMessage.contains("select 'Pick' has no options"), error.getMessage)

  test("number with min above max throws at the call"):
    given PromptSession = Prompt.answers(Seq("7"), _ => ())
    val error           = intercept[IllegalArgumentException](Prompt.number("Count", min = 10, max = 5))
    assert(error.getMessage.contains("min 10 above max 5"), error.getMessage)

  test("multiSelect: Space ticks, Enter answers in list order"):
    val backend         = HeadlessBackend(Size(40, 8))
    val (pilot, result) = asking(backend)(Prompt.multiSelect("Langs", Seq("scala", "rust", "go")))
    pilot.waitForIdle().press("down", "down", "space", "up", "up", "space", "enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Seq("scala", "go"))))

  test("confirm: y answers at once"):
    val backend         = HeadlessBackend(Size(40, 4))
    val (pilot, result) = asking(backend)(Prompt.confirm("Deploy?"))
    pilot.waitForIdle().press("y")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(true)))
    assert(pilot.screenLines.contains("? Deploy? yes"))

  test("plain shape: questions are written, lines are read, and the end of input cancels"):
    val input           = Iterator("", "7", "maybe")
    val written         = StringBuilder()
    given PromptSession = PromptSession.plain(() => input.nextOption(), written ++= _)
    assert(Prompt.number("Count", min = 1, max = 9) == Some(7L))
    assert(written.toString.startsWith("? Count: "))
    assert(written.toString.contains("is not a whole number"))
    assert(Prompt.confirm("Go?") == None)
    assert(summon[PromptSession].transcript == Seq("? Count 7", "? Go? (cancelled)"))

  test("task: the work logs three lines under a spinner, then one summary line is all that is left"):
    val backend         = HeadlessBackend(Size(40, 8))
    val gate            = java.util.concurrent.CountDownLatch(1)
    val (pilot, result) = asking(backend) {
      Prompt.task("Downloading") { log =>
        log("one")
        log("two")
        log("three")
        gate.await()
        42
      }
    }
    pilot.waitUntil("the log to show three lines")(Seq("one", "two", "three").forall(pilot.screenText.contains))
    assert(pilot.screenText.contains("Downloading"))
    gate.countDown()
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(42)))
    assert(pilot.screenLines.filter(_.nonEmpty) == Seq("✓ Downloading"))
    assert(backend.keptInlineRows.contains(1))

  test("task: Ctrl-C cancels without waiting for the work, and a failure is rethrown after its summary"):
    val backend         = HeadlessBackend(Size(40, 8))
    val (pilot, result) = asking(backend)(Prompt.task("Waiting")(_ => Thread.sleep(60_000)))
    pilot.waitForIdle().interrupt()
    assert(pilot.awaitTermination())
    assert(result.get.contains(None))
    assert(pilot.screenLines.contains("✗ Waiting (cancelled)"))
    given PromptSession = Prompt.answers(Nil, _ => ())
    val error           = intercept[IllegalStateException](Prompt.task("Boom")(_ => throw IllegalStateException("no")))
    assert(error.getMessage == "no")
    assert(summon[PromptSession].transcript == Seq("✗ Boom no"))

  test("task: a fatal error out of the work ends the run on its own and is rethrown, not read as a cancel"):
    val backend         = HeadlessBackend(Size(40, 8))
    val (pilot, result) = asking(backend) {
      try Right(Prompt.task("Boom")(_ => throw StackOverflowError("deep")))
      catch case fatal: StackOverflowError => Left(fatal.getMessage)
    }
    assert(pilot.awaitTermination())
    assert(result.get.contains(Left("deep")))

  test("task: Ctrl-C interrupts the work and waits for it to wind down before answering None"):
    val backend         = HeadlessBackend(Size(40, 8))
    val started         = java.util.concurrent.CountDownLatch(1)
    val woundDown       = java.util.concurrent.atomic.AtomicBoolean(false)
    val (pilot, result) = asking(backend) {
      Prompt.task("Cleaning") { _ =>
        started.countDown()
        try Thread.sleep(60_000)
        catch
          case _: InterruptedException =>
            // cleanup that outlives the interrupt: a cancel that did not join would answer before this lands
            val until = System.nanoTime() + 300_000_000L
            while System.nanoTime() < until do Thread.onSpinWait()
            woundDown.set(true)
      }
    }
    started.await()
    pilot.waitForIdle().interrupt()
    assert(pilot.awaitTermination())
    assert(result.get.contains(None))
    assert(woundDown.get, "Prompt.task answered before the interrupted work had finished")

  test("task: work that ignores the interrupt is waited for no longer than the join bound"):
    val backend         = HeadlessBackend(Size(40, 8))
    val started         = java.util.concurrent.CountDownLatch(1)
    val release         = java.util.concurrent.CountDownLatch(1)
    val (pilot, result) = asking(backend) {
      Prompt.task("Stubborn") { _ =>
        started.countDown()
        var done = false
        while !done do
          try done = release.await(10, java.util.concurrent.TimeUnit.SECONDS)
          catch case _: InterruptedException => () // ignores cancellation on purpose
      }
    }
    started.await()
    val cancelledAt     = System.nanoTime()
    pilot.waitForIdle().interrupt()
    assert(pilot.awaitTermination(scala.concurrent.duration.FiniteDuration(15, "s")))
    val waited          = (System.nanoTime() - cancelledAt) / 1_000_000L
    release.countDown()
    assert(result.get.contains(None))
    assert(waited >= PromptTask.CancelJoinBound.toMillis, s"answered after only ${waited}ms")
    assert(waited < PromptTask.CancelJoinBound.toMillis + 5_000L, s"waited ${waited}ms")

  test("loader: the end of input stops the remaining items once the prompt has answered None"):
    val backend         = HeadlessBackend(Size(40, 4))
    val worker          = AtomicReference(Option.empty[Thread])
    val (pilot, result) = asking(backend) {
      Prompt.loader("Endless", 1 to 10_000) { n =>
        worker.set(Some(Thread.currentThread()))
        Thread.sleep(20)
        n
      }
    }
    pilot.waitUntil("the first item to start")(worker.get.isDefined)
    backend.postEvent(Event.EndOfInput)
    assert(pilot.awaitTermination())
    assert(result.get.contains(None))
    worker.get.foreach(_.join(5_000L))
    assert(!worker.get.exists(_.isAlive), "the loader kept running items after answering None")

  test("task: work that does not catch the interrupt winds down without an uncaught-exception trace"):
    val backend         = HeadlessBackend(Size(40, 8))
    val worker          = AtomicReference(Option.empty[Thread])
    val uncaught        = AtomicReference(Option.empty[Throwable])
    val (pilot, result) = asking(backend) {
      Prompt.task("Sleeping") { _ =>
        Thread.currentThread().setUncaughtExceptionHandler((_, error) => uncaught.set(Some(error)))
        worker.set(Some(Thread.currentThread()))
        Thread.sleep(60_000)
      }
    }
    pilot.waitUntil("the work to start")(worker.get.isDefined)
    backend.postEvent(Event.EndOfInput)
    assert(pilot.awaitTermination())
    worker.get.foreach(_.join(5_000L))
    assert(result.get.contains(None))
    assert(uncaught.get.isEmpty, s"the worker died with ${uncaught.get}")

  test("task: a backend failure after Ctrl-C answers None instead of rethrowing the interrupt"):
    val backend         = HeadlessBackend(Size(40, 8))
    backend.failNext(HeadlessBackend.Op.Close, BackendError.Io(java.io.IOException("the tty went away")))
    val started         = java.util.concurrent.CountDownLatch(1)
    val (pilot, result) = asking(backend) {
      scala.util.Try(Prompt.task("Waiting") { _ =>
        started.countDown()
        Thread.sleep(60_000)
      })
    }
    started.await()
    pilot.waitForIdle().interrupt()
    assert(pilot.awaitTermination())
    assert(result.get.contains(scala.util.Success(None)))

  test("loader drives a progress row through every item and answers the results in order"):
    val backend         = HeadlessBackend(Size(40, 4))
    val (pilot, result) = asking(backend)(Prompt.loader("Squares", 1 to 5)(n => n * n))
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Seq(1, 4, 9, 16, 25))))
    assert(pilot.screenLines.contains("✓ Squares 5/5"))
    given PromptSession = Prompt.answers(Nil, _ => ())
    assert(Prompt.loader("Again", Seq("a", "b"))(_.toUpperCase) == Some(Seq("A", "B")))

  test("plain shape with echoInput writes each answer back, so piped answers read as question-answer pairs"):
    val input           = Iterator("alpha", "secret")
    val written         = StringBuilder()
    given PromptSession = PromptSession.plain(() => input.nextOption(), written ++= _, echoInput = true)
    assert(Prompt.text("Name") == Some("alpha"))
    assert(Prompt.password("Token") == Some("secret"))
    assert(written.toString == "? Name: alpha\n? Token: \n")

  /** A terminal session over `backend` whose plain fallback reads `input` and appends to `written`. */
  private def failingTerminal(
      backend: HeadlessBackend,
      input: Iterator[String],
      written: StringBuilder,
  ): PromptSession =
    backend.failNext(HeadlessBackend.Op.ReserveInlineRows, BackendError.Io(java.io.IOException("the tty went away")))
    PromptSession.terminalOver(
      () => Right(backend),
      PromptSession.Mode.Plain(() => input.nextOption(), written ++= _, echoInput = false),
      Theme.Dark,
    )

  test("a terminal that fails under a prompt answers it in the plain shape instead of throwing"):
    val written         = StringBuilder()
    given PromptSession = failingTerminal(HeadlessBackend(Size(30, 6)), Iterator("alpha"), written)
    assert(Prompt.text("Name") == Some("alpha"))
    assert(written.toString.startsWith("? Name: "))
    assert(summon[PromptSession].transcript == Seq("? Name alpha"))

  test("a terminal that fails under a task runs the work once and reports it in the plain shape"):
    val written         = StringBuilder()
    val runs            = java.util.concurrent.atomic.AtomicInteger(0)
    given PromptSession = failingTerminal(HeadlessBackend(Size(30, 6)), Iterator.empty, written)
    assert(Prompt.task("Fetch")(_ => runs.incrementAndGet()) == Some(1))
    assert(runs.get == 1)
    assert(written.toString.contains("✓ Fetch"))
    assert(summon[PromptSession].transcript == Seq("✓ Fetch"))
