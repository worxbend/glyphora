package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Buffer, Cell, Color, Position, Rect, Style, Widget}

/** Debug borders: with `GLYPHORA_DEBUG_LAYOUT=1` every container on the frame is outlined dimly and every child a `row`
  * or `column` laid out to zero cells is marked in red where it would have started — the cell just past the sibling
  * before it, or the container's first cell when it is the first child. A blank cell there shows a `•`; an occupied one
  * keeps its glyph and takes the red background.
  *
  * The outline never hides content: on a blank cell it draws a thin box glyph, on a cell that already shows something
  * it only dims that cell. It reads the host's [[NodeBounds]] for the frame just painted, so `TuiApp` turns bounds
  * recording on while it is enabled. A child that was not painted under any other kind of container — an inactive tab,
  * a scroll view's off-screen content — is deliberately not marked: not painting it is that container's job.
  *
  * '''Threads.''' Render-thread only; painted by `TuiApp` at the end of the frame it describes.
  */
private[dsl] object DebugLayout:

  /** The environment variable that switches it on. */
  val EnvVar: String = "GLYPHORA_DEBUG_LAYOUT"

  private val OutlineStyle: Style = Style.Default.dim
  private val ZeroStyle: Style    = Style.bg(Color.Red).withFg(Color.White).bold

  /** Whether `env` asks for debug borders: `1`, `true` or `yes`, in any case. */
  def enabled(env: Map[String, String]): Boolean =
    env.get(EnvVar).map(_.trim.toLowerCase(java.util.Locale.ROOT)).exists(Set("1", "true", "yes"))

  private final case class Family(parent: InspectedNode, visible: Rect, kids: Vector[InspectedNode])

  /** The overlay for `host`'s last frame, as a widget over the whole frame. */
  def overlay(host: ElementHost): Widget =
    (area, buffer) =>
      val all      = Inspector.nodes(host)
      val frame    = host.bounds.current
      val withKids = host.decoratedTree.fold(Vector.empty[Family])(tree => families(tree, all, frame))
      withKids.foreach(family => outline(buffer, family.visible.intersection(area)))
      withKids.foreach(family => markZeroSized(buffer, area, family))

  /** Each painted container with its visible bounds and direct children, pairing the decorated tree with the
    * inspector's flat walk.
    */
  private def families(
      tree: Element,
      all: Vector[InspectedNode],
      frame: NodeBoundsFrame,
  ): Vector[Family] =
    var next                                                 = 0
    def walk(node: Element): (InspectedNode, Vector[Family]) =
      node match
        case viewport: ScrollViewportElement => walk(viewport.inner)
        case _                               =>
          val self    = all(next)
          next += 1
          val visible = ElementTreeSnapshot.Unwrapped.of(node).boundsId.flatMap(frame.entry).map(_.visible)
          val walked  = node.children.toVector.map(walk)
          val own     = for
            vis <- visible
            if walked.nonEmpty && self.layout.isDefined
          yield Family(self, vis, walked.map(_._1))
          (self, own.toVector ++ walked.flatMap(_._2))
    walk(tree)._2

  private def markZeroSized(buffer: Buffer, area: Rect, family: Family): Unit =
    val parent     = family.parent
    val kids       = family.kids
    val horizontal = parent.node match
      case r: RowElement    => Some((true, math.max(0, r.spacing)))
      case c: ColumnElement => Some((false, math.max(0, c.spacing)))
      case _                => None
    val clip       = family.visible.intersection(area)
    for
      (across, spacing) <- horizontal
      rect              <- parent.layout
      if !clip.isEmpty
    do
      kids.indices.filter(kids(_).layout.isEmpty).foreach { index =>
        val previous = kids.take(index).flatMap(_.layout).lastOption
        val start    = previous.fold(Position(rect.x, rect.y))(prev =>
          if across then Position(prev.right + spacing, prev.y) else Position(prev.x, prev.bottom + spacing)
        )
        val clipped  =
          if across then start.x < clip.x || (start.x >= clip.right && rect.right > clip.right)
          else start.y < clip.y || (start.y >= clip.bottom && rect.bottom > clip.bottom)
        if !clipped then
          val clamped = Position(
            math.max(clip.x, math.min(start.x, clip.right - 1)),
            math.max(clip.y, math.min(start.y, clip.bottom - 1)),
          )
          if clip.contains(clamped) && rect.contains(clamped) then
            val at   = ownerOf(buffer, clamped.x, clamped.y)
            val cell = buffer.get(at)
            buffer.set(at, if cell.isBlank then Cell("•", ZeroStyle) else cell.copy(style = ZeroStyle))
      }

  /** The cell a mark at `(x, y)` lands on: the wide grapheme that owns the column when it is a continuation, which
    * reads as blank but must not be written — `Buffer.set` there would blank the grapheme the outline promises to keep.
    */
  private def ownerOf(buffer: Buffer, x: Int, y: Int): Position =
    if buffer.isContinuation(x, y) then Position(x - 1, y) else Position(x, y)

  /** A thin box on `rect`'s edge cells that are blank; the occupied ones are only dimmed. */
  private def outline(buffer: Buffer, rect: Rect): Unit =
    if rect.width >= 2 && rect.height >= 2 then
      def edge(x: Int, y: Int, glyph: String): Unit =
        val at   = ownerOf(buffer, x, y)
        val cell = buffer.get(at)
        if cell.isBlank then buffer.set(at, Cell(glyph, cell.style.patch(OutlineStyle)))
        else buffer.set(at, cell.copy(style = cell.style.patch(OutlineStyle)))
      for x <- rect.x + 1 until rect.right - 1 do
        edge(x, rect.y, "─")
        edge(x, rect.bottom - 1, "─")
      for y <- rect.y + 1 until rect.bottom - 1 do
        edge(rect.x, y, "│")
        edge(rect.right - 1, y, "│")
      edge(rect.x, rect.y, "┌")
      edge(rect.right - 1, rect.y, "┐")
      edge(rect.x, rect.bottom - 1, "└")
      edge(rect.right - 1, rect.bottom - 1, "┘")
