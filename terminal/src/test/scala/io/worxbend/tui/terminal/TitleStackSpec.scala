package io.worxbend.tui.terminal

import org.scalatest.funsuite.AnyFunSuite

import java.io.IOException

/** [[TitleStack]] owns a title-stack entry only once the push that creates it has been written. */
final class TitleStackSpec extends AnyFunSuite:

  test("a push that failed leaves nothing for release to pop"):
    // claiming the entry before the push succeeded made `release` pop the shell's or multiplexer's own title
    val emitted = scala.collection.mutable.ArrayBuffer.empty[String]
    var calls   = 0
    val stack   = TitleStack { sequence =>
      calls += 1
      if calls == 1 then Left(BackendError.Io(IOException("pty gone")))
      else
        emitted += sequence
        Right(())
    }
    assert(stack.set("app").isLeft)
    assert(stack.release().isEmpty)
    assert(!emitted.contains(AnsiSequences.PopTitle))
