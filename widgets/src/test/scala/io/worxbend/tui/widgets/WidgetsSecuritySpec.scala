package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Line, Rect, Span, Style}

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

  test("MarkdownParser and MarkdownSanitizer stay linear on nested bracket links, repeated stars, and giant tables"):
    val nestedLink = ("[" * 25_000) + "](https://example.com)"
    val stars      = "**" * 20_000
    val spaced     = (" [" * 20_000) + "] "
    val start      = System.nanoTime()
    val _          = MarkdownParser.parse(nestedLink, MarkdownTheme(), MarkdownOptions(), 80)
    val _          = MarkdownSanitizer.sanitize(nestedLink)
    val _          = MarkdownSanitizer.sanitize(stars)
    val _          = MarkdownSanitizer.sanitize(spaced)
    val elapsedMs  = (System.nanoTime() - start) / 1_000_000L
    assert(elapsedMs < 3000L, s"Markdown linear regression took ${elapsedMs}ms")

    val cols       = 200
    val header     = (1 to cols).map(i => s"c$i").mkString("|", "|", "|")
    val align      = (1 to cols).map(_ => "-").mkString("|", "|", "|")
    val wrappedRow = "|" + ("a" * 500) + ("|" * cols)
    val tableStart = System.nanoTime()
    val rendered   = MarkdownParser.parse(
      s"$header\n$align\n$wrappedRow",
      MarkdownTheme(),
      MarkdownOptions(tableOverflow = TableOverflow.Wrap),
      80,
    )
    val tableMs    = (System.nanoTime() - tableStart) / 1_000_000L
    assert(rendered.lines.nonEmpty)
    assert(tableMs < 3000L, s"Wrapped wide Markdown table took ${tableMs}ms")

    val tooManyCols = "|" * (MarkdownParser.MaxTableColumns + 10)
    val tooAlign    = (1 to (MarkdownParser.MaxTableColumns + 9)).map(_ => "-").mkString("|", "|", "|")
    val hugeDoc     = s"$tooManyCols\n$tooAlign\n" + ("|\n" * 200)
    val capStart    = System.nanoTime()
    val _           = MarkdownParser.parse(hugeDoc, MarkdownTheme(), MarkdownOptions(), 80)
    assert((System.nanoTime() - capStart) / 1_000_000L < 3000L)

  test("Markdown and Link clear any pre-existing link style when rejecting an unsafe URL"):
    val unsafeTheme = MarkdownTheme(link = Style.Default.withLink("file:///etc/passwd"))
    val buffer      = Buffer(Rect(0, 0, 20, 1))
    Markdown("[click](javascript:alert(1))", theme = unsafeTheme).render(buffer.area, buffer)
    assert(buffer.get(0, 0).style.link.isEmpty)

    val linkBuf = Buffer(Rect(0, 0, 20, 1))
    Link("click", "javascript:alert(1)", style = Style.Default.withLink("file:///etc/passwd"))
      .render(linkBuf.area, linkBuf)
    assert(linkBuf.get(0, 0).style.link.isEmpty)

  test("TextArea, SearchHighlight, and Log conceal Modifiers.Hidden text from search and height reporting"):
    val areaState = TextAreaState("alpha\nsecret-token\nomega")
    val search    = SearchState()
    search.query = "secret"
    val area      = Rect(0, 0, 30, 4)
    val buffer    = Buffer(area)
    val widget    = TextArea(style = Style.Default.hidden)
    widget.render(area, buffer, areaState, search)
    assert(search.matches.isEmpty)
    assert(widget.heightAt(30, areaState) == 1)

    val hiddenBuf = Buffer(Rect(0, 0, 20, 1))
    hiddenBuf.setString(0, 0, "ok ", Style.Default)
    hiddenBuf.setString(3, 0, "secret", Style.Default.hidden)
    val glyphs    = SearchHighlight.glyphsIn(hiddenBuf, hiddenBuf.area)
    assert(SearchHighlight.find(glyphs, "secret").isEmpty)
    assert(SearchHighlight.find(glyphs, "ok").nonEmpty)

    val logState  = LogState()
    logState.append(Line(Seq(Span("ok ", Style.Default), Span("secret", Style.Default.hidden))))
    val logSearch = SearchState()
    logSearch.query = "secret"
    Log().render(Rect(0, 0, 20, 2), Buffer(Rect(0, 0, 20, 2)), logState, logSearch)
    assert(logSearch.matches.isEmpty)

  test("SearchHighlight.clusterMatches stays linear on repetitive queries and PasteStore bounds expansion"):
    val haystack  = Vector.fill(20_000)("a")
    val needle    = ("a" * 10_000) + "b"
    val start     = System.nanoTime()
    val matches   = SearchHighlight.clusterMatches(haystack, needle)
    val elapsedMs = (System.nanoTime() - start) / 1_000_000L
    assert(matches.isEmpty)
    assert(elapsedMs < 1000L, s"SearchHighlight took ${elapsedMs}ms on repetitive query")

    val store       = PasteStore()
    val payload     = "x" * 200_000
    val placeholder = store.add("[Pasted 200k]", payload)
    val expanded    = store.expand(placeholder * 100)
    assert(expanded.length <= PasteStore.MaxExpandedChars + placeholder.length * 100)
