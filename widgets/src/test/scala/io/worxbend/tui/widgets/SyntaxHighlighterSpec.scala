package io.worxbend.tui.widgets

import org.scalatest.funsuite.AnyFunSuite

final class SyntaxHighlighterSpec extends AnyFunSuite:

  private val theme = SyntaxTheme()

  /** The (content, style) pair for the span that covers `substring`. */
  private def styleOf(line: io.worxbend.tui.core.Line, substring: String): io.worxbend.tui.core.Style =
    line.spans.find(_.content == substring).map(_.style).getOrElse(fail(s"no span '$substring' in $line"))

  test("Language.of maps names case-insensitively and falls back to Generic"):
    assert(Language.of("Scala") == Language.Scala)
    assert(Language.of("SH") == Language.Bash)
    assert(Language.of("json") == Language.Json)
    assert(Language.of("rust") == Language.Rust)
    assert(Language.of("RS") == Language.Rust)
    assert(Language.of("go") == Language.Go)
    assert(Language.of("golang") == Language.Go)
    assert(Language.of("java") == Language.Java)
    assert(Language.of("toml") == Language.Toml)
    assert(Language.of("unknownlang") == Language.Generic)
    assert(Language.of("") == Language.Generic)

  test("Scala: keywords, strings and call sites get distinct styles"):
    val line = SyntaxHighlighter.highlightLine("""val name = greet("hi")""", Language.Scala, theme)
    assert(styleOf(line, "val") == theme.keyword)
    assert(styleOf(line, "\"hi\"") == theme.string)
    assert(styleOf(line, "greet") == theme.function)

  test("Scala: a line comment styles the rest of the line"):
    val line    = SyntaxHighlighter.highlightLine("val x = 1 // note", Language.Scala, theme)
    val comment = line.spans.find(_.content.contains("// note")).getOrElse(fail("no comment span"))
    assert(comment.style == theme.comment)
    assert(styleOf(line, "1") == theme.number)

  test("numbers are only recognised at token boundaries, not inside identifiers"):
    val line = SyntaxHighlighter.highlightLine("val user2 = 42", Language.Scala, theme)
    assert(!line.spans.exists(s => s.content == "2" && s.style == theme.number)) // user2 stays one identifier
    assert(styleOf(line, "42") == theme.number)

  test("Bash: shell variables and single-quoted strings are highlighted"):
    val line = SyntaxHighlighter.highlightLine("echo '$HOME' $USER # done", Language.Bash, theme)
    assert(styleOf(line, "echo") == theme.keyword)
    assert(styleOf(line, "'$HOME'") == theme.string) // inside quotes stays a string
    assert(styleOf(line, "$USER") == theme.variable)

  test("JSON: literals and strings, no keyword coloring for bare words"):
    val line = SyntaxHighlighter.highlightLine("""{"on": true, "n": 3}""", Language.Json, theme)
    assert(styleOf(line, "true") == theme.keyword)
    assert(styleOf(line, "\"on\"") == theme.string)
    assert(styleOf(line, "3") == theme.number)

  test("Generic: strings and numbers only, everything else plain"):
    val line = SyntaxHighlighter.highlightLine("thing = \"x\" 7", Language.Generic, theme)
    assert(styleOf(line, "\"x\"") == theme.string)
    assert(styleOf(line, "7") == theme.number)
    assert(styleOf(line, "thing = ") == theme.default) // no keyword styling in generic mode

  test("Rust: keywords, macros, lifetimes, char literals, numbers, nested block comments and raw strings"):
    val code =
      """fn greet<'a>(s: &'a str) {
        |  /* outer /* inner */ still comment
        |  end */
        |  let raw = r#"line 1
        |  line 2"#;
        |  let ch = 'x';
        |  let n = 0xdead_beef + 42u32;
        |  println!("{}", helper(s));
        |}""".stripMargin
    val text = SyntaxHighlighter.highlight(code, Language.Rust, theme)
    assert(text.plainText == code)
    assert(styleOf(text.lines(0), "fn") == theme.keyword)
    assert(styleOf(text.lines(0), "'a") == theme.variable)
    assert(styleOf(text.lines(1), "/* outer /* inner */ still comment") == theme.comment)
    assert(styleOf(text.lines(2), "  end */") == theme.comment)
    assert(styleOf(text.lines(3), "r#\"line 1") == theme.string)
    assert(styleOf(text.lines(4), "  line 2\"#") == theme.string)
    assert(styleOf(text.lines(5), "'x'") == theme.string)
    assert(styleOf(text.lines(6), "0xdead_beef") == theme.number)
    assert(styleOf(text.lines(6), "42u32") == theme.number)
    assert(styleOf(text.lines(7), "println!") == theme.function)
    assert(styleOf(text.lines(7), "helper") == theme.function)

  test("Go: keywords, multiline raw strings, block comments, and hex numbers"):
    val code =
      """package main
        |/* block
        |comment */
        |func f() {
        |  s := `raw\
        |line`
        |  n := 0xFF
        |  defer f()
        |}""".stripMargin
    val text = SyntaxHighlighter.highlight(code, Language.Go, theme)
    assert(text.plainText == code)
    assert(styleOf(text.lines(0), "package") == theme.keyword)
    assert(text.lines(1).spans.forall(_.style == theme.comment))
    assert(text.lines(2).spans.head.style == theme.comment)
    assert(styleOf(text.lines(3), "func") == theme.keyword)
    assert(styleOf(text.lines(3), "f") == theme.function)
    assert(styleOf(text.lines(4), "`raw\\") == theme.string)
    assert(styleOf(text.lines(5), "line`") == theme.string)
    assert(styleOf(text.lines(6), "0xFF") == theme.number)
    assert(styleOf(text.lines(7), "defer") == theme.keyword)

  test("Java: keywords, text blocks, block comments, and hex numbers"):
    val tq   = "\"\"\""
    val code =
      s"""public sealed class App {
         |  /* javadoc
         |  line */
         |  String s = $tq
         |    hello "world"
         |    $tq;
         |  int mask = 0x1F;
         |}""".stripMargin
    val text = SyntaxHighlighter.highlight(code, Language.Java, theme)
    assert(text.plainText == code)
    assert(styleOf(text.lines(0), "sealed") == theme.keyword)
    assert(styleOf(text.lines(1), "/* javadoc") == theme.comment)
    assert(styleOf(text.lines(2), "  line */") == theme.comment)
    assert(styleOf(text.lines(3), tq) == theme.string)
    assert(text.lines(4).spans.forall(_.style == theme.string))
    assert(styleOf(text.lines(6), "0x1F") == theme.number)

  test("Toml: tables, keys, inline tables, multiline basic/literal strings, booleans, numbers, dates and comments"):
    val tq   = "\"\"\""
    val code =
      s"""# config
         |[package]
         |name = "glyphora"
         |enabled = true
         |count = 0x2a
         |ratio = 3.14
         |created = 2026-12-28T03:23:57Z
         |[[items]]
         |meta = { owner = "dev", rank = 1 }
         |basic = $tq
         |hello \\$tq world
         |$tq
         |lit = '''
         |raw \\ line
         |'''""".stripMargin
    val text = SyntaxHighlighter.highlight(code, Language.Toml, theme)
    assert(text.plainText == code)
    assert(styleOf(text.lines(0), "# config") == theme.comment)
    assert(styleOf(text.lines(1), "[package]") == theme.function)
    assert(styleOf(text.lines(2), "name") == theme.variable)
    assert(styleOf(text.lines(2), "\"glyphora\"") == theme.string)
    assert(styleOf(text.lines(3), "true") == theme.keyword)
    assert(styleOf(text.lines(4), "0x2a") == theme.number)
    assert(styleOf(text.lines(5), "3.14") == theme.number)
    assert(styleOf(text.lines(6), "2026-12-28T03:23:57Z") == theme.number)
    assert(styleOf(text.lines(7), "[[items]]") == theme.function)
    assert(styleOf(text.lines(8), "owner") == theme.variable)
    assert(styleOf(text.lines(8), "rank") == theme.variable)
    assert(styleOf(text.lines(9), tq) == theme.string)
    assert(text.lines(10).spans.forall(_.style == theme.string))
    assert(styleOf(text.lines(12), "'''") == theme.string)
    assert(text.lines(13).spans.forall(_.style == theme.string))
