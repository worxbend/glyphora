package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Rect, Style}

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Path

/** Security hardening regressions for `tui-widgets`: URI scheme filtering, linear Markdown/table layout, ImageIO size
  * bounds, hidden TextArea concealment, and iterative directory tree walks.
  */
final class WidgetsSecuritySpec extends AnyFunSuite:

  test("Markdown and Link drop non-allowlisted URI schemes from OSC 8 hyperlinks"):
    val hostile =
      "[click](javascript:alert(1)) [local](file:///etc/passwd) [smb](smb://host/share) [ok](https://example.com) [mail](mailto:a@b.example)"
    val buffer  = Buffer(Rect(0, 0, 80, 1))
    Markdown(hostile).render(buffer.area, buffer)
    val links   = (0 until 80).flatMap(x => buffer.get(x, 0).style.link).distinct
    assert(links == Seq("https://example.com", "mailto:a@b.example"))

    val linkBuf = Buffer(Rect(0, 0, 20, 1))
    Link("click", "file:///etc/passwd").render(linkBuf.area, linkBuf)
    assert(linkBuf.get(0, 0).style.link.isEmpty)
    assert(linkBuf.get(0, 0).symbol == "c")

  test("MarkdownParser and MarkdownSanitizer stay linear on pathological repeated brackets and wide tables"):
    val brackets  = "[" * 25_000
    val start     = System.nanoTime()
    val _         = MarkdownParser.parse(brackets, MarkdownTheme(), MarkdownOptions(), 80)
    val _         = MarkdownSanitizer.sanitize(brackets)
    val elapsedMs = (System.nanoTime() - start) / 1_000_000L
    assert(elapsedMs < 5000L, s"Markdown bracket scan took ${elapsedMs}ms")

    val cols       = 60
    val header     = (1 to cols).map(i => s"col$i").mkString("| ", " | ", " |")
    val align      = (1 to cols).map(_ => "---").mkString("| ", " | ", " |")
    val row        = (1 to cols).map(_ => "x" * 5_000).mkString("| ", " | ", " |")
    val tableStart = System.nanoTime()
    val rendered   = MarkdownParser.parse(
      s"$header\n$align\n$row",
      MarkdownTheme(),
      MarkdownOptions(tableOverflow = TableOverflow.Truncate),
      80,
    )
    val tableMs    = (System.nanoTime() - tableStart) / 1_000_000L
    assert(rendered.lines.nonEmpty)
    assert(tableMs < 5000L, s"Wide table shrinking took ${tableMs}ms")

  test("ImageIoLoader rejects payloads exceeding MaxInputBytes"):
    val oversized = new Array[Byte](ImageIoLoader.MaxInputBytes + 1)
    assert(ImageIoLoader.fromBytes(oversized).isLeft)

  test("TextArea with Modifiers.Hidden paints spaces only and reports no caret"):
    val state  = TextAreaState("top-secret\nline-two")
    val area   = Rect(0, 0, 20, 3)
    val buffer = Buffer(area)
    val widget = TextArea(style = Style.Default.hidden)
    widget.render(area, buffer, state)
    assert(!buffer.toString.contains("top-secret"))
    assert(!buffer.toString.contains("line-two"))
    assert(widget.caretAt(area, state).isEmpty)

  test("DirectoryTreeState walks deeply nested expanded trees without StackOverflowError"):
    val depth   = 5000
    val paths   = (0 to depth).map(i => Path.of(s"/d$i"))
    val state   = DirectoryTreeState(paths.head)
    var i       = 0
    while i < depth do
      val parent  = paths(i)
      val child   = paths(i + 1)
      val request = state.beginLoad(parent)
      val listing = DirectoryListing(parent, parent, Vector(DirectoryEntry(child, isDirectory = true, child)))
      assert(state.install(request, Right(listing)))
      state.expanded += child
      i += 1
    val visible = state.visibleEntries()
    assert(visible.size == depth)
