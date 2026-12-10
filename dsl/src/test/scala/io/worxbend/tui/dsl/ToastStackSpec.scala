package io.worxbend.tui.dsl

import io.worxbend.tui.runtime.ReactiveScope
import io.worxbend.tui.testsupport.BufferAssertions
import io.worxbend.tui.widgets.NoticeLevel

import org.scalatest.funsuite.AnyFunSuite

import scala.concurrent.duration.*

/** `ToastStack`: queueing, clock-driven expiry and the right-aligned overlay, on a stepped clock with no runner. */
final class ToastStackSpec extends AnyFunSuite:

  private given ReactiveScope = ReactiveScope.untracked
  private given Theme         = Theme.Dark

  private final class SteppedClock:
    var nanos: Long      = 0L
    val read: () => Long = () => nanos

  private def frame(stack: ToastStack, width: Int, height: Int): Seq[String] =
    stack.overlay(width).fold(Seq.fill(height)(" " * width)) { overlay =>
      BufferAssertions.lines(BufferAssertions.rendered(overlay.widget, width, height))
    }

  private def iconOf(level: NoticeLevel): String = Messages.active.icon(level)

  test("an empty stack has no overlay"):
    assert(ToastStack(() => 0L).overlay(40).isEmpty)

  test("past five toasts the newest five are drawn, the oldest on top"):
    val stack = ToastStack(() => 0L)
    (1 to 6).foreach(n => stack.push(s"toast$n", NoticeLevel.Info, 3.seconds))
    val rows  = frame(stack, 40, 8)
    assert(rows.slice(1, 6).map(_.trim) == (2 to 6).map(n => s"${iconOf(NoticeLevel.Info)} toast$n"))
    assert(rows(6).trim.isEmpty)

  test("a toast is still shown one nanosecond before its deadline"):
    val clock = SteppedClock()
    val stack = ToastStack(clock.read)
    stack.push("hello", NoticeLevel.Info, 3.seconds)
    clock.nanos = 3.seconds.toNanos - 1
    stack.age()
    assert(stack.isLive)

  test("a toast is dropped once the clock reaches its deadline"):
    val clock = SteppedClock()
    val stack = ToastStack(clock.read)
    stack.push("hello", NoticeLevel.Info, 3.seconds)
    clock.nanos = 3.seconds.toNanos
    stack.age()
    assert(!stack.isLive)

  test("dismissAll drops every toast"):
    val stack = ToastStack(() => 0L)
    stack.push("a", NoticeLevel.Info, 3.seconds)
    stack.push("b", NoticeLevel.Error, 3.seconds)
    stack.dismissAll()
    assert(!stack.isLive)

  test("a toast is right-aligned one column in from the edge, on row 1"):
    val stack = ToastStack(() => 0L)
    stack.push("hi", NoticeLevel.Info, 3.seconds)
    assert(frame(stack, 12, 3)(1) == s"      ${iconOf(NoticeLevel.Info)} hi  ")

  test("a toast wider than the frame starts at column 0 and is clipped"):
    val stack = ToastStack(() => 0L)
    stack.push("abcdefghijklmnopqrst", NoticeLevel.Info, 3.seconds)
    assert(frame(stack, 10, 2)(1) == s"${iconOf(NoticeLevel.Info)} abcdefgh")

  test("a CJK toast is right-aligned by display width, not by char count"):
    val stack = ToastStack(() => 0L)
    stack.push("日本", NoticeLevel.Info, 3.seconds)
    // 12 columns minus 7 for "• 日本 " minus the one-column margin leaves 4; a wide glyph's continuation cell prints nothing
    assert(frame(stack, 12, 2)(1) == s"    ${iconOf(NoticeLevel.Info)} 日本  ")
