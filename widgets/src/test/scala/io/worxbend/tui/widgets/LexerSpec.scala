package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Line, Span}
import io.worxbend.tui.testsupport.BufferAssertions.rendered
import io.worxbend.tui.testsupport.GoldenFrames

import org.scalatest.funsuite.AnyFunSuite

final class LexerSpec extends AnyFunSuite:

  private val theme = SyntaxTheme()

  /** A user-defined lexer: shouts every line in the keyword style. */
  private object Shout extends Lexer:
    val name: String                                          = "shout"
    val aliases: Set[String]                                  = Set("shout", "loud")
    def highlightLine(line: String, theme: SyntaxTheme): Line = Line(Seq(Span(line, theme.keyword)))

  test("a user-defined Lexer plugs into SyntaxHighlighter"):
    val text = SyntaxHighlighter.highlight("a\nb", Shout, theme)
    assert(text.lines.map(_.spans) == Seq(Seq(Span("a", theme.keyword)), Seq(Span("b", theme.keyword))))

  test("the built-in Language values are Lexers and keep their names"):
    val lexers: Seq[Lexer] = Seq(Language.Scala, Language.Json, Language.Bash, Language.Generic)
    assert(lexers.map(_.name) == Seq("scala", "json", "bash", "generic"))

  test("Lexer.forName resolves the built-in lexers by alias and reports unknown names as None"):
    assert(Lexer.forName("YAML").contains(Lexer.Yaml))
    assert(Lexer.forName("yml").contains(Lexer.Yaml))
    assert(Lexer.forName("sql").contains(Lexer.Sql))
    assert(Lexer.forName("md").contains(Lexer.Markdown))
    assert(Lexer.forName("diff").contains(Lexer.Diff))
    assert(Lexer.forName("patch").contains(Lexer.Diff))
    assert(Lexer.forName("ts").contains(Lexer.TypeScript))
    assert(Lexer.forName("py").contains(Lexer.Python))
    assert(Lexer.forName("scala").contains(Language.Scala))
    assert(Lexer.forName("rust").contains(Lexer.Rust))
    assert(Lexer.forName("rs").contains(Lexer.Rust))
    assert(Lexer.forName("go").contains(Lexer.Go))
    assert(Lexer.forName("golang").contains(Lexer.Go))
    assert(Lexer.forName("java").contains(Lexer.Java))
    assert(Lexer.forName("toml").contains(Lexer.Toml))
    assert(Lexer.forName("unknownlang").isEmpty)
    assert(Language.of("yaml") == Lexer.Yaml)

  test("a Markdown fence picks a user lexer from MarkdownOptions.lexers by its info string"):
    val options = MarkdownOptions(lexers = Lexer.builtIn :+ Shout)
    val text    = MarkdownParser.parse("```loud\nhey\n```", MarkdownTheme(), options, Int.MaxValue)
    assert(text.lines(1).spans == Seq(Span("hey", MarkdownTheme().syntax.keyword)))

  // ---- one styled golden per new lexer, over a representative snippet ----

  /** The frame a lexer's highlighting draws, after checking its spans concatenate back to the source — an editor maps
    * them onto its clusters, so a lexer that dropped or added a character would be painting the wrong cells.
    */
  private def highlighted(lexer: Lexer, snippet: String): io.worxbend.tui.core.Buffer =
    val text = SyntaxHighlighter.highlight(snippet, lexer, theme)
    assert(text.plainText == snippet)
    rendered(Paragraph(text), 60, text.lines.size)

  test("golden: Yaml highlights a representative snippet"):
    val snippet =
      """---
        |# deployment
        |name: "glyphora"
        |replicas: 3
        |enabled: true
        |tags:
        |  - &base tui
        |  - *base
        |script: |
        |  echo hi # not a key""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-yaml", highlighted(Lexer.Yaml, snippet))

  test("golden: Sql highlights a representative snippet"):
    val snippet =
      """-- active users
        |SELECT id, name FROM users
        |where active = true and age > 21
        |ORDER BY name LIMIT 'ten';""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-sql", highlighted(Lexer.Sql, snippet))

  test("golden: Markdown highlights a representative snippet"):
    val snippet =
      """# Title
        |> quoted
        |- [x] done with `code`
        |1. **bold** and [link](https://x.io)
        |```scala""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-markdown", highlighted(Lexer.Markdown, snippet))

  test("golden: Diff highlights a representative snippet"):
    val snippet =
      """diff --git a/a.txt b/a.txt
        |--- a/a.txt
        |+++ b/a.txt
        |@@ -1,2 +1,2 @@
        | context
        |-old line
        |+new line
        |\ No newline at end of file""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-diff", highlighted(Lexer.Diff, snippet))

  test("golden: TypeScript highlights a representative snippet"):
    val snippet =
      """// greet
        |export const greet = (name: string): void => {
        |  console.log(`hi ${name}`, 'x', 42)
        |}""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-typescript", highlighted(Lexer.TypeScript, snippet))

  test("golden: Python highlights a representative snippet"):
    val snippet =
      """# fib
        |def fib(n):
        |    return n if n < 2 else fib(n - 1) + fib(n - 2)
        |print(fib(10), "done", None)""".stripMargin
    GoldenFrames.assertMatchesStyled("lexer-python", highlighted(Lexer.Python, snippet))

  test("Diff colours + lines inserted and - lines deleted, and never mistakes a file header for either"):
    val lines =
      SyntaxHighlighter.highlight("--- a/x\n+++ b/x\n@@ -1 +1 @@\n-gone\n+added\n kept", Lexer.Diff, theme).lines
    assert(
      lines.map(_.spans.map(_.style)) == Seq(
        Seq(theme.keyword),
        Seq(theme.keyword),
        Seq(theme.function),
        Seq(theme.deleted),
        Seq(theme.inserted),
        Seq(theme.default),
      )
    )
    assert(theme.inserted.fg.contains(io.worxbend.tui.core.Color.Green))
    assert(theme.deleted.fg.contains(io.worxbend.tui.core.Color.Red))

  test("SQL keywords match in any case; YAML keys, literals and comments are told apart"):
    val sql  = SyntaxHighlighter.highlightLine("select X from t", Lexer.Sql, theme)
    assert(sql.spans.filter(_.style == theme.keyword).map(_.content) == Seq("select", "from"))
    val yaml = SyntaxHighlighter.highlightLine("on: yes # flag", Lexer.Yaml, theme)
    assert(
      yaml.spans.map(span => (span.content, span.style)) == Seq(
        ("on", theme.variable),
        (": ", theme.default),
        ("yes", theme.keyword),
        (" ", theme.default),
        ("# flag", theme.comment),
      )
    )

  test("a fenced yaml block in Markdown is highlighted with the YAML lexer"):
    val markdown = MarkdownTheme()
    val text     = MarkdownParser.parse("```yaml\nport: 8080\n```", markdown, MarkdownOptions(), Int.MaxValue)
    assert(text.lines(1) == Lexer.Yaml.highlightLine("port: 8080", markdown.syntax))
    assert(text.lines(1).spans.exists(span => span.content == "port" && span.style == markdown.syntax.variable))
    assert(text.lines(1).spans.exists(span => span.content == "8080" && span.style == markdown.syntax.number))

  test("Markdown: a link is found and every later `[` with no `](` after it stays plain"):
    val line = Lexer.Markdown.highlightLine("[doc](u) [[1,2],[3] [x](", theme)
    assert(
      line.spans.map(span => (span.content, span.style)) == Seq(
        ("[doc](u)", theme.variable),
        (" [[1,2],[3] [x](", theme.default),
      )
    )

  test("Markdown: a long line of unmatched `[` highlights as one plain span"):
    val brackets = "[" * 200000
    assert(Lexer.Markdown.highlightLine(brackets, theme).spans == Seq(Span(brackets, theme.default)))

  test("YAML: a flow sequence ending in a comment splits scalars at commas and stops the last at the comment"):
    val line = Lexer.Yaml.highlightLine("k: [1, a, 3] # c", theme)
    assert(
      line.spans.map(span => (span.content, span.style)) == Seq(
        ("k", theme.variable),
        (": [", theme.default),
        ("1", theme.number),
        (", a, ", theme.default),
        ("3", theme.number),
        ("] ", theme.default),
        ("# c", theme.comment),
      )
    )

  test("YAML: a long flow sequence with a trailing comment keeps every element a number"):
    val elements = 50000
    val line     = Lexer.Yaml.highlightLine((1 to elements).mkString("k: [", ", ", "] # end"), theme)
    assert(line.spans.count(_.style == theme.number) == elements)
    assert(line.spans.last == Span("# end", theme.comment))

  test("YAML: top-level and sequence-item flow collections highlight keys, numbers and literals"):
    val top  = Lexer.Yaml.highlightLine("{a: 1, b: true}", theme)
    assert(
      top.spans.map(span => (span.content, span.style)) == Seq(
        ("{", theme.default),
        ("a", theme.variable),
        (": ", theme.default),
        ("1", theme.number),
        (", ", theme.default),
        ("b", theme.variable),
        (": ", theme.default),
        ("true", theme.keyword),
        ("}", theme.default),
      )
    )
    val item = Lexer.Yaml.highlightLine("- {a: 1}", theme)
    assert(
      item.spans.map(span => (span.content, span.style)) == Seq(
        ("- {", theme.default),
        ("a", theme.variable),
        (": ", theme.default),
        ("1", theme.number),
        ("}", theme.default),
      )
    )
