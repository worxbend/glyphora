package io.worxbend.tui.dsl

import io.worxbend.tui.core.{Measured, Widget}

/** What a widget says about its own size through [[Measured]], and `None` — "cannot say", never zero — for a widget
  * that does not measure itself. The one place that rule is spelled, for a node asking its widget and for a wrapper
  * forwarding the question to what it wraps.
  */
private[dsl] object MeasuredOf:

  /** The rows `widget` needs at `width`, or `None` when it cannot say. */
  def heightAt(widget: Widget, width: Int): Option[Int] = widget match
    case measured: Measured => measured.heightAt(width)
    case _                  => None

  /** The columns `widget` needs at `height`, or `None` when it cannot say. */
  def widthAt(widget: Widget, height: Int): Option[Int] = widget match
    case measured: Measured => measured.widthAt(height)
    case _                  => None

/** A widget that draws differently from `source` but measures exactly as `source` does — a restyling or highlighting
  * wrapper writes only `render`.
  */
private[dsl] abstract class MeasuredLike(source: Widget) extends Widget with Measured:
  override def heightAt(width: Int): Option[Int] = MeasuredOf.heightAt(source, width)
  override def widthAt(height: Int): Option[Int] = MeasuredOf.widthAt(source, height)
