package io.worxbend.tui.dsl

import io.worxbend.tui.core.Size
import io.worxbend.tui.runtime.Async
import io.worxbend.tui.terminal.{HeadlessBackend, ImageProtocol}
import io.worxbend.tui.testsupport.Pilot

import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, RejectedExecutionException, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.DurationInt

/** [[PictureEncodings]] against a running app's render owner: what happens when a submission is refused, and when the
  * protocol changes under an encode that is still running. Each test swaps the encoder seam; one JVM per test class
  * keeps the swap from leaking.
  */
final class PictureEncodingsSpec extends AnyFunSuite with PilotFixture:

  private val first  = RgbaImage.tabulate(1, 1)((_, _) => 0xffff0000)
  private val second = RgbaImage.tabulate(1, 1)((_, _) => 0xff0000ff)

  private def startApp(): Pilot =
    val backend = HeadlessBackend(Size(20, 4))
    val app     = new TuiApp:
      override def bindings: KeyBindings            = KeyBindings(binding("ctrl+q", "quit")(quit()))
      def view(using ReactiveScope, Theme): Element = text("host")
    startPilot(backend)(app.runWith(backend)).waitForIdle()

  private def quitApp(pilot: Pilot): Unit =
    pilot.pressKey(KeyCode.Char('q'), KeyModifiers.Ctrl)
    assert(pilot.awaitTermination())

  private def withEncoder[A](encoder: (ImageProtocol, RgbaImage) => String)(body: => A): A =
    val original = PictureEncodings.encode
    PictureEncodings.encode = encoder
    try body
    finally PictureEncodings.encode = original

  test("a submission the retired owner refuses does not throw, and a later frame encodes the picture"):
    withEncoder((_, _) => "UFJF") {
      val pilot     = startApp()
      val encodings = pilot.readOnRenderThread {
        val made = PictureEncodings(() => ())
        made.protocol = Some(ImageProtocol.Kitty)
        val _    = made.payloadFor(first)
        made
      }
      quitApp(pilot)
      assert(encodings.payloadFor(second).isEmpty)
      assert(encodings.payloadFor(second).map(_.data).contains("UFJF"))
    }

  test("a protocol change while an encode runs still stores the new encode and asks for its frame"):
    val gates    = ConcurrentHashMap[ImageProtocol, CountDownLatch]()
    val returned = ConcurrentHashMap.newKeySet[ImageProtocol]()
    ImageProtocol.values.foreach(kind => gates.put(kind, CountDownLatch(1)))
    withEncoder { (kind, _) =>
      assert(gates.get(kind).await(10, TimeUnit.SECONDS))
      val _ = returned.add(kind)
      kind.toString
    } {
      val requests  = AtomicInteger(0)
      val pilot     = startApp()
      val encodings = pilot.readOnRenderThread {
        val made = PictureEncodings(() => { val _ = requests.incrementAndGet() })
        made.protocol = Some(ImageProtocol.Kitty)
        val _    = made.payloadFor(first)
        made.protocol = Some(ImageProtocol.ITerm2)
        val _    = made.payloadFor(first)
        made
      }
      gates.get(ImageProtocol.Kitty).countDown()
      pilot.waitUntil("the stale encode to return")(returned.contains(ImageProtocol.Kitty)).waitForIdle()
      gates.get(ImageProtocol.ITerm2).countDown()
      pilot.waitUntil("the current encode to return")(returned.contains(ImageProtocol.ITerm2)).waitForIdle()
      pilot.waitUntil("a frame to be requested")(requests.get > 0)
      assert(pilot.readOnRenderThread(encodings.payloadFor(first)).map(_.data).contains("ITerm2"))
      quitApp(pilot)
    }

  test("failed encodes are remembered for the Kept most recent pictures only, so the oldest retries"):
    withEncoder((_, _) => throw IllegalStateException("encoder broken")) {
      val encodings = PictureEncodings(() => ())
      encodings.protocol = Some(ImageProtocol.Kitty)
      val pictures  = (0 to PictureEncodings.Kept).map(index => RgbaImage.tabulate(1, 1)((_, _) => 0xff000000 | index))
      pictures.foreach(picture => assert(encodings.payloadFor(picture).isEmpty))
      assert(encodings.hasFailed(pictures.last))
      assert(!encodings.hasFailed(pictures.head), "the oldest failure was evicted and is retried")
    }

  test("a submission refused due to overload keeps the active TaskScope instead of leaking a new one"):
    withEncoder((_, _) => "UFJF") {
      val pilot                     = startApp()
      val (encodings, initialScope) = pilot.readOnRenderThread {
        val made    = PictureEncodings(() => ())
        made.protocol = Some(ImageProtocol.Kitty)
        val _       = made.payloadFor(first)
        val initial = made.activeScope
        assert(initial.isDefined)

        val filler = Async.scope()
        try
          var admitting = true
          while admitting do
            try filler.after(1.hour)(())
            catch case _: RejectedExecutionException => admitting = false

          assert(made.payloadFor(second).isEmpty)
          assert(made.activeScope.exists(_ eq initial.get))
        finally filler.close()

        (made, initial)
      }

      pilot.waitUntil("the second picture to encode after overload clears") {
        pilot.readOnRenderThread(encodings.payloadFor(second)).map(_.data).contains("UFJF")
      }

      // Closing the scope itself triggers IllegalStateException, which clears it so the next frame refreshes it.
      initialScope.foreach(_.close())
      pilot.readOnRenderThread {
        val third = RgbaImage.tabulate(1, 1)((_, _) => 0xff00ff00)
        assert(encodings.payloadFor(third).isEmpty)
        assert(encodings.activeScope.isEmpty)
        assert(encodings.payloadFor(third).isEmpty)
        assert(encodings.activeScope.exists(_ ne initialScope.get))
      }
      quitApp(pilot)
    }
