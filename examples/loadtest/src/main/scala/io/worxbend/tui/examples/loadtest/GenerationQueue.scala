package io.worxbend.tui.examples.loadtest

import java.util.concurrent.ConcurrentLinkedQueue

/** A lock-free queue whose entries carry the run generation that produced them.
  *
  * Workers [[offer]] from any thread; the render thread [[drain]]s. The stamp is what keeps a stale result out of a new
  * run: a worker that checks the generation and then enqueues can be preempted between the two, so the check alone
  * cannot stop a previous run's sample landing after the next run started. Filtering at drain time can, because it
  * compares against the generation current when the batch is taken.
  */
private[loadtest] final class GenerationQueue[A]:

  private val entries = ConcurrentLinkedQueue[GenerationQueue.Entry[A]]()

  /** Enqueues `value` as produced by run `generation`. Safe from any thread. */
  def offer(generation: Int, value: A): Unit =
    entries.add(GenerationQueue.Entry(generation, value)): Unit

  /** Removes every queued entry and returns, in arrival order, the values stamped with `current`; the rest are
    * discarded.
    */
  def drain(current: Int): Vector[A] =
    val batch = Vector.newBuilder[A]
    var next  = entries.poll()
    while next != null do // scalafix:ok DisableSyntax; java.util.concurrent interop
      if next.generation == current then batch += next.value
      next = entries.poll()
    batch.result()

private[loadtest] object GenerationQueue:
  private final case class Entry[A](generation: Int, value: A)
