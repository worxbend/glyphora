package zioconsumer

import io.worxbend.tui.dsl.*
import io.worxbend.tui.terminal.HeadlessBackend
import io.worxbend.tui.zio.*
import zio.{Runtime, Scope, Unsafe, ZIO}
import zio.stream.ZStream

final class ZioSmokeApp extends SimpleZioTuiApp:
  private val status = Signal("init")

  override def onStartZio: ZIO[Scope, Throwable, Unit] =
    pipeStreamToSignal(ZStream.fromIterable(Seq("warming", "ready")), status) *>
      ZIO.succeed(quit())

  def view(using ReactiveScope, Theme): Element =
    text(s"zio:${status.get}")

object Main:
  def main(args: Array[String]): Unit =
    val app     = ZioSmokeApp()
    val backend = HeadlessBackend(Size(30, 4))
    val result  = Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.run(ZioTui.runWith(app, backend)).getOrThrowFiberFailure()
    }
    require(result == ())
    println("packaged tui-zio consumer passed")
