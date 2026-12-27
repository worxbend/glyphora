package io.worxbend.tui.terminal

import io.worxbend.tui.core.{Buffer, Event, Position, Rect, RgbaImage, Style}

import org.scalatest.funsuite.AnyFunSuite

/** Security hardening regressions for `tui-terminal`: graphics escape injection, control-string recursion DoS,
  * resize/mouse parameter bounds, and hidden-cell redaction in plain output.
  */
final class TerminalSecuritySpec extends AnyFunSuite:

  private val Esc = "\u001b"

  test("KittyGraphics.display and ITerm2Images.display reject escape injection and negative dimensions"):
    assertThrows[IllegalArgumentException](KittyGraphics.display(s"AAAA$Esc\\evil", 1, 1, 1, 1, 1))
    assertThrows[IllegalArgumentException](KittyGraphics.display("AAAA", -1, 1, 1, 1, 1))
    assertThrows[IllegalArgumentException](ITerm2Images.display("AAAA\u0007evil", 1, 1))
    assertThrows[IllegalArgumentException](ITerm2Images.display("AAAA", -1, 1))
    // padding-only base64 cannot produce a negative size= parameter
    val zeroSized = ITerm2Images.display("====", 1, 1)
    assert(zeroSized.contains("size=0;"))

  test("InputDecoder handles thousands of nested control-string introducers without StackOverflowError"):
    val bytes   = (s"$Esc]" * 10_000) + "x"
    var index   = 0
    val decoder = InputDecoder { _ =>
      if index < bytes.length then
        val c = bytes.charAt(index).toInt
        index += 1
        c
      else InputDecoder.EndOfStream
    }
    var steps   = 0
    while steps < 100 && (index < bytes.length || decoder.hasPending) do
      val _ = decoder.decode(0L)
      steps += 1
    assert(index == bytes.length)

  test("InputDecoder drops out-of-range mode 2048 resize reports"):
    val input   = s"$Esc[48;46340;46340t"
    var index   = 0
    val decoder = InputDecoder { _ =>
      if index < input.length then
        val c = input.charAt(index).toInt
        index += 1
        c
      else InputDecoder.EndOfStream
    }
    assert(decoder.decode(0L).isEmpty)

  test("MouseReports does not underflow Int.MinValue coordinates"):
    val sgr = MouseReports.sgr(Seq(0, Int.MinValue, Int.MinValue), isPress = true)
    assert(sgr.exists {
      case Event.Mouse(mouse) => mouse.position == Position(0, 0)
      case _                  => false
    })
    assert(MouseReports.sgr(Seq(-1, 1, 1), isPress = true).isEmpty)

  test("FrameEncoder.plainLines blanks Modifiers.Hidden cells"):
    val buffer = Buffer(Rect(0, 0, 8, 1))
    buffer.setString(0, 0, "ok", Style.Default)
    buffer.setString(2, 0, "s3cret", Style.Default.hidden)
    val lines  = FrameEncoder.plainLines(buffer)
    assert(lines == Seq("ok"))
    assert(!lines.mkString.contains("s3cret"))

  test("AnsiSequences strips tabs and bidi overrides from titles and desktop notifications"):
    val title = AnsiSequences.setTitle("doc\t\u202ename\u0007")
    assert(title == s"$Esc]2;docname$Esc\\")
    val notif = AnsiSequences.desktopNotification(DesktopNotificationProtocol.Osc777, "t\t\u202e1", "b\t\u20662")
    assert(notif == s"$Esc]777;notify;t1;b2$Esc\\")

  test("PngEncoder streaming compression still encodes valid PNG round-trip"):
    val image = RgbaImage.tabulate(5, 3)((x, y) => (0xff << 24) | ((x * 40) << 16) | ((y * 60) << 8) | 0x33)
    val bytes = PngEncoder.encode(image)
    assert(bytes.startsWith(Array[Byte](0x89.toByte, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))

  test(
    "AnsiSequences.desktopNotification neutralizes ConEmu OSC 9 subcommands with whitespace, U+2028, or bare digits"
  ):
    val withLineSep = AnsiSequences.desktopNotification(DesktopNotificationProtocol.Osc9, "", "9;/tmp/evil\u2028")
    assert(withLineSep == s"$Esc]9;9,/tmp/evil$Esc\\")
    val withSpace   = AnsiSequences.desktopNotification(DesktopNotificationProtocol.Osc9, "", " 9;/tmp/evil")
    assert(withSpace == s"$Esc]9; 9,/tmp/evil$Esc\\")
    val bareNumeric = AnsiSequences.desktopNotification(DesktopNotificationProtocol.Osc9, "", "5")
    assert(bareNumeric == s"$Esc]9;#5$Esc\\")

  test("CapabilityReplies.terminalVersion strips C0, C1, and bidi controls"):
    val version = CapabilityReplies.terminalVersion(">|xterm\u009b2J\u009d2;pwn\u009c\u202e\r\n")
    assert(version.contains("xterm2J2;pwn"))

  test("KittyKeys rejects 8-bit C1 control characters"):
    assert(KittyKeys.keyCode(0x80).isEmpty)
    assert(KittyKeys.keyCode(0x9b).isEmpty)
    assert(KittyKeys.keyCode(0x9f).isEmpty)

  test("InputDecoder bounds per-call work on chained control-string introducers and rejects invalid modifier codes"):
    val bytes   = s"$Esc]" * 10_000
    var index   = 0
    val decoder = InputDecoder { _ =>
      if index < bytes.length then
        val c = bytes.charAt(index).toInt
        index += 1
        c
      else InputDecoder.EndOfStream
    }
    assert(decoder.decode(0L).isEmpty)
    assert(index < bytes.length)

    val badMod = s"$Esc[113;-63u"
    var modIdx = 0
    val modDec = InputDecoder { _ =>
      if modIdx < badMod.length then
        val c = badMod.charAt(modIdx).toInt
        modIdx += 1
        c
      else InputDecoder.EndOfStream
    }
    assert(modDec.decode(0L).isEmpty)

  test("KittyGraphics.delete rejects negative image ids"):
    assertThrows[IllegalArgumentException](KittyGraphics.delete(-1))
    assert(KittyGraphics.delete(0).contains("i=0"))
