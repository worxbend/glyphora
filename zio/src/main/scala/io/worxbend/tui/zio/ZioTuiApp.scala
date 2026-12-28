package io.worxbend.tui.zio

import io.worxbend.tui.dsl.{ButtonElement, Element, KeyBinding, NoticeLevel, TuiApp, binding}
import io.worxbend.tui.runtime.{Cancelable, RenderThread}
import zio.{Cause, Duration, Exit, Runtime, Scope, URIO, Unsafe, ZIO, ZLayer, durationInt}

import java.util.concurrent.atomic.AtomicReference

/** A [[TuiApp]] with a managed ZIO 2 environment `R` and runner-lifetime [[Scope]].
  *
  * [[onStart]] captures the render loop, constructs [[layer]] into a runner-lifetime `Scope`, installs [[zioBridge]],
  * and forks [[onStartZio]]. If [[layer]] fails, the failure is routed to [[onUnhandledCause]] and the app exits
  * cleanly before drawing a frame.
  *
  * [[onStop]] runs [[onStopZio]] (bounded by [[stopTimeout]]) against the live environment and then asynchronously
  * interrupts active fibers and closes the runner scope without blocking the render thread.
  *
  * Prefer overriding [[onStartZio]] and [[onStopZio]] instead of `onStart` / `onStop`; if you do override `onStart` or
  * `onStop`, call `super`.
  */
trait ZioTuiApp[R] extends TuiApp:

  /** The ZIO layer supplying environment `R` for the lifetime of one run. */
  def layer: ZLayer[Any, Throwable, R]

  /** Effect forked on startup once [[layer]] and [[zioBridge]] are ready. */
  def onStartZio: ZIO[R & Scope, Throwable, Unit] = ZIO.unit

  /** Effect executed on shutdown before the runner scope and [[layer]] resources are closed.
    *
    * `onStop()` transitions the bridge to a stopping state and clears [[zioBridge]] before running `onStopZio` on a ZIO
    * worker thread, waiting on the render thread for at most [[stopTimeout]] (wall-clock). Consequently, `onStopZio`
    * must not access [[zioBridge]] (it throws `IllegalStateException`) and cannot wait on `onRenderThread` or
    * `signal.*Zio` (which interrupt immediately during shutdown). If [[stopTimeout]] expires — even for an
    * uninterruptible or blocking effect — interruption is forked asynchronously and shutdown proceeds to restore the
    * terminal.
    */
  def onStopZio: URIO[R, Unit] = ZIO.unit

  /** Maximum time [[onStop]] waits for [[onStopZio]] before proceeding to close the bridge. */
  protected def stopTimeout: Duration = 5.seconds

  /** The base ZIO runtime used to build [[layer]] and fork background fibers. */
  protected def zioRuntime: Runtime[Any] = Runtime.default

  /** Handles failures and defects escaping forked ZIO effects (on the render thread). Pure interrupts are ignored. */
  def onUnhandledCause(cause: Cause[Throwable]): Unit =
    if !cause.isInterruptedOnly then
      val message = Option(cause.squash.getMessage).filter(_.nonEmpty).getOrElse(cause.prettyPrint)
      notify(s"ZIO error: $message", NoticeLevel.Error)

  private val bridgeRef = AtomicReference[Option[ZioBridge[R]]](None)

  /** The active run's [[ZioBridge]]. Available between [[onStart]] and [[onStop]] (including `view` and handlers).
    *
    * Declared as `implicit def` rather than a `given` value so repeated runs on the same instance never retain a closed
    * bridge from an earlier run.
    */
  protected final implicit def zioBridge: ZioBridge[R] =
    bridgeRef.get().getOrElse {
      throw IllegalStateException(
        "ZioTuiApp.zioBridge is only available while the app is running (between onStart and onStop)."
      )
    }

  override def onStart(): Unit =
    val loop    = RenderThread.capture()
    val runtime = zioRuntime
    val built   = Unsafe.unsafe { implicit unsafe =>
      runtime.unsafe.run {
        for
          rootScope <- Scope.make
          env       <- layer.build(rootScope).exit
        yield (rootScope, env)
      }
    }
    built match
      case Exit.Success((rootScope, Exit.Success(env)))   =>
        val bridge = new ZioBridge[R](
          loop = loop,
          runtime = runtime,
          env = env,
          rootScope = rootScope,
          onCause = cause => onUnhandledCause(cause),
          redrawCallback = () => requestRedraw(),
        )
        bridgeRef.set(Some(bridge))
        val _      = bridge.forkInRootScope(onStartZio)
      case Exit.Success((rootScope, Exit.Failure(cause))) =>
        Unsafe.unsafe { implicit unsafe =>
          val _ = runtime.unsafe.fork(rootScope.close(Exit.unit))
        }
        onUnhandledCause(cause)
        quit()
      case Exit.Failure(cause)                            =>
        onUnhandledCause(cause)
        quit()

  override def onStop(): Unit =
    bridgeRef.getAndSet(None).foreach(_.closeWith(onStopZio, stopTimeout))

  /** Forks `effect` in the active run's [[ZioBridge]]. */
  protected final def forkZio(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    zioBridge.forkScoped(effect)

  /** Forks `effect` under `key`, cancelling any prior fiber started under the same key. */
  protected final def forkLatestZio(key: Any)(effect: ZIO[R & Scope, Throwable, Any]): Cancelable =
    zioBridge.forkLatest(key)(effect)

  /** Declares a key binding that forks `effect` when triggered. */
  protected final def bindingZio(key: String, description: String)(
      effect: => ZIO[R & Scope, Throwable, Any]
  ): KeyBinding =
    binding(key, description) { val _ = forkZio(effect) }

  /** Creates a button that forks `effect` when activated. */
  protected final def buttonZio(label: String)(effect: => ZIO[R & Scope, Throwable, Any]): ButtonElement =
    Element.button(label) { val _ = forkZio(effect) }

/** Convenience base trait for [[ZioTuiApp]] applications requiring no custom environment layer. */
trait SimpleZioTuiApp extends ZioTuiApp[Any]:
  override def layer: ZLayer[Any, Throwable, Any] = ZLayer.empty
