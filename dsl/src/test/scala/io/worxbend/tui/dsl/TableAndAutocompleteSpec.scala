package io.worxbend.tui.dsl

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.DurationInt

import io.worxbend.tui.core.Size
import io.worxbend.tui.macros.{TableCellType, deriveTable}
import io.worxbend.tui.terminal.HeadlessBackend

import org.scalatest.funsuite.AnyFunSuite

final class TableAndAutocompleteSpec extends AnyFunSuite with PilotFixture:

  private final case class Job(name: String, retries: Int, elapsed: Duration)

  test("dataTableOf renders humanized headers, aligns numeric columns right, and sorts using typed comparators"):
    val spec  = deriveTable[Job]
    val state = DataTableState()
    val rows  = Seq(
      Job("slow", 2, Duration.ofHours(1)),
      Job("fast", 10, Duration.ofMinutes(5)),
      Job("medium", 1, Duration.ofMinutes(30)),
    )
    // Sort by elapsed (column 2): string sorting would put "PT1H" before "PT30M" before "PT5M"
    // whereas Duration.compareTo orders PT5M < PT30M < PT1H.
    state.sortBy(2)

    val element = dataTableOf(rows, state, spec, Seq(Constraint.Length(10), Constraint.Length(8), Constraint.Length(8)))
    val visible = element.table.visibleRows(state)
    assert(element.table.columns == Seq("Name", "Retries", "Elapsed"))
    assert(element.table.options.alignments == Seq(Alignment.Left, Alignment.Right, Alignment.Right))
    assert(visible.map(_.cells.head) == Seq("fast", "medium", "slow"))

    state.sortBy(2) // flip to Descending
    assert(element.table.visibleRows(state).map(_.cells.head) == Seq("slow", "medium", "fast"))

    state.setFilter("MED")
    assert(element.table.visibleRows(state).map(_.cells.head) == Seq("medium"))

  test("dataTableOf honors custom TableCellType comparators"):
    final case class Priority(rank: Int, label: String)
    given TableCellType[Priority] = TableCellType[Priority](TableColumnAlign.Center)(_.label)((a, b) => a.rank - b.rank)
    final case class Ticket(title: String, priority: Priority)

    val spec    = deriveTable[Ticket]
    val state   = DataTableState()
    val rows    = Seq(
      Ticket("low-one", Priority(3, "low")),
      Ticket("crit-one", Priority(1, "critical")),
      Ticket("med-one", Priority(2, "medium")),
    )
    state.sortBy(1)
    val element = dataTableOf(rows, state, spec)
    assert(element.table.visibleRows(state).map(_.cells.head) == Seq("crit-one", "med-one", "low-one"))

  test("histogram DSL factory renders into a frame"):
    val backend = HeadlessBackend(Size(24, 4))
    val buckets = Histogram.fromValues(Seq(1.0, 2.0, 2.0, 9.0, 10.0), bucketCount = 2)
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        histogram(buckets, HistogramOptions(direction = Direction.Horizontal, showCounts = true)).fill
    val pilot   = startPilot(backend)(app.runWith(backend)).waitForIdle()
    assert(pilot.screenLines.exists(_.contains("1-5.5")) || pilot.screenLines.exists(_.contains("3")))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("synchronous autocomplete API remains intact"):
    val state    = AutocompleteState()
    val accepted = scala.collection.mutable.Buffer.empty[String]
    val backend  = HeadlessBackend(Size(30, 6))
    val app      = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(autocomplete(Seq("alpha", "alpine", "beta"), state, accepted += _))
    val pilot    = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.typeText("al").waitForIdle()
    assert(pilot.screenLines.exists(_.contains("alpha")))
    assert(pilot.screenLines.exists(_.contains("alpine")))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(accepted.toSeq == Seq("alpha"))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("asyncSuggestions debounces and discards stale lookup results (latest-wins)"):
    val state        = AutocompleteState()
    val calls        = new AtomicInteger(0)
    val staleStarted = new CountDownLatch(1)
    val releaseStale = new CountDownLatch(1)
    val accepted     = scala.collection.mutable.Buffer.empty[String]
    val backend      = HeadlessBackend(Size(30, 6))
    val app          = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          autocomplete(Seq.empty, state, accepted += _).asyncSuggestions(
            provider = { query =>
              calls.incrementAndGet()
              if query == "a" then
                staleStarted.countDown()
                releaseStale.await()
                Seq("stale-a")
              else Seq(s"fresh-$query")
            },
            debounce = 10.millis,
          )
        )
    val pilot        = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.typeText("a")
    assert(staleStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
    pilot.typeText("b")
    pilot.waitUntil("fresh result displayed")(pilot.screenLines.exists(_.contains("fresh-ab")))
    releaseStale.countDown()
    Thread.sleep(60)
    pilot.waitForIdle()
    assert(pilot.screenLines.exists(_.contains("fresh-ab")))
    assert(!pilot.screenLines.exists(_.contains("stale-a")))
    pilot.pressKey(KeyCode.Enter).waitForIdle()
    assert(accepted.toSeq == Seq("fresh-ab"))
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("asyncSuggestions cancels pending work when unmounted"):
    val state     = AutocompleteState()
    val show      = Signal(true)
    val lookupRan = new AtomicInteger(0)
    val backend   = HeadlessBackend(Size(30, 6))
    val app       = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(
        binding("ctrl+x", "hide")(show.set(false)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element =
        if show.get then
          column(
            autocomplete(Seq.empty, state).asyncSuggestions(
              provider = { q =>
                lookupRan.incrementAndGet()
                Seq(s"hit-$q")
              },
              debounce = 150.millis,
            )
          )
        else text("hidden")
    val pilot     = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.typeText("z")
    pilot.pressKey(KeyCode.Char('x'), KeyModifiers.Ctrl).waitForIdle()
    assert(pilot.screenLines.exists(_.contains("hidden")))
    Thread.sleep(220)
    pilot.waitForIdle()
    assert(lookupRan.get() == 0)
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("asyncSuggestions reports provider failures via onError and lastError"):
    val state   = AutocompleteState()
    val errors  = scala.collection.mutable.ArrayBuffer.empty[Throwable]
    val boom    = IllegalStateException("backend down")
    val backend = HeadlessBackend(Size(30, 6))
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element =
        column(
          autocomplete(Seq.empty, state).asyncSuggestions(
            provider = q => if q == "bad" then throw boom else Seq(s"ok-$q"),
            debounce = 0.millis,
            onError = err => errors += err,
          )
        )
    val pilot   = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.typeText("bad")
    pilot.waitUntil("error reported")(errors.nonEmpty)
    assert(errors.toSeq == Seq(boom))
    assert(state.lastError.contains(boom))
    assert(!state.isLoading)
    assert(state.currentAsyncSuggestions.isEmpty)

    // Subsequent successful query clears lastError
    pilot.typeText("!")
    pilot.waitUntil("recovery result displayed")(pilot.screenLines.exists(_.contains("ok-bad!")))
    assert(state.lastError.isEmpty)
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  test("asyncSuggestions clears cached suggestions on unmount and handles closed-scope rejection"):
    val state   = AutocompleteState()
    val show    = Signal(true)
    val errors  = scala.collection.mutable.ArrayBuffer.empty[Throwable]
    val backend = HeadlessBackend(Size(30, 6))
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(
        binding("ctrl+x", "hide")(show.set(false)),
        binding("ctrl+q", "quit")(quit()),
      )
      def view(using ReactiveScope, Theme): Element =
        if show.get then
          column(
            autocomplete(Seq.empty, state).asyncSuggestions(
              provider = q => Seq(s"item-$q"),
              debounce = 0.millis,
              onError = err => errors += err,
            )
          )
        else text("gone")
    val pilot   = startPilot(backend)(app.runWith(backend)).waitForIdle()
    pilot.typeText("x")
    pilot.waitUntil("async result cached")(pilot.screenLines.exists(_.contains("item-x")))
    assert(state.currentAsyncSuggestions == Seq("item-x"))

    pilot.pressKey(KeyCode.Char('x'), KeyModifiers.Ctrl).waitForIdle()
    assert(state.currentAsyncSuggestions.isEmpty, "cancelAsync must clear stale asyncItems on unmount")
    assert(state.lastError.isEmpty)

    // After termination the runner's scope is closed; invoking syncAsyncQuery surfaces the failure via onError
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())
    state.syncAsyncQuery("after", _ => Seq("never"), 0.millis, onError = err => errors += err)
    assert(!state.isLoading)
    assert(state.currentAsyncSuggestions.isEmpty)
