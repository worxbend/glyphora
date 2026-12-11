package io.worxbend.tui.runtime

import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** The one way the toolkit makes its own daemon threads.
  *
  * Every body runs under [[StdioCapture.withCurrentSystemStreams]], so Scala `Console` output from a toolkit thread
  * follows the process streams of whichever run is active when it writes — not the `Console` the thread inherited from
  * its creator, which may predate a capture or belong to a run that already ended.
  */
private[runtime] object ToolkitThreads:

  /** A factory of daemon threads named `<prefix>-<n>`, for the toolkit's process-lifetime executors. */
  def factory(prefix: String): ThreadFactory =
    new ThreadFactory:
      private val counter                       = AtomicInteger(0)
      def newThread(runnable: Runnable): Thread = daemon(s"$prefix-${counter.getAndIncrement()}")(runnable.run())

  /** Starts one daemon thread called `name` that runs `body`. */
  def startDaemon(name: String)(body: => Unit): Thread =
    val thread = daemon(name)(body)
    thread.start()
    thread

  private def daemon(name: String)(body: => Unit): Thread =
    val thread = new Thread(() => StdioCapture.withCurrentSystemStreams(body), name)
    thread.setDaemon(true)
    thread
