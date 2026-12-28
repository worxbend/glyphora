package io.worxbend.tui.terminal

import java.util.concurrent.atomic.AtomicBoolean

/** The XTerm window-title stack as [[JLine3Backend]] uses it: the shell's own title is pushed before the app's first
  * change, and popped when the app closes, so the shell gets its title back.
  *
  * The push is lazy — an app that never sets a title emits nothing at all and leaves no stack entry for [[release]] to
  * pop — and exactly-once in both directions, because this is the one piece of terminal state where doing the work
  * twice is worse than not doing it: a second push leaves an entry nobody pops, and a second pop discards the title of
  * whatever is above us.
  *
  * `emit` is the backend's monitored, fallible write. The flag is atomic because `close()` — and so [[release]] — can
  * be run twice, the shutdown hook racing the runner's teardown.
  */
private[terminal] final class TitleStack(emit: String => Either[BackendError, Unit]):

  private val pushed = AtomicBoolean(false)

  /** Sets the window title, pushing the shell's own title first if that has not happened yet.
    *
    * The push has to happen before the first change, because that is the last moment the stack top is still the title
    * the shell set; `compareAndSet` makes it happen exactly once however many times the app retitles itself. A push
    * that fails gives the claim back, so [[release]] never pops an entry this app did not write.
    */
  def set(title: String): Either[BackendError, Unit] =
    if pushed.compareAndSet(false, true) then
      emit(AnsiSequences.PushTitle) match
        case Left(error) =>
          pushed.set(false)
          Left(error)
        case Right(_)    => emit(AnsiSequences.setTitle(title))
    else emit(AnsiSequences.setTitle(title))

  /** Pops the pushed title if there is one, answering the failure when the pop itself failed.
    *
    * Only if this backend actually pushed one: popping a stack this app never wrote to would discard someone else's
    * title. `getAndSet` makes a second call — the shutdown hook racing the runner's teardown — pop nothing.
    */
  def release(): Option[BackendError] = releaseWith(emit)

  /** Pops the pushed title using `altEmit` — for teardown paths that already hold the backend's write lock after
    * flipping the closed flag, where the default `emit` would reject writes as closed.
    */
  def releaseWith(altEmit: String => Either[BackendError, Unit]): Option[BackendError] =
    if pushed.getAndSet(false) then altEmit(AnsiSequences.PopTitle).left.toOption else None
