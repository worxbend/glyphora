package io.worxbend.tui.zio

import io.worxbend.tui.dsl.{Prompt, PromptSession, TaskLog}
import io.worxbend.tui.macros.{FieldValidation, FormSpec, deriveForm}
import io.worxbend.tui.runtime.RenderThread
import zio.{ULayer, ZIO, ZLayer}

import java.nio.file.{Path, Paths}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.compiletime.summonInline
import scala.deriving.Mirror

/** ZIO 2 wrappers over [[Prompt]]'s blocking methods, running on the blocking pool over a [[PromptSession]] layer.
  *
  * Each effect executes via `ZIO.attemptBlockingCancelable`. Interrupting the fiber requests stop on any active inline
  * prompt render loop and interrupts the worker thread, then clears the thread's interrupt status before returning it
  * to the blocking pool.
  */
object ZioPrompt:

  /** Live terminal [[PromptSession]] layer (falling back to plain stdio when non-interactive). */
  val live: ULayer[PromptSession] =
    ZLayer.fromZIO(ZIO.succeed(PromptSession.terminal()))

  /** Scripted [[PromptSession]] layer consuming `answers` in order and passing summaries to `echo`. */
  def scripted(
      answers: Seq[String],
      echo: String => Unit = line => io.worxbend.tui.dsl.Console.write(line + "\n"),
  ): ULayer[PromptSession] =
    ZLayer.fromZIO(ZIO.succeed(Prompt.answers(answers, echo)))

  /** A validator for [[text]] and [[password]] that rejects blank input. */
  val required: String => Either[String, Unit] = Prompt.required

  /** Free text prompt. An empty answer yields `default`; `validate` may reject input with a message. */
  def text(
      label: String,
      default: String = "",
      validate: String => Either[String, Unit] = _ => Right(()),
  ): ZIO[PromptSession, Throwable, Option[String]] =
    runPrompt(Prompt.text(label, default, validate))

  /** Masked text prompt; the summary shows a fixed mask, never the length. */
  def password(
      label: String,
      validate: String => Either[String, Unit] = required,
      mask: Option[String] = None,
  ): ZIO[PromptSession, Throwable, Option[String]] =
    runPrompt(Prompt.password(label, validate, mask))

  /** Yes/no confirmation prompt. */
  def confirm(
      label: String,
      default: Boolean = false,
  ): ZIO[PromptSession, Throwable, Option[Boolean]] =
    runPrompt(Prompt.confirm(label, default))

  /** Single-choice selection prompt over non-empty `options`. */
  def select[A](
      label: String,
      options: Seq[A],
      render: A => String = (option: A) => option.toString,
  ): ZIO[PromptSession, Throwable, Option[A]] =
    runPrompt(Prompt.select(label, options, render))

  /** Multi-choice selection prompt over `options`, requiring at least `min` selections. */
  def multiSelect[A](
      label: String,
      options: Seq[A],
      render: A => String = (option: A) => option.toString,
      preselected: Seq[A] = Nil,
      min: Int = 0,
  ): ZIO[PromptSession, Throwable, Option[Seq[A]]] =
    runPrompt(Prompt.multiSelect(label, options, render, preselected, min))

  /** Whole-number prompt constrained to `[min, max]`. */
  def number(
      label: String,
      default: Option[Long] = None,
      min: Long = Long.MinValue,
      max: Long = Long.MaxValue,
  ): ZIO[PromptSession, Throwable, Option[Long]] =
    runPrompt(Prompt.number(label, default, min, max))

  /** File-system path prompt with relative paths resolved against `base`. */
  def path(
      label: String,
      default: String = "",
      base: Path = Paths.get("").toAbsolutePath,
      mustExist: Boolean = false,
  ): ZIO[PromptSession, Throwable, Option[Path]] =
    runPrompt(Prompt.path(label, default, base, mustExist))

  /** Case-class form prompt using compile-time `Mirror.ProductOf[A]` derivation (zero reflection). */
  inline def form[A]: ZIO[PromptSession, Throwable, Option[A]] =
    formOf(deriveForm[A](using summonInline[Mirror.ProductOf[A]]))

  /** Form prompt over an explicit `spec` and typed `validators`. */
  def formOf[A](
      spec: FormSpec[A],
      validators: FieldValidation[A]*
  ): ZIO[PromptSession, Throwable, Option[A]] =
    runPrompt(Prompt.formOf(spec, validators*))

  /** Runs blocking `work` under a spinner with a scrolling log tail. */
  def task[A](label: String)(work: TaskLog => A): ZIO[PromptSession, Throwable, Option[A]] =
    runPrompt(Prompt.task(label)(work))

  /** Runs `f` over `items` under a progress bar and returns the collected results in order. */
  def loader[A, B](label: String, items: Iterable[A])(f: A => B): ZIO[PromptSession, Throwable, Option[Seq[B]]] =
    runPrompt(Prompt.loader(label, items)(f))

  private def runPrompt[A](block: PromptSession ?=> Option[A]): ZIO[PromptSession, Throwable, Option[A]] =
    ZIO.serviceWithZIO[PromptSession] { session =>
      val lock                                     = new AnyRef
      val cancelled                                = AtomicBoolean(false)
      var worker                                   = Option.empty[Thread]
      val loopRef                                  = AtomicReference[Option[RenderThread.RenderLoop]](None)
      val observe: RenderThread.RenderLoop => Unit = loop =>
        loopRef.set(Some(loop))
        if cancelled.get() then loop.requestStop()
      val cancel                                   = ZIO.succeed {
        cancelled.set(true)
        loopRef.get().foreach(_.requestStop())
        lock.synchronized(worker.foreach(_.interrupt()))
      }
      ZIO.attemptBlockingCancelable {
        try
          val isCancelled = lock.synchronized {
            worker = Some(Thread.currentThread())
            cancelled.get()
          }
          if isCancelled then None
          else RenderThread.observingRegistration(observe)(block(using session))
        finally
          lock.synchronized {
            worker = None
            val _ = Thread.interrupted()
          }
      }(cancel)
    }
