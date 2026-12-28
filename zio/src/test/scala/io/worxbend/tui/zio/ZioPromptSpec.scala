package io.worxbend.tui.zio

import io.worxbend.tui.dsl.PromptSession
import io.worxbend.tui.macros.deriveForm
import org.scalatest.funsuite.AnyFunSuite
import zio.{Exit, Runtime, ULayer, Unsafe, ZIO}

import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

final class ZioPromptSpec extends AnyFunSuite:

  private final case class ServiceConfig(name: String, port: Int, tls: Boolean)

  private def runZio[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }

  private def runZioExit[E, A](effect: ZIO[Any, E, A]): Exit[E, A] =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(effect)
    }

  test("ZioPrompt.live provides a PromptSession layer"):
    val layer: ULayer[PromptSession] = ZioPrompt.live
    val session                      = runZio(ZIO.service[PromptSession].provideLayer(layer))
    assert(session.transcript.isEmpty)

  test("ZioPrompt scripted layer supports text, password, confirm, select, multiSelect, number, and path"):
    val lines   = scala.collection.mutable.ArrayBuffer.empty[String]
    val answers = Seq(
      "glyphora",
      "s3cr3t",
      "y",
      "Pro",
      "api, ui",
      "42",
      "examples/zio-monitor",
    )
    val base    = Paths.get("/workspace")
    val program = for
      name   <- ZioPrompt.text("Name", validate = ZioPrompt.required)
      secret <- ZioPrompt.password("Token")
      ok     <- ZioPrompt.confirm("Proceed?")
      tier   <- ZioPrompt.select("Tier", Seq("Free", "Pro", "Team"))
      mods   <- ZioPrompt.multiSelect("Modules", Seq("core", "api", "ui"), min = 1)
      count  <- ZioPrompt.number("Count", min = 1, max = 100)
      chosen <- ZioPrompt.path("Dir", base = base)
    yield (name, secret, ok, tier, mods, count, chosen)

    val (name, secret, ok, tier, mods, count, chosen) =
      runZio(program.provideLayer(ZioPrompt.scripted(answers, lines += _)))

    assert(name.contains("glyphora"))
    assert(secret.contains("s3cr3t"))
    assert(ok.contains(true))
    assert(tier.contains("Pro"))
    assert(mods.contains(Seq("api", "ui")))
    assert(count.contains(42L))
    assert(chosen.contains(base.resolve("examples/zio-monitor").normalize))
    assert(lines.exists(_.contains("********"))) // password is masked in summary

  test("ZioPrompt.form derives case class at compile time via Mirror.ProductOf"):
    val program = ZioPrompt.form[ServiceConfig]
    val result  = runZio(program.provideLayer(ZioPrompt.scripted(Seq("monitor", "8080", "y"), _ => ())))
    assert(result.contains(ServiceConfig("monitor", 8080, true)))

  test("ZioPrompt.formOf enforces validators"):
    val spec      = deriveForm[ServiceConfig]
    val validator = spec.field(_.port).validate(p => p >= 1 && p <= 65535, "port out of range")
    val okResult  = runZio(
      ZioPrompt.formOf(spec, validator).provideLayer(ZioPrompt.scripted(Seq("svc", "443", "n"), _ => ()))
    )
    val failExit  = runZioExit(
      ZioPrompt.formOf(spec, validator).provideLayer(ZioPrompt.scripted(Seq("svc", "0", "n"), _ => ()))
    )
    assert(okResult.contains(ServiceConfig("svc", 443, false)))
    assert(failExit.isFailure)

  test("ZioPrompt.task and loader execute work under scripted session"):
    val program = for
      built   <- ZioPrompt.task("build") { log =>
        log("compiling")
        "ok"
      }
      doubled <- ZioPrompt.loader("map", Seq(1, 2, 3))(_ * 2)
    yield (built, doubled)

    val (built, doubled) = runZio(program.provideLayer(ZioPrompt.scripted(Seq.empty, _ => ())))
    assert(built.contains("ok"))
    assert(doubled.contains(Seq(2, 4, 6)))

  test("ZioPrompt propagates scripted errors and invalid arguments through the ZIO error channel"):
    val missingExit = runZioExit(
      ZioPrompt.text("Missing").provideLayer(ZioPrompt.scripted(Seq.empty, _ => ()))
    )
    val emptySelect = runZioExit(
      ZioPrompt.select("Empty", Seq.empty[String]).provideLayer(ZioPrompt.scripted(Seq.empty, _ => ()))
    )
    assert(missingExit.isFailure)
    assert(emptySelect.isFailure)

  test("ZioPrompt interrupts blocking task cleanly on fiber interruption"):
    val started     = CountDownLatch(1)
    val interrupted = AtomicBoolean(false)
    val exit        = runZio {
      ZioPrompt
        .task("blocking") { _ =>
          started.countDown()
          try Thread.sleep(10_000L)
          catch case _: InterruptedException => interrupted.set(true)
        }
        .provideLayer(ZioPrompt.scripted(Seq.empty, _ => ()))
        .fork
        .flatMap { fiber =>
          ZIO.attemptBlocking(assert(started.await(3, TimeUnit.SECONDS))) *>
            fiber.interrupt
        }
    }
    assert(exit.isInterrupted)
    assert(interrupted.get())

  test("ZioPrompt rapid cancellation does not leak interrupt status to blocking pool threads"):
    val leaked = AtomicBoolean(false)
    val layer  = ZioPrompt.scripted(Seq.empty, _ => ())
    val round  = ZioPrompt
      .task("fast")(_ => ())
      .provideLayer(layer)
      .fork
      .flatMap { fiber =>
        fiber.interrupt.unit *>
          ZIO.attemptBlocking {
            if Thread.currentThread().isInterrupted then leaked.set(true)
          }
      }
    runZio(ZIO.foreachDiscard(1 to 500)(_ => round))
    assert(!leaked.get())
