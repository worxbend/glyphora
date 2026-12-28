package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Color, Modifiers}
import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.testsupport.Pilot
import io.worxbend.tui.widgets.BorderType

import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.Files

final class StylesheetSpec extends AnyFunSuite:

  test("empty stylesheet returns ResolvedStyle.Empty without matching"):
    val empty  = Stylesheet.Empty
    assert(empty.isEmpty)
    assert(empty.ruleCount == 0)
    assert(empty.resolve("button", Some("ok"), Set("primary"), Seq.empty, SelectorState.None) eq ResolvedStyle.Empty)
    val parsed = Stylesheet.parse("  /* only comments */\n // and line comments\n").getOrElse(fail("parse failed"))
    assert(parsed.isEmpty)
    assert(parsed.resolve("text", None, Set.empty, Seq.empty, SelectorState.None) eq ResolvedStyle.Empty)

  test("supports variables, nested substitution, and both comment styles"):
    val css   =
      """/* theme tokens */
        |$accent: #88c0d0; // nord frost
        |$bg: #2e3440;
        |$panel-tint: $accent 0.25;
        |panel.card {
        |  frame-fg: $accent;
        |  frame-bg: $bg;
        |  border: rounded;
        |  tint: $panel-tint;
        |  opacity: 0.8;
        |}
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)
    assert(!sheet.isEmpty)
    assert(sheet.ruleCount == 1)
    val res   = sheet.resolve("panel", None, Set("card"), Seq.empty, SelectorState.None)
    assert(res.frameStyle.fg.contains(Color.Rgb(0x88, 0xc0, 0xd0)))
    assert(res.frameStyle.bg.contains(Color.Rgb(0x2e, 0x34, 0x40)))
    assert(res.borderType.contains(BorderType.Rounded))
    assert(res.opacity.contains(0.8))
    assert(res.tint.contains((Color.Rgb(0x88, 0xc0, 0xd0), 0.25)))

  test("rejects direct and indirect variable cycles and undefined references"):
    val direct = Stylesheet.parse("$a: $a;\ntext { fg: $a; }")
    assert(direct.left.exists(_.exists(_.message.contains("cyclic variable reference"))))

    val indirect = Stylesheet.parse("$a: $b;\n$b: $c;\n$c: $a;\ntext { fg: $a; }")
    assert(indirect.left.exists(_.exists(_.message.contains("cyclic variable reference"))))

    val undefined = Stylesheet.parse("text { fg: $missing; }")
    assert(undefined.left.exists(_.exists(_.message.contains("undefined variable"))))

  test("orders rules by specificity (id, class/pseudo, type, source order)"):
    val css   =
      """* { fg: white; dim: true; }
        |button { fg: blue; bold: false; }
        |.primary { fg: cyan; italic: true; }
        |button.primary { fg: green; }
        |#submit { fg: magenta; underline: true; }
        |button.primary:focus { fg: yellow; reverse: true; }
        |button#submit { fg: red; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)

    val plain = sheet.resolve("button", None, Set.empty, Seq.empty, SelectorState.None)
    assert(plain.style.fg.contains(Color.Blue))
    assert(plain.style.clearedModifiers.hasAny(Modifiers.Bold))
    assert(plain.style.modifiers.hasAny(Modifiers.Dim))

    val primary = sheet.resolve("button", None, Set("primary"), Seq.empty, SelectorState.None)
    assert(primary.style.fg.contains(Color.Green))
    assert(primary.style.modifiers.hasAny(Modifiers.Italic))

    val primaryFocused = sheet.resolve("button", None, Set("primary"), Seq.empty, SelectorState(focused = true))
    assert(primaryFocused.style.fg.contains(Color.Yellow))
    assert(primaryFocused.style.modifiers.hasAny(Modifiers.Reverse))

    val submit = sheet.resolve("button", Some("submit"), Set("primary"), Seq.empty, SelectorState(focused = true))
    assert(submit.style.fg.contains(Color.Red))
    assert(submit.style.modifiers.hasAny(Modifiers.Underline))

  test("later rule with equal specificity wins"):
    val css   =
      """button.cta { fg: red; bold: true; }
        |button.cta { fg: green; bold: false; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)
    val res   = sheet.resolve("button", None, Set("cta"), Seq.empty, SelectorState.None)
    assert(res.style.fg.contains(Color.Green))
    assert(!res.style.modifiers.hasAny(Modifiers.Bold))
    assert(res.style.clearedModifiers.hasAny(Modifiers.Bold))

  test("matches descendant combinators and pseudo-classes"):
    val css   =
      """#sidebar button { fg: cyan; }
        |#sidebar .group button.danger:hover { fg: red; bold: true; }
        |panel:disabled button { dim: true; }
        |button:pressed { bg: blue; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)
    assert(sheet.hasHoverRule)
    assert(sheet.hasPressedRule)

    val sidebarAncestors = Seq(AncestorMeta("column", id = Some("sidebar")))
    assert(
      sheet.resolve("button", None, Set.empty, sidebarAncestors, SelectorState.None).style.fg.contains(Color.Cyan)
    )
    assert(sheet.resolve("button", None, Set.empty, Seq.empty, SelectorState.None).style.fg.isEmpty)

    val nested  = Seq(
      AncestorMeta("column", id = Some("sidebar")),
      AncestorMeta("panel", classes = Set("group"), state = SelectorState(disabled = true)),
    )
    val hovered = sheet.resolve("button", None, Set("danger"), nested, SelectorState(hovered = true, pressed = true))
    assert(hovered.style.fg.contains(Color.Red))
    assert(hovered.style.bg.contains(Color.Blue))
    assert(hovered.style.modifiers.hasAny(Modifiers.Bold))
    assert(hovered.style.modifiers.hasAny(Modifiers.Dim))

  test("parses all bounded properties and reports malformed diagnostics with line numbers"):
    val good   =
      """text.all {
        |  fg: #00ff00;
        |  bg: black;
        |  bold: true;
        |  dim: false;
        |  italic: true;
        |  underline: true;
        |  reverse: false;
        |  crossed-out: true;
        |  border: light-double-dashed;
        |  frame-fg: yellow;
        |  frame-bg: blue;
        |  opacity: 0.5;
        |  tint: red 0.2;
        |}
        |""".stripMargin
    val parsed = Stylesheet.parse(good).fold(err => fail(err.mkString("\n")), identity)
    val res    = parsed.resolve("text", None, Set("all"), Seq.empty, SelectorState.None)
    assert(res.style.fg.contains(Color.Rgb(0, 255, 0)))
    assert(res.style.bg.contains(Color.Black))
    assert(res.style.modifiers.hasAll(Modifiers.Bold | Modifiers.Italic | Modifiers.Underline | Modifiers.CrossedOut))
    assert(res.style.clearedModifiers.hasAll(Modifiers.Dim | Modifiers.Reverse))
    assert(res.borderType.contains(BorderType.LightDoubleDashed))
    assert(res.frameStyle.fg.contains(Color.Yellow))
    assert(res.frameStyle.bg.contains(Color.Blue))
    assert(res.opacity.contains(0.5))
    assert(res.tint.contains((Color.Red, 0.2)))

    val bad  =
      """text {
        |  bogus: red;
        |  opacity: 1.5;
        |  border: nope;
        |  bold: maybe;
        |  tint: red;
        |}
        |""".stripMargin
    val errs = Stylesheet.parse(bad).left.getOrElse(fail("expected parse errors"))
    assert(errs.exists(e => e.line == 2 && e.message.contains("unknown property")))
    assert(errs.exists(e => e.line == 3 && e.message.contains("opacity")))
    assert(errs.exists(e => e.line == 4 && e.message.contains("border")))
    assert(errs.exists(e => e.line == 5 && e.message.contains("bold")))
    assert(errs.exists(e => e.line == 6 && e.message.contains("tint")))

    assert(
      Stylesheet.parse("button:unknown { fg: red; }").left.exists(_.exists(_.message.contains("unknown pseudo-class")))
    )
    assert(Stylesheet.parse("/* unclosed").left.exists(_.exists(_.message.contains("unterminated"))))
    assert(Stylesheet.parse("button { fg: red ").left.exists(_.exists(_.message.contains("unterminated"))))

  test("enforces DoS bounds on input size, rules, and selector parts"):
    val oversized = "a" * (Stylesheet.MaxInputBytes + 1)
    assert(Stylesheet.parse(oversized).left.exists(_.exists(_.message.contains("maximum size"))))

    val tooManyRules = (0 to Stylesheet.MaxRules).map(i => s".c$i { fg: red; }").mkString("\n")
    assert(Stylesheet.parse(tooManyRules).left.exists(_.exists(_.message.contains("maximum of"))))

    val tooDeep = (0 to Stylesheet.MaxSelectorParts).map(i => s"p$i").mkString(" ") + " { fg: red; }"
    assert(Stylesheet.parse(tooDeep).left.exists(_.exists(_.message.contains("parts"))))

    val deepVars = new StringBuilder
    deepVars.append("$v0: red;\n")
    var idx      = 1
    while idx <= Stylesheet.MaxVariableExpansionDepth + 2 do
      deepVars.append(s"$$v$idx: $$v${idx - 1};\n")
      idx += 1
    deepVars.append(s"text { fg: $$v${Stylesheet.MaxVariableExpansionDepth + 2}; }")
    assert(Stylesheet.parse(deepVars.toString).left.exists(_.exists(_.message.contains("depth"))))

  test("fromFile rejects symlinks and oversized files"):
    val dir  = Files.createTempDirectory("glyphora-css-sec")
    val file = dir.resolve("app.tcss")
    val link = dir.resolve("link.tcss")
    try
      Files.writeString(file, "text { fg: green; }\n")
      assert(Stylesheet.fromFile(file).isRight)
      val _ = Files.createSymbolicLink(link, file)
      assert(Stylesheet.fromFile(link).left.exists(_.exists(_.message.contains("symlink"))))
      Files.write(file, Array.fill[Byte](Stylesheet.MaxFileBytes + 1)(' '))
      assert(Stylesheet.fromFile(file).left.exists(_.exists(_.message.contains("maximum size"))))
    finally
      val _ = Files.deleteIfExists(link)
      val _ = Files.deleteIfExists(file)
      val _ = Files.deleteIfExists(dir)

  test("TuiApp.stylesheet applies rules beneath inline fluent builders via Pilot"):
    val sheet = Stylesheet
      .parse(
        """panel.box {
          |  border: rounded;
          |  frame-fg: cyan;
          |}
          |#sidebar button {
          |  fg: green;
          |}
          |button.override {
          |  fg: magenta;
          |}
          |button:focus {
          |  bg: blue;
          |}
          |text.note {
          |  fg: yellow;
          |  bold: true;
          |}
          |""".stripMargin
      )
      .fold(err => fail(err.mkString("\n")), identity)

    val app = new TuiApp:
      override def theme: Theme                   = Theme.Dark
      override def stylesheet: Option[Stylesheet] = Some(sheet)

      def view(using ReactiveScope, Theme): Element =
        column(
          panel("Box")(
            text("Note").classes("note")
          ).classes("box").length(3),
          column(
            button("One")(()).autofocus,
            button("Two")(()).classes("override").fg(Color.Red),
          ).id("sidebar"),
        )

    Pilot.using(Size(30, 8))(app.runWith(_)) { pilot =>
      pilot.waitForIdle()
      assert(pilot.cellAt(0, 0).symbol == "╭", s"expected rounded border, got ${pilot.cellAt(0, 0).symbol}")
      assert(pilot.cellAt(0, 0).style.fg.contains(Color.Cyan))
      assert(pilot.cellAt(1, 1).symbol == "N")
      assert(pilot.cellAt(1, 1).style.fg.contains(Color.Yellow))
      assert(pilot.cellAt(1, 1).style.modifiers.hasAny(Modifiers.Bold))

      // Button "One" is focused inside #sidebar -> fg green, bg blue
      val onePos = (0 until 8)
        .flatMap(y => (0 until 30).map(x => (x, y)))
        .find((x, y) => pilot.cellAt(x, y).symbol == "O")
        .getOrElse(fail(s"Button One not found:\n${pilot.screenText}"))
      assert(pilot.cellAt(onePos._1, onePos._2).style.fg.contains(Color.Green))
      assert(pilot.cellAt(onePos._1, onePos._2).style.bg.contains(Color.Blue))

      // Button "Two" has inline .fg(Color.Red), which must win over stylesheet magenta
      val twoPos = (0 until 8)
        .flatMap(y => (0 until 30).map(x => (x, y)))
        .find((x, y) => pilot.cellAt(x, y).symbol == "T")
        .getOrElse(fail(s"Button Two not found:\n${pilot.screenText}"))
      assert(pilot.cellAt(twoPos._1, twoPos._2).style.fg.contains(Color.Red))
    }

  test("non-matching resolve returns ResolvedStyle.Empty by reference and single match skips merging"):
    val css   =
      """button.cta { fg: green; bold: false; border: rounded; opacity: 0.75; }
        |#sidebar panel text { fg: yellow; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)

    // No match in a non-empty stylesheet must return the shared Empty instance.
    assert(sheet.resolve("label", None, Set("plain"), Seq.empty, SelectorState.None) eq ResolvedStyle.Empty)
    // Descendant rule deeper than ancestor stack also returns Empty.
    assert(
      sheet.resolve("text", None, Set.empty, Seq(AncestorMeta("panel")), SelectorState.None) eq ResolvedStyle.Empty
    )

    // Single matching rule preserves all properties including cleared modifiers.
    val single = sheet.resolve("button", None, Set("cta"), Seq.empty, SelectorState.None)
    assert(single.style.fg.contains(Color.Green))
    assert(single.style.clearedModifiers.hasAny(Modifiers.Bold))
    assert(single.borderType.contains(BorderType.Rounded))
    assert(single.opacity.contains(0.75))

  test("case-insensitive resolution deduplicates mixed-case classes and caches AncestorMeta normalization"):
    val css   =
      """#SIDEBAR .Panel .CTA { fg: magenta; }
        |Button.cta { fg: green; bold: true; }
        |Button.cta.primary { bg: blue; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)

    val sidebar = AncestorMeta("Column", id = Some("Sidebar"))
    val group   = AncestorMeta("Row", classes = Set("Panel", "panel"))
    assert(sidebar.elementType == "Column")
    assert(sidebar.id.contains("Sidebar"))
    assert(group.classes == Set("Panel", "panel"))
    assert(sidebar.normalizedType == "column")
    assert(sidebar.normalizedId.contains("sidebar"))
    assert(group.normalizedClasses == Set("panel"))
    assert(group == AncestorMeta("Row", classes = Set("Panel", "panel")))

    // Duplicate mixed-case classes must resolve cleanly without double-applying rules.
    val resolved =
      sheet.resolve("BUTTON", None, Set("CTA", "cta", "Primary"), Seq(sidebar, group), SelectorState.None)
    assert(resolved.style.fg.contains(Color.Magenta))
    assert(resolved.style.bg.contains(Color.Blue))
    assert(resolved.style.modifiers.hasAny(Modifiers.Bold))

  test("multi-bucket cascade merges id, multi-class, type, and universal rules in exact specificity order"):
    val css   =
      """* { fg: white; bg: black; }
        |button { fg: blue; dim: true; }
        |.alpha { fg: cyan; italic: true; }
        |.beta { fg: yellow; }
        |button.alpha.beta { bg: green; }
        |#go { fg: red; bold: true; }
        |button#go { underline: true; }
        |""".stripMargin
    val sheet = Stylesheet.parse(css).fold(err => fail(err.mkString("\n")), identity)

    val res = sheet.resolve("button", Some("go"), Set("alpha", "beta"), Seq.empty, SelectorState.None)
    assert(res.style.fg.contains(Color.Red))
    assert(res.style.bg.contains(Color.Green))
    assert(res.style.modifiers.hasAll(Modifiers.Bold | Modifiers.Italic | Modifiers.Dim | Modifiers.Underline))
