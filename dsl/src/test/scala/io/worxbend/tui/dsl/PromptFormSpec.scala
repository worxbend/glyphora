package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.macros.{FormFieldType, deriveForm}
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

final class PromptFormSpec extends AnyFunSuite with PilotFixture:

  private final case class Config(name: String, port: Int, tls: Boolean)
  private final case class Secured(tls: Boolean, name: String)
  private final case class Empty()
  private final case class Adult(name: String, age: Int):
    require(age >= 0, "age must not be negative")

  test("Prompt.form walks a three-field case class one field per step"):
    val backend = HeadlessBackend(Size(40, 8))
    val result  = AtomicReference(Option.empty[Option[Config]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.form[Config](using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle()
    assert(pilot.screenText.contains("? name"))
    pilot.typeText("api").press("enter").waitForIdle()
    assert(pilot.screenLines.contains("? name api"))
    assert(pilot.screenText.contains("? port"))
    pilot.typeText("8080").press("enter").waitForIdle()
    assert(pilot.screenText.contains("? tls"))
    pilot.press("y")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Config("api", 8080, tls = true))))
    assert(pilot.screenLines.filter(_.startsWith("? ")) == Seq("? name api", "? port 8080", "? tls yes"))
    assert(backend.keptInlineRows.contains(3))

  test("Shift+Tab returns to the previous field with its value kept"):
    val backend = HeadlessBackend(Size(40, 8))
    val result  = AtomicReference(Option.empty[Option[Config]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.form[Config](using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle().typeText("api").press("enter").waitForIdle().typeText("80").press("enter").waitForIdle()
    assert(pilot.screenText.contains("? tls"))
    pilot.press("shift+tab").waitForIdle()
    assert(!pilot.screenText.contains("? tls"), "the port is being asked again")
    assert(pilot.screenText.contains("? port 80"), "the field still holds the answer it was given")
    pilot.press("shift+tab").waitForIdle()
    assert(!pilot.screenText.contains("? port"))
    assert(pilot.screenText.contains("? name api"))
    pilot.press("enter").waitForIdle().typeText("81").press("enter").waitForIdle().press("n")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Config("api", 8081, tls = false))))

  test("Enter on a confirm field reached by Shift+Tab keeps the answer it was given"):
    val backend = HeadlessBackend(Size(40, 8))
    val result  = AtomicReference(Option.empty[Option[Secured]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.form[Secured](using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle().press("y").waitForIdle()
    assert(pilot.screenText.contains("? name"))
    pilot.press("shift+tab").waitForIdle().press("enter").waitForIdle().typeText("api").press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Secured(tls = true, "api"))))

  test("a zero-field form answers at once on a terminal session"):
    val backend = HeadlessBackend(Size(40, 8))
    assert(Prompt.form[Empty](using PromptSession.on(backend)).contains(Empty()))

  test("a zero-field form answers at once on a plain session"):
    val session = PromptSession.plain(() => None, _ => ())
    assert(Prompt.form[Empty](using session).contains(Empty()))

  test("a zero-field form answers at once on a scripted session"):
    assert(Prompt.form[Empty](using Prompt.answers(Seq.empty, _ => ())).contains(Empty()))

  /** Ctrl-U used to be the form's "back" key, which took the kill-to-line-start chord away from every text field in a
    * form. It is the field's again.
    */
  test("Ctrl-U in a form's text field kills to the start of the line and stays on the field"):
    val backend = HeadlessBackend(Size(40, 8))
    val result  = AtomicReference(Option.empty[Option[Config]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.form[Config](using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle().typeText("api").press("enter").waitForIdle().typeText("12").press("ctrl+u").waitForIdle()
    assert(pilot.screenText.contains("? port"), "Ctrl-U must not step back to the name")
    pilot.typeText("443").press("enter").waitForIdle().press("y")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(Config("api", 443, tls = true))))

  test("a field whose parser rejects the text keeps the form on that field"):
    val backend = HeadlessBackend(Size(40, 8))
    val pilot   = startPilot(backend) {
      val _ = Prompt.form[Config](using PromptSession.on(backend))
      Right(())
    }
    pilot.waitForIdle().typeText("api").press("enter").waitForIdle().typeText("eighty").press("enter").waitForIdle()
    assert(pilot.screenText.contains("? port"))
    assert(!pilot.screenText.contains("? tls"))
    pilot.interrupt()
    assert(pilot.awaitTermination())

  test("a value the case class's constructor rejects sends the form back to the first field with the message"):
    val backend = HeadlessBackend(Size(60, 8))
    val pilot   = startPilot(backend) {
      val _ = Prompt.form[Adult](using PromptSession.on(backend))
      Right(())
    }
    pilot.waitForIdle().typeText("ada").press("enter").waitForIdle().typeText("-1").press("enter").waitForIdle()
    assert(pilot.screenText.contains("? name"), pilot.screenText)
    assert(pilot.screenText.contains("age must not be negative"), pilot.screenText)
    pilot.interrupt()
    assert(pilot.awaitTermination())

  test("a scripted form takes one answer per field and checks the spec's validators"):
    val spec            = deriveForm[Config]
    val check           = spec.field(_.port).validate(port => port > 0 && port < 65536, "not a port")
    given PromptSession = Prompt.answers(Seq("api", "443", "yes"), _ => ())
    assert(Prompt.formOf(spec, check) == Some(Config("api", 443, tls = true)))
    val failing         = Prompt.answers(Seq("api", "70000", "no"), _ => ())
    assert(intercept[IllegalArgumentException](Prompt.formOf(spec, check)(using failing)).getMessage.contains("port"))

  test("a form whose select field has no options throws at the call"):
    final case class EmptyChoice(choice: String)
    given FormFieldType[String] = FormFieldType.ofLabels[String](Seq.empty)
    given PromptSession         = Prompt.answers(Seq(""), _ => ())
    val error                   = intercept[IllegalArgumentException](Prompt.formOf(deriveForm[EmptyChoice]))
    assert(error.getMessage.contains("form field 'choice' is a select with no options"), error.getMessage)

  test("path completes against the directory with Tab"):
    val base    = Files.createTempDirectory("prompt-path")
    val _       = Files.createDirectory(base.resolve("src"))
    val _       = Files.createFile(base.resolve("settings.json"))
    val _       = Files.createFile(base.resolve("README.md"))
    val backend = HeadlessBackend(Size(40, 6))
    val result  = AtomicReference(Option.empty[Option[java.nio.file.Path]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.path("File", base = base)(using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle().typeText("s").press("tab").waitForIdle()
    assert(pilot.screenText.contains("settings.json"))
    assert(pilot.screenText.contains("src/"))
    pilot.typeText("e").press("tab").waitForIdle()
    assert(pilot.screenText.contains("? File settings.json"))
    pilot.press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some(base.resolve("settings.json"))))

  test("password with a bullet mask shows one bullet per typed character and never the text"):
    val backend = HeadlessBackend(Size(40, 4))
    val result  = AtomicReference(Option.empty[Option[String]])
    val pilot   = startPilot(backend) {
      result.set(Some(Prompt.password("Token", mask = Some("•"))(using PromptSession.on(backend))))
      Right(())
    }
    pilot.waitForIdle().typeText("hunter2").waitForIdle()
    assert(pilot.screenText.contains("•••••••"), pilot.screenText)
    assert(!pilot.screenText.contains("hunter2"))
    pilot.press("enter")
    assert(pilot.awaitTermination())
    assert(result.get.contains(Some("hunter2")))
    assert(!pilot.screenText.contains("hunter2"))

  test("password hides what is typed and summarises with a fixed mask"):
    given PromptSession = Prompt.answers(Seq("hunter2"), _ => ())
    assert(Prompt.password("Token") == Some("hunter2"))
    assert(summon[PromptSession].transcript == Seq("? Token ********"))

  test("a plain form sent back by its validator records each field once, with the answers that passed"):
    val spec    = deriveForm[Config]
    val check   = spec.field(_.port).validate(port => port > 0 && port < 65536, "not a port")
    val input   = Iterator("api", "70000", "yes", "443", "no")
    val session = PromptSession.plain(() => input.nextOption(), _ => ())
    assert(Prompt.formOf(spec, check)(using session) == Some(Config("api", 443, tls = false)))
    assert(session.transcript.size == 3, session.transcript)
    assert(session.transcript.last.contains("no"), session.transcript)

  test("a plain form cancelled after a validator rejection records the answers before the cancel once"):
    val spec    = deriveForm[Config]
    val check   = spec.field(_.port).validate(port => port > 0 && port < 65536, "not a port")
    val input   = Iterator("api", "70000", "yes")
    val session = PromptSession.plain(() => input.nextOption(), _ => ())
    assert(Prompt.formOf(spec, check)(using session).isEmpty)
    assert(session.transcript.size == 2, session.transcript)
