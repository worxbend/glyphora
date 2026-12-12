package io.worxbend.tui.widgets

import java.util.Locale

import io.worxbend.tui.core.{Alignment, Buffer, Cell, CharWidth, Constraint, Rect, Style, Widget}

/** How a [[Dataset]]'s points are drawn.
  *
  *   - `Line` joins consecutive points with segments.
  *   - `Scatter` plots each point on its own, with nothing between them.
  *   - `Bar` drops an upright bar from each point to the dataset's `fillToY` baseline, which reads as a magnitude per
  *     sample rather than as a trend.
  *   - `Area` is `Line` with everything between the line and the baseline filled in, for a series whose *size* matters
  *     as much as its shape — a stack of them shows one series swamping another at a glance.
  *
  * `Line` and `Area` follow the points in the order the dataset lists them — they do not sort by x, so an unsorted
  * series draws as a zig-zag rather than a function plot.
  */
enum GraphType:
  case Line, Scatter, Bar, Area

/** One plotted series: points in world coordinates, drawn the way `graphType` says.
  *
  * `fillToY` is the baseline the `Bar` and `Area` graph types measure from, in the data's own units. It defaults to
  * zero, which is what a count or a rate is measured against; set it when the meaningful floor is elsewhere — a
  * temperature series against 20.0, say — so the filled region shows the departure from that level rather than from an
  * origin the reader does not care about. The other graph types ignore it.
  *
  * `resolution` and `marker` override the chart-wide pair for this one series; `None`, the default, means "whatever the
  * chart says". That is how a braille line and a cell-resolution scatter share one plot, a difference colour alone
  * cannot make on a monochrome terminal. Series that end up with the same pair are drawn together in one pass; series
  * with different pairs are drawn in separate passes, in the order those pairs first appear in `datasets`, so where two
  * groups claim the same cell the later one wins. That order is fixed rather than left to a hash, because two runs of
  * the same chart disagreeing about which series is on top would be a frame nobody could pin down.
  */
final case class Dataset(
    name: String,
    points: Seq[(Double, Double)],
    graphType: GraphType = GraphType.Line,
    fillToY: Double = 0.0,
    resolution: Option[CanvasResolution] = None,
    style: Style = Style.Default,
    marker: Option[String] = None,
)

/** Everything about a [[Chart]] that is not its data or its world bounds: how the axes, labels, legend and titles are
  * drawn.
  *
  * Bundled rather than listed on [[Chart]] itself because the list had grown to thirteen optional knobs — past the
  * point where a positional call site says what it means. Every field keeps the default it had as a `Chart` constructor
  * parameter, so `ChartOptions()` is the chart 0.14.0 drew by default.
  *
  * @param axisStyle
  *   the style of the two axis rules, the bound labels, the axis titles and the x-label row
  * @param marker
  *   the marker datasets are plotted with at [[CanvasResolution.Cell]]; a dataset may override it — see [[Dataset]]
  * @param resolution
  *   the drawing resolution datasets are plotted at; a dataset may override it — see [[Dataset]]
  * @param showLabels
  *   whether the two y bounds are printed in a gutter reserved to the *left* of the vertical axis
  * @param labelAlignment
  *   where a label sits inside that gutter: `Right` (the default) presses it against the axis line, `Left` against the
  *   frame, `Center` between the two
  * @param showLegend
  *   whether the plot's top-right corner carries a key with one entry per named dataset
  * @param hiddenLegendConstraints
  *   `(horizontal, vertical)` limits the legend must satisfy or the whole key is dropped. The default allows it a
  *   quarter of the plot in either direction, so a chart that shrinks loses its key and keeps its data. See
  *   [[LegendConstraints]]
  * @param legendMarker
  *   the glyph each legend entry starts with
  * @param xTitle
  *   names what the horizontal axis measures, right-aligned on a row taken from below the axis
  * @param yTitle
  *   names what the vertical axis measures, on a row taken from above the plot
  * @param xLabels
  *   labels spread across the horizontal axis — timestamps, dates, category names — on a row under it; see [[Chart]]
  * @param yLabels
  *   labels spread bottom-to-top along the vertical axis, replacing the two numbers `showLabels` prints; see [[Chart]]
  */
final case class ChartOptions(
    axisStyle: Style = Style.Default,
    marker: String = Marker.Dot,
    resolution: CanvasResolution = CanvasResolution.Cell,
    showLabels: Boolean = false,
    labelAlignment: Alignment = Alignment.Right,
    showLegend: Boolean = false,
    hiddenLegendConstraints: LegendConstraints = LegendConstraints(Constraint.Ratio(1, 4), Constraint.Ratio(1, 4)),
    legendMarker: String = "■",
    xTitle: Option[String] = None,
    yTitle: Option[String] = None,
    xLabels: Seq[String] = Seq.empty,
    yLabels: Seq[String] = Seq.empty,
)

/** The two limits a [[Chart]] legend must satisfy before it is drawn: how much of the plot's width `horizontal` and
  * height `vertical` it may claim. A named pair, because `(Constraint, Constraint)` says nothing about which limit is
  * which — the same tuple shape serves this module for other paired values — and a function handed the wrong one
  * compiles fine. Mirrors [[Bounds]], the same idea over the chart's world range.
  */
final case class LegendConstraints(horizontal: Constraint, vertical: Constraint)

object LegendConstraints:

  /** The same limits read from a `(horizontal, vertical)` tuple — the shape this type replaces. */
  def of(pair: (Constraint, Constraint)): LegendConstraints = LegendConstraints(pair._1, pair._2)

/** An x/y chart with drawn axes; the plot region is a [[Canvas]] over the datasets' shapes.
  *
  * With `options.showLabels` the two y bounds are printed in a gutter reserved to the *left* of the vertical axis, and
  * the axis moves right by the width of the widest of them. Before that gutter existed the labels were written at the
  * first plot column, so a four-digit bound painted over the leftmost points of every series; now the numbers and the
  * data never share a cell. `options.labelAlignment` places a label inside that gutter: `Right` (the default) presses
  * it against the axis line, `Left` against the frame, `Center` between the two.
  *
  * With `options.showLegend` the plot's top-right corner carries a key: one entry per dataset with a non-empty `name`,
  * each drawn in that dataset's own style, so several series in one plot can be told apart by more than colour alone.
  * The key is drawn over the plot, so it costs the data no space — but only while it stays small:
  * `options.hiddenLegendConstraints` carries `(horizontal, vertical)` limits and the whole key is dropped unless it
  * satisfies both. The default allows it a quarter of the plot in either direction, so a chart that shrinks loses its
  * key and keeps its data.
  *
  * `options.xTitle` and `options.yTitle` name what the axes measure — the units a plotted series otherwise leaves the
  * reader to guess. Each takes a row of its own: the y title on the row above the plot, starting at the axis column,
  * and the x title on the row below the axis, right-aligned at the axis's far end. The rows are *taken from* the plot
  * rather than written over it, so a title can never cover a point.
  *
  * `options.xLabels` names positions along the horizontal axis — timestamps, dates, category names — on a row taken
  * from the plot just under the axis, above the x title if there is one. They are spread across the plot's columns
  * rather than placed at data coordinates: the first sits at the left end of the axis, the last at the right end, and
  * any in between are centred on their own even share of the width. Three labels therefore read as start, middle and
  * end of the range, which is what the two y bounds already do for the vertical axis. A label that does not fit, or
  * that would touch the label before it, is left out rather than truncated into a different-looking number.
  *
  * `options.yLabels` does the same for the vertical axis, and where it is non-empty it replaces the pair of numbers
  * `options.showLabels` prints rather than adding to them: an axis with two descriptions of itself has none. The labels
  * are spread bottom-to-top — the first sits on the axis's own row, the last on the top row of the plot, and any in
  * between fall on their own even share of the rows — and each is right-aligned against the vertical rule inside the
  * same gutter `showLabels` uses, which grows to the widest of them. A label that would not leave at least two columns
  * of plot is dropped along with the gutter, so a chart in a narrow pane stays a chart rather than becoming a column of
  * numbers.
  */
final case class Chart(
    datasets: Seq[Dataset],
    xBounds: Bounds,
    yBounds: Bounds,
    options: ChartOptions = ChartOptions(),
) extends Widget:

  def render(area: Rect, buffer: Buffer): Unit =
    // one row for the axis, plus one for each title present and one more for the x labels when there are any: below
    // that there is no plot left to draw
    val labelRows = if options.xLabels.isEmpty then 0 else 1
    val titleRows = options.xTitle.size + options.yTitle.size + labelRows
    if area.width >= 3 && area.height >= 3 + titleRows then
      // Explicit labels win over the two auto-formatted bounds: `showLabels` is the shorthand for "label the axis
      // with its own range", and a caller who has said what the rows mean has answered that already.
      val yLabelPlan = yAxisLabels
      val gutter     = labelGutter(area, yLabelPlan.allLabels)
      val axisX      = area.x + gutter
      val plotTop    = area.y + options.yTitle.size
      val axisRow    = area.bottom - 1 - options.xTitle.size - labelRows
      drawAxes(axisX, plotTop, axisRow, area.right, buffer)
      val plotArea   = Rect(axisX + 1, plotTop, area.width - gutter - 1, axisRow - plotTop)
      // One canvas pass per distinct (resolution, marker) pair, in the order those pairs first appear, so a chart
      // whose datasets override nothing is still exactly one pass drawing exactly the frame it always drew.
      groupedBySurface.foreach { case ((groupResolution, groupMarker), group) =>
        Canvas(xBounds, yBounds, group.map(shapeOf), marker = groupMarker, resolution = groupResolution)
          .render(plotArea, buffer)
      }
      if gutter > 0 then drawYAxisLabels(yLabelPlan, buffer, area.x, gutter, plotTop, axisRow)
      if options.showLegend then drawLegend(plotArea, buffer)
      if labelRows > 0 then drawXLabels(buffer, axisX + 1, area.right, axisRow + 1)
      drawTitles(buffer, area, axisX)

  /** The drawing surface `dataset` ends up on: its own overrides where it has them, the chart's pair where it does not.
    */
  private def surfaceOf(dataset: Dataset): (CanvasResolution, String) =
    (dataset.resolution.getOrElse(options.resolution), dataset.marker.getOrElse(options.marker))

  /** The shape that draws `dataset` the way its `graphType` asks. */
  private def shapeOf(dataset: Dataset): Shape =
    dataset.graphType match
      case GraphType.Line                               => Shape.Polyline(dataset.points, dataset.style)
      case GraphType.Scatter                            => Shape.Points(dataset.points, dataset.style)
      case GraphType.Bar                                => Shape.Bars(dataset.points, dataset.fillToY, dataset.style)
      // a span needs two ends, so a one-point series has nothing to fill; it still deserves its single bar,
      // which is what the reader sees on the first tick of a live series
      case GraphType.Area if dataset.points.sizeIs == 1 =>
        Shape.Bars(dataset.points, dataset.fillToY, dataset.style)
      case GraphType.Area => Shape.FilledPolyline(dataset.points, dataset.fillToY, dataset.style)

  /** The datasets bundled by the surface they draw on, in the order those surfaces first appear in `datasets`.
    *
    * A `groupBy` would be shorter and wrong: its result is a `Map`, whose iteration order is a hash order, and the
    * order decides which series overdraws which where two of them claim the same cell. A frame that changes between
    * runs of the same program would make every golden-frame test of a multi-surface chart flaky. Charts carry a handful
    * of datasets, so the linear scan this fold costs is not worth avoiding.
    */
  private def groupedBySurface: Seq[((CanvasResolution, String), Seq[Dataset])] =
    datasets.foldLeft(Vector.empty[((CanvasResolution, String), Vector[Dataset])]) { (groups, dataset) =>
      val surface = surfaceOf(dataset)
      groups.indexWhere((key, _) => key == surface) match
        case -1    => groups :+ (surface, Vector(dataset))
        case index => groups.updated(index, (surface, groups(index)._2 :+ dataset))
    }

  /** Writes the x labels along the row under the horizontal axis, spread across the plot's columns.
    *
    * The first label is pressed against the left end of the axis and the last against the right end, because those are
    * the two positions a reader takes as "where the data starts" and "where it ends"; anything between them is centred
    * on its own even share of the columns. A lone label is treated as the first one and sits at the left end.
    *
    * A label is left out when it does not fit in the columns available, or when it would land on a label already
    * written — half a number reads as a different number, and two numbers running into each other read as neither.
    * Dropping the ones that do not fit rather than the whole row keeps the ends, which are the labels that carry the
    * most meaning.
    */
  private def drawXLabels(buffer: Buffer, plotLeft: Int, plotRight: Int, row: Int): Unit =
    val width = plotRight - plotLeft
    val count = options.xLabels.size
    if width > 0 && count > 0 then
      // the first column no label has claimed yet, so a label starting before it would overlap its neighbour
      var takenTo   = plotLeft
      val first     = options.xLabels.head
      val firstSpan = CharWidth.of(first)
      if firstSpan > 0 && firstSpan <= width then
        buffer.setString(plotLeft, row, first, options.axisStyle)
        // plus one, so two labels always have a blank column between them
        takenTo = plotLeft + firstSpan + 1

      // Reserve and draw the right-end label before any middle labels so an inner label never crowds out the end.
      val maxEnd =
        if count < 2 then plotRight
        else
          val last      = options.xLabels.last
          val lastSpan  = CharWidth.of(last)
          val lastStart = plotRight - lastSpan
          if lastSpan > 0 && lastSpan <= width && lastStart >= takenTo then
            buffer.setString(lastStart, row, last, options.axisStyle)
            lastStart - 1
          else plotRight

      if count > 2 then
        val share = width.toDouble / count
        options.xLabels.iterator.zipWithIndex.slice(1, count - 1).foreach { (label, index) =>
          val span = CharWidth.of(label)
          // Whole or not at all. This used to cut the label down to the plot's width and draw what was left, which is
          // exactly the failure the widget documents it does not cause: "2026-09-01T12:00" drawn as "2026-09-01T12" is
          // not a shortened label, it is a different timestamp, and a reader has no way to tell that anything was lost.
          if span > 0 && span <= width then
            // this label's own share of the columns, with the label centred inside that share
            val start = plotLeft + math.round(share * index + (share - span) / 2).toInt
            if start >= takenTo && start + span <= maxEnd then
              buffer.setString(start, row, label, options.axisStyle)
              takenTo = start + span + 1
        }

  private enum YAxisLabels:
    case Empty
    case AutoBounds(high: String, low: String)
    case Explicit(labels: Seq[String])

    def allLabels: Seq[String] = this match
      case Empty              => Seq.empty
      case AutoBounds(hi, lo) => Seq(hi, lo)
      case Explicit(labels)   => labels

  private def yAxisLabels: YAxisLabels =
    if options.yLabels.nonEmpty then YAxisLabels.Explicit(options.yLabels)
    else if options.showLabels then YAxisLabels.AutoBounds(formatBound(yBounds.max), formatBound(yBounds.min))
    else YAxisLabels.Empty

  private def drawYAxisLabels(
      plan: YAxisLabels,
      buffer: Buffer,
      areaX: Int,
      gutter: Int,
      plotTop: Int,
      axisRow: Int,
  ): Unit =
    plan match
      case YAxisLabels.Empty              => ()
      case YAxisLabels.AutoBounds(hi, lo) =>
        drawLabel(buffer, areaX, gutter, plotTop, hi)
        drawLabel(buffer, areaX, gutter, axisRow - 1, lo)
      case YAxisLabels.Explicit(labels)   =>
        drawYLabels(labels, buffer, areaX, gutter, plotTop, axisRow)

  /** Writes the y labels down the gutter left of the vertical rule, first label at the bottom.
    *
    * Bottom-to-top is the direction the axis itself runs: the first label describes the axis origin, which is the row
    * the horizontal rule sits on, and the last describes the top of the plot. Labels in between fall on their own even
    * share of the rows, rounded to the nearest one, which is the vertical counterpart of how [[drawXLabels]] spreads
    * its labels across the columns.
    *
    * Two labels asking for the same row is possible when there are more labels than rows; the later one wins, because
    * scanning the axis from the bottom that is the label whose position the reader has not yet been told. Each label is
    * truncated to the gutter rather than allowed to run into the plot: unlike an x label there is no neighbouring
    * column to confuse it with, and a gutter is only ever as wide as the widest label asked for.
    */
  private def drawYLabels(
      labels: Seq[String],
      buffer: Buffer,
      areaX: Int,
      gutter: Int,
      plotTop: Int,
      axisRow: Int,
  ): Unit =
    val rows = axisRow - plotTop + 1
    if rows > 0 then
      labels.zipWithIndex.foreach { (label, index) =>
        // the fraction of the axis this label sits at, measured from the origin row upward
        val fromBottom =
          if labels.sizeIs <= 1 then 0
          else math.round(index.toDouble * (rows - 1) / (labels.size - 1)).toInt
        val row        = axisRow - math.min(fromBottom, rows - 1)
        drawLabel(buffer, areaX, gutter, row, CharWidth.substringByWidth(label, gutter))
      }

  /** Writes the axis titles on the rows reserved for them: the y title above the plot at the axis column, the x title
    * below the axis at its far end. Both are truncated to the columns available rather than running off the area.
    */
  private def drawTitles(buffer: Buffer, area: Rect, axisX: Int): Unit =
    val room = area.right - axisX
    options.yTitle.foreach(title =>
      buffer.setString(axisX, area.y, CharWidth.substringByWidth(title, room), options.axisStyle)
    )
    options.xTitle.foreach { title =>
      val fitted = CharWidth.substringByWidth(title, room)
      buffer.setString(
        Alignment.Right.originAt(axisX, room, CharWidth.of(fitted)),
        area.bottom - 1,
        fitted,
        options.axisStyle,
      )
    }

  /** Draws one right-aligned entry per named dataset, top-down in the plot area, each in that dataset's own style.
    *
    * Every [[Dataset]] already carries a `name`; without a key nothing ever showed it, so three series were three
    * indistinguishable colours. A dataset with an empty name gets no entry — that is how a caller keeps a series out of
    * the key.
    *
    * The whole key is dropped when it would be larger than `options.hiddenLegendConstraints` allows, so a chart in a
    * pane too small for both shows the data rather than the names. Dropping the key is deliberately all-or-nothing:
    * half a key says less than none, because a reader cannot tell which series the missing entries belonged to.
    */
  private def drawLegend(plotArea: Rect, buffer: Buffer): Unit =
    val named  = datasets.filter(_.name.nonEmpty)
    val labels = named.map(dataset => s"${options.legendMarker} ${dataset.name}")
    val width  = LegendFit.width(labels, padding = 0)
    if LegendFit.fits(plotArea, width, named.size, options.hiddenLegendConstraints) then
      val x = plotArea.right - width
      named.zip(labels).zipWithIndex.foreach { case ((dataset, label), index) =>
        buffer.setString(x, plotArea.y + index, label, dataset.style)
      }

  /** Columns reserved left of the axis for the y-bound labels: the widest label, or none at all when reserving it would
    * leave fewer than two columns of plot.
    *
    * Answering zero rather than a squeezed gutter is what keeps a chart in a narrow pane a chart instead of a column of
    * numbers: in that case the labels are dropped and the whole width goes to the data.
    */
  private def labelGutter(area: Rect, labels: Seq[String]): Int =
    if labels.isEmpty then 0
    else
      val widest = labels.map(CharWidth.of).max
      if area.width - widest - 1 >= 2 then widest else 0

  private def drawLabel(buffer: Buffer, areaX: Int, gutter: Int, y: Int, label: String): Unit =
    buffer.setString(options.labelAlignment.originAt(areaX, gutter, CharWidth.of(label)), y, label, options.axisStyle)

  private def formatBound(value: Double): String =
    // `String.format(Locale.ROOT, ...)`, not the `f` interpolator: an axis label formatted through the default
    // FORMAT locale would draw "0" on one axis and "10,5" on the next under a comma-decimal locale, and
    // `DataTable`'s own numeric-column probe (`cell.toDoubleOption`) only accepts a '.' separator — the same
    // hazard `DataTable.filteredRows` had with `toLowerCase`, here for number formatting instead of case folding.
    if value == value.floor && math.abs(value) < 1e9 then value.toLong.toString
    else String.format(Locale.ROOT, "%.1f", value)

  /** Draws the two axis rules: the upright one down column `axisX` from row `top`, and the horizontal one along
    * `axisRow` out to `right`, meeting at the corner.
    */
  private def drawAxes(axisX: Int, top: Int, axisRow: Int, right: Int, buffer: Buffer): Unit =
    var y = top
    while y < axisRow do
      buffer.set(axisX, y, Cell("│", options.axisStyle))
      y += 1
    var x = axisX + 1
    while x < right do
      buffer.set(x, axisRow, Cell("─", options.axisStyle))
      x += 1
    buffer.set(axisX, axisRow, Cell("└", options.axisStyle))
