package io.worxbend.tui.widgets

import io.worxbend.tui.core.{Buffer, Color, Measured, Rect, Style, Widget}

/** Styles for each Markdown construct; override individual entries to theme the view. */
final case class MarkdownTheme(
    heading1: Style = Style.Default.bold.withFg(Color.Cyan),
    heading2: Style = Style.Default.bold,
    heading3: Style = Style.Default.underline,
    strong: Style = Style.Default.bold,
    emphasis: Style = Style.Default.italic,
    code: Style = Style.Default.withFg(Color.Yellow),
    quote: Style = Style.Default.dim.italic,
    bullet: Style = Style.Default.withFg(Color.Cyan),
    link: Style = Style.Default.withFg(Color.Blue).underline,
    syntax: SyntaxTheme = SyntaxTheme(),
    tableHeader: Style = Style.Default.bold,
    tableBorder: Style = Style.Default.dim,
    taskDone: Style = Style.Default.withFg(Color.Green),
)

/** What a GFM table does with a cell wider than the column it was given once the table has been shrunk to the area. */
enum TableOverflow:
  /** The cell wraps onto further rows of the same table row, at word boundaries where it has them. */
  case Wrap

  /** The cell is cut to the column and ends in `…`. */
  case Truncate

/** Behaviour and glyph knobs for [[Markdown]]; `MarkdownOptions()` is exactly the document the bare constructor draws.
  *
  * @param tableOverflow
  *   what a too-wide table cell does — see [[TableOverflow]]
  * @param lexers
  *   the lexers a fenced code block's info string is resolved against, first match wins; a fence no lexer claims
  *   renders verbatim in the `code` style. Append your own [[Lexer]] to [[Lexer.builtIn]] to teach fences a language.
  * @param listIndent
  *   columns of indentation per nesting level of a list
  * @param bullets
  *   the unordered-list marker per nesting level, cycling when a list nests deeper than the sequence is long
  * @param taskDone
  *   the glyph a checked task item (`- [x]`) draws in place of its bullet
  * @param taskOpen
  *   the glyph an unchecked task item (`- [ ]`) draws in place of its bullet
  */
final case class MarkdownOptions(
    tableOverflow: TableOverflow = TableOverflow.Wrap,
    lexers: Seq[Lexer] = Lexer.builtIn,
    listIndent: Int = 2,
    bullets: Seq[String] = Seq("•", "◦", "▪"),
    taskDone: String = "☑",
    taskOpen: String = "☐",
)

/** Renders a pragmatic Markdown subset: `#`/`##`/`###`+ headings, `-`/`*`/`+` bullets and `1.` numbered items nested by
  * indentation, `- [ ]`/`- [x]` task items, GFM tables, `>` blockquotes, fenced code blocks, and inline `**strong**` /
  * `*emphasis*` / `` `code` ``.
  *
  * Inline `[label](url)` links render underlined with an OSC 8 target. Deliberately excluded: images and raw HTML —
  * this is a document *viewer* for help screens, READMEs and LLM output, not a rendering-complete engine. Prose always
  * wraps at the area width (cluster-safe) — there is no clipping mode, because a document that silently lost the
  * right-hand half of its sentences would not be a document viewer. A table is laid out to the area width: columns are
  * measured through `CharWidth` (so CJK and emoji cells align), the widest shrink first when the table does not fit,
  * and a cell wider than its column wraps or truncates per [[MarkdownOptions.tableOverflow]]. Code blocks render
  * verbatim, except that a fence whose info string names a lexer in [[MarkdownOptions.lexers]] (` ```yaml `) is
  * coloured through it.
  *
  * For text that is still arriving — an LLM's reply, token by token — render a [[MarkdownStream]] instead, which closes
  * the syntax a half-written document leaves open.
  */
final case class Markdown(
    source: String,
    theme: MarkdownTheme = MarkdownTheme(),
    options: MarkdownOptions = MarkdownOptions(),
) extends Widget
    with Measured:

  def render(area: Rect, buffer: Buffer): Unit =
    paragraphAt(area.width).render(area, buffer)

  /** The rows the rendered document occupies at `width`, wrapping included — measured off the very [[Paragraph]] that
    * `render` draws, so parsing and wrapping can only ever be counted the same way they are painted.
    */
  override def heightAt(width: Int): Option[Int] = paragraphAt(width).heightAt(width)

  private lazy val blocks: Vector[MarkdownBlock] = MarkdownParser.blocks(source, theme, options)

  private lazy val widthDependent: Boolean = blocks.exists:
    case _: MarkdownBlock.Table | _: MarkdownBlock.Item => true
    case _                                              => false

  // A document without tables or list items lays out the same at every width, so it keeps one paragraph; one with them
  // keeps the latest width's, the same one-entry memo `Paragraph` keeps for its own height.
  private var laidOut = Option.empty[(Int, Paragraph)]

  private def paragraphAt(width: Int): Paragraph = synchronized {
    val key = if widthDependent then width else -1
    laidOut match
      case Some((cachedWidth, paragraph)) if cachedWidth == key => paragraph
      case _                                                    =>
        val paragraph = Paragraph(MarkdownParser.layout(blocks, width, theme, options), overflow = Overflow.Wrap)
        laidOut = Some((key, paragraph))
        paragraph
  }
