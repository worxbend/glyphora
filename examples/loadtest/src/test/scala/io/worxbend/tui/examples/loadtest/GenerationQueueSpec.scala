package io.worxbend.tui.examples.loadtest

import org.scalatest.funsuite.AnyFunSuite

final class GenerationQueueSpec extends AnyFunSuite:

  test("a sample offered by a previous run after the next one started is dropped on drain"):
    val queue = GenerationQueue[Sample]()
    queue.offer(2, Sample.Ok(10L))
    // the interleaving the worker's check-then-add could not stop: run 1's worker enqueues after run 2 began
    queue.offer(1, Sample.Failed("stale"))
    queue.offer(2, Sample.Ok(20L))
    assert(queue.drain(current = 2) == Vector(Sample.Ok(10L), Sample.Ok(20L)))

  test("a drain empties the queue, stale entries included"):
    val queue = GenerationQueue[Sample]()
    queue.offer(1, Sample.Ok(10L))
    queue.offer(2, Sample.Ok(20L))
    assert(queue.drain(current = 2) == Vector(Sample.Ok(20L)))
    assert(queue.drain(current = 2) == Vector.empty)
