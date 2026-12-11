package io.worxbend.tui.terminal

import io.worxbend.tui.core.Size

import org.scalatest.funsuite.AnyFunSuite

/** [[HeadlessBackend.suspend]] must report a failing body the way `JLine3Backend` does — as `Left(BackendError.Io)` —
  * so a test driving the runner through the headless backend sees the production error path rather than an exception
  * unwinding the render loop.
  */
final class HeadlessBackendSuspendSpec extends AnyFunSuite:

  test("a body that throws is reported as an I/O error, not rethrown"):
    val backend = HeadlessBackend(Size(10, 2))
    val failure = RuntimeException("editor failed to launch")
    assert(backend.suspend(throw failure) == Left(BackendError.Io(failure)))

  test("a body that throws still restores the alternate screen"):
    val backend = HeadlessBackend(Size(10, 2))
    assert(backend.enterAlternateScreen().isRight)
    val _       = backend.suspend(throw RuntimeException("editor failed to launch"))
    assert(backend.isAlternateScreen)
