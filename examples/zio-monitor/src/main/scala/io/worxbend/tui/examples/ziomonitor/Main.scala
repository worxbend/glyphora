package io.worxbend.tui.examples.ziomonitor

import io.worxbend.tui.dsl.*
import io.worxbend.tui.zio.*
import zio.{Schedule, Scope, UIO, ZIO, ZLayer, durationInt, durationLong}
import zio.stream.{SubscriptionRef, ZStream}

import java.util.Locale

/** Immutable telemetry snapshot mirrored from a ZIO [[SubscriptionRef]] onto the render thread. */
final case class MonitorSnapshot(
    tick: Long,
    cpuPct: Double,
    memPct: Double,
    queueDepth: Long,
    history: Vector[Long],
)

object MonitorSnapshot:
  val Empty: MonitorSnapshot = MonitorSnapshot(tick = 0L, cpuPct = 0.0, memPct = 0.0, queueDepth = 0L, Vector.empty)

/** Live telemetry service managed by a scoped `ZLayer`. */
trait MonitorService:
  def snapshotRef: SubscriptionRef[MonitorSnapshot]
  def pausedRef: SubscriptionRef[Boolean]
  def rateHzRef: SubscriptionRef[Int]
  def highFreqEvents: ZStream[Any, Throwable, Long]
  def statusFeed: ZStream[Any, Throwable, String]
  def togglePause: UIO[Boolean]
  def adjustRate(delta: Int): UIO[Int]
  def reset: UIO[Unit]

object MonitorService:

  private val MaxHistory = 48
  private val MinRateHz  = 10
  private val MaxRateHz  = 200

  /** Produces deterministic synthetic telemetry inside a runner-lifetime `Scope` (zero network, zero reflection). */
  val live: ZLayer[Any, Throwable, MonitorService] =
    ZLayer.scoped {
      for
        snap   <- SubscriptionRef.make(MonitorSnapshot.Empty)
        paused <- SubscriptionRef.make(false)
        rateHz <- SubscriptionRef.make(60)
        _      <- stepLoop(snap, paused, rateHz).forkScoped
      yield new LiveMonitorService(snap, paused, rateHz)
    }

  private def stepLoop(
      snap: SubscriptionRef[MonitorSnapshot],
      paused: SubscriptionRef[Boolean],
      rateHz: SubscriptionRef[Int],
  ): UIO[Unit] =
    ZIO.suspendSucceed {
      for
        isPaused <- paused.get
        rate     <- rateHz.get
        _        <- if isPaused then ZIO.unit else snap.update(advance(_, rate))
        _        <- ZIO.sleep(math.max(5L, 1000L / rate).millis)
      yield ()
    }.forever

  private def advance(current: MonitorSnapshot, rate: Int): MonitorSnapshot =
    val next  = current.tick + 1L
    val phase = next * 0.22
    val cpu   = math.max(0.05, math.min(0.98, 0.45 + 0.30 * math.sin(phase) + (rate - 60) * 0.0015))
    val mem   = math.max(0.15, math.min(0.92, 0.52 + 0.14 * math.cos(phase * 0.6)))
    val depth = math.max(0L, ((math.sin(phase * 1.4) + 1.0) * 18.0).toLong)
    val hist  = (current.history :+ (cpu * 100.0).toLong).takeRight(MaxHistory)
    MonitorSnapshot(next, cpu, mem, depth, hist)

  private final class LiveMonitorService(
      val snapshotRef: SubscriptionRef[MonitorSnapshot],
      val pausedRef: SubscriptionRef[Boolean],
      val rateHzRef: SubscriptionRef[Int],
  ) extends MonitorService:

    def highFreqEvents: ZStream[Any, Throwable, Long] =
      ZStream.iterate(1L)(_ + 1L).schedule(Schedule.spaced(10.millis))

    def statusFeed: ZStream[Any, Throwable, String] =
      pausedRef.changes.map(if _ then "Paused" else "Streaming")

    def togglePause: UIO[Boolean] =
      pausedRef.updateAndGet(!_)

    def adjustRate(delta: Int): UIO[Int] =
      rateHzRef.updateAndGet(cur => math.max(MinRateHz, math.min(MaxRateHz, cur + delta)))

    def reset: UIO[Unit] =
      snapshotRef.set(MonitorSnapshot.Empty)

/** zio-monitor: demonstrates `tui-zio` hardened against high-frequency streams using sampled adapters.
  *
  * Keys: `p` pause/resume · `+` / `-` adjust sample rate · `r` reset · `q` quit.
  */
class ZioMonitorApp(override val layer: ZLayer[Any, Throwable, MonitorService] = MonitorService.live)
    extends ZioTuiApp[MonitorService]:

  val snapshot: Signal[MonitorSnapshot] = Signal(MonitorSnapshot.Empty)
  val eventCount: Signal[Long]          = Signal(0L)
  val paused: Signal[Boolean]           = Signal(false)
  val rateHz: Signal[Int]               = Signal(60)

  override def onStartZio: ZIO[MonitorService & Scope, Throwable, Unit] =
    for
      svc <- ZIO.service[MonitorService]
      _   <- syncSubscriptionRefSampled(svc.snapshotRef, snapshot, 50.millis)
      _   <- syncSubscriptionRef(svc.pausedRef, paused)
      _   <- syncSubscriptionRef(svc.rateHzRef, rateHz)
      _   <- pipeStreamSampled(svc.highFreqEvents, eventCount, 50.millis).forkScoped
    yield ()

  override def bindings: KeyBindings = KeyBindings(
    bindingZio("p", "pause/resume")(ZIO.serviceWithZIO[MonitorService](_.togglePause)),
    bindingZio("+", "faster")(ZIO.serviceWithZIO[MonitorService](_.adjustRate(10))),
    bindingZio("-", "slower")(ZIO.serviceWithZIO[MonitorService](_.adjustRate(-10))),
    bindingZio("r", "reset")(ZIO.serviceWithZIO[MonitorService](_.reset)),
    binding("q", "quit")(quit()),
  )

  def view(using ReactiveScope, Theme): Element =
    val snap   = snapshot.get
    val events = eventCount.get
    val state  = useZStreamStatus("stream-status") {
      ZStream.serviceWithStream[MonitorService](_.statusFeed)
    }
    val beat   = useZStreamSampled(0L, 100.millis, "heartbeat") {
      ZStream.iterate(0L)(_ + 1L).schedule(Schedule.spaced(50.millis))
    }
    val label  = state match
      case StreamStatus.Idle                   => "Idle"
      case StreamStatus.Running(None)          => "Connecting"
      case StreamStatus.Running(Some(text))    => text
      case StreamStatus.Completed(Some(text))  => text
      case StreamStatus.Completed(None)        => "Completed"
      case StreamStatus.Failed(err, Some(txt)) => s"$txt (err: ${Option(err.getMessage).getOrElse("unknown")})"
      case StreamStatus.Failed(err, None)      => s"Error: ${Option(err.getMessage).getOrElse("unknown")}"

    scaffold(
      topBar = Some(topBar("zio-monitor", right = s"$label  |  rate=${rateHz.get}Hz  |  beat=$beat")),
      statusBar = Some(statusBar(bindings)),
    ) {
      column(
        row(
          panel("CPU")(gauge(snap.cpuPct).labelled(fixed("%.0f%%", snap.cpuPct * 100.0))).percent(50),
          panel("Memory")(gauge(snap.memPct).labelled(fixed("%.0f%%", snap.memPct * 100.0))).percent(50),
        ).length(5),
        panel(s"Sampled CPU history (tick=${snap.tick}, queue=${snap.queueDepth}, events=$events)")(
          if snap.history.isEmpty then text("waiting for samples...").dim.fill
          else sparkline(snap.history).max(100L).fg(Color.Cyan).fill
        ).fill,
      )
    }

  private def fixed(spec: String, args: Any*): String =
    String.format(Locale.ROOT, spec, args*)

object Main extends ZioMonitorApp()
