package io.worxbend.tui.dsl

import java.nio.file.Path
import java.util.concurrent.RejectedExecutionException

import scala.concurrent.duration.{Duration, FiniteDuration}

import io.worxbend.tui.core.Versioned
import io.worxbend.tui.runtime.{Async, Cancelable, Signal, TaskScope}
import io.worxbend.tui.widgets.{DirectoryTreeState, TextInputState}

/** App-owned state for an `autocomplete` element: the text being typed, the highlighted suggestion, and optional
  * debounced latest-wins background suggestion state.
  *
  * [[Versioned]] over both: [[version]] is the input's version plus this state's own count of highlight and async
  * suggestion writes, so updates made between frames schedule a frame just like typed text does. Render-thread-only.
  */
final class AutocompleteState extends Versioned:
  val input: TextInputState                       = TextInputState()
  private var highlight                           = 0
  private var writes                              = 0L
  private var asyncItems: Seq[String]             = Seq.empty
  private var asyncLoading: Boolean               = false
  private var lastAsyncQuery: String              = ""
  private var scope: Option[TaskScope]            = None
  private var pendingDebounce: Option[Cancelable] = None
  private var activeLookup: Option[Cancelable]    = None
  private var requestFrame: () => Unit            = () => ()

  def version: Long = writes + input.version

  /** The highlighted suggestion's index among the visible matches; the node clamps it to the list it shows. */
  def highlighted: Int = highlight

  def highlighted_=(index: Int): Unit =
    highlight = index
    writes += 1

  /** Whether an asynchronous suggestion lookup or debounce is currently pending. */
  def isLoading: Boolean = asyncLoading

  /** The most recently delivered async suggestions (empty while cleared or before any lookup completes). */
  private[dsl] def currentAsyncSuggestions: Seq[String] = asyncItems

  private[dsl] def setAsyncRequestFrame(callback: () => Unit): Unit =
    requestFrame = callback

  /** Replaces the typed text with `choice` (what accepting a suggestion does). */
  def accept(choice: String): Unit =
    pendingDebounce.foreach(_.cancel())
    pendingDebounce = None
    activeLookup.foreach(_.cancel())
    activeLookup = None
    input.clear()
    input.insert(choice)
    highlighted = 0
    asyncItems = Seq.empty
    asyncLoading = false
    lastAsyncQuery = choice

  /** Schedules a debounced, latest-wins background lookup for `query` through `TaskScope.latest`. */
  private[dsl] def syncAsyncQuery(
      query: String,
      provider: String => Seq[String],
      debounce: FiniteDuration,
  ): Unit =
    if query != lastAsyncQuery then
      lastAsyncQuery = query
      pendingDebounce.foreach(_.cancel())
      pendingDebounce = None
      activeLookup.foreach(_.cancel())
      activeLookup = None
      if query.isEmpty then
        asyncItems = Seq.empty
        asyncLoading = false
        writes += 1
        requestFrame()
      else
        val currentScope = scope.orElse {
          val acquired = Async.scopeIfRunning()
          scope = acquired
          acquired
        }
        currentScope match
          case None       =>
            asyncLoading = false
          case Some(pool) =>
            asyncLoading = true
            val launch: () => Unit = () =>
              try
                activeLookup = Some(
                  pool.latest(this)(provider(query)) {
                    case Right(items) =>
                      if lastAsyncQuery == query then
                        asyncItems = items
                        asyncLoading = false
                        writes += 1
                        requestFrame()
                    case Left(_)      =>
                      if lastAsyncQuery == query then
                        asyncItems = Seq.empty
                        asyncLoading = false
                        writes += 1
                        requestFrame()
                  }
                )
              catch
                case _: RejectedExecutionException | _: IllegalStateException =>
                  dropScope()
                  asyncLoading = false
                  writes += 1
                  requestFrame()
            if debounce <= Duration.Zero then launch()
            else
              try pendingDebounce = Some(pool.after(debounce)(launch()))
              catch
                case _: RejectedExecutionException | _: IllegalStateException =>
                  dropScope()
                  asyncLoading = false
                  writes += 1
                  requestFrame()

  /** Cancels any pending debounce or in-flight lookup and closes the owned `TaskScope`. Safe to call repeatedly. */
  private[dsl] def cancelAsync(): Unit =
    pendingDebounce.foreach(_.cancel())
    pendingDebounce = None
    activeLookup.foreach(_.cancel())
    activeLookup = None
    dropScope()
    asyncLoading = false
    lastAsyncQuery = ""
    requestFrame = () => ()

  private def dropScope(): Unit =
    val previous = scope
    scope = None
    previous.foreach(_.close())

/** App-owned state for a local `filePicker`: an initially unloaded tree plus the accepted file. Call
  * `tree.loadVisible()` explicitly before showing it, outside `view`/painting. The picker loads new branches
  * synchronously from its Enter handler; use `directoryTree` with asynchronous snapshots for slow filesystems.
  */
final class FilePickerState(root: Path):
  val tree: DirectoryTreeState     = DirectoryTreeState(root)
  val chosen: Signal[Option[Path]] = Signal(None)
