package io.worxbend.tui.runtime

import io.worxbend.tui.core.Widget
import io.worxbend.tui.terminal.{Backend, MouseCaptureMode, PointerShape, TaskbarState}

/** The [[RunnerHandle]] handed to event handlers for the lifetime of one [[TerminalRunner]] loop.
  *
  * [[runOnRenderThread]] delegates to `loop.execute`, so it may be called from any thread to target this runner's own
  * [[RenderThread.RenderLoop]] and becomes a no-op once that loop is retired. Every other method runs on the render
  * thread, because that is where handlers are invoked. A backend call that fails is not thrown: it is recorded on the
  * shared [[LoopState]], which ends the loop after the current iteration rather than unwinding it mid-frame.
  */
private[runtime] final class BackendHandle(
    backend: Backend,
    state: LoopState,
    loop: RenderThread.RenderLoop,
    capture: Option[StdioCapture],
    beforeSuspend: () => Unit,
) extends RunnerHandle:

  def quit(): Unit                           = state.stop()
  def runOnRenderThread(body: => Unit): Unit = { val _ = loop.execute(body) }
  def requestRedraw(): Unit                  = state.requestRedraw()
  def copyToClipboard(text: String): Unit    = state.record(backend.copyToClipboard(text))

  // the backend forces a full repaint once `body` hands the terminal back; while it is away, captured output goes to
  // the real streams, because the terminal the body is using *is* the real stream
  // and the recording is flushed first, so the `.cast` file is complete for as long as the terminal is away
  def suspend(body: => Unit): Unit         =
    beforeSuspend()
    state.record(backend.suspend(StdioCapture.passingThrough(capture)(body)))
  def printAbove(lines: Seq[String]): Unit = state.record(backend.printAbove(lines))

  def insertBefore(height: Int, widget: Widget): Unit = state.record(backend.insertBefore(height, widget))

  def setPointerShape(shape: PointerShape): Unit            = state.record(backend.setPointerShape(shape))
  def notifyDesktop(title: String, body: String): Unit      = state.record(backend.notifyDesktop(title, body))
  def setTaskbarProgress(progress: Option[Double]): Unit    = state.record(backend.setTaskbarProgress(progress))
  override def setTaskbarState(taskbar: TaskbarState): Unit = state.record(backend.setTaskbarState(taskbar))

  override def setMouseCaptureMode(mode: MouseCaptureMode): Unit = state.record(backend.enableMouseCapture(mode))
