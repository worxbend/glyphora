package io.worxbend.tui.testsupport

/** Makes an assertion thrown from inside this library point at the test line that called it, instead of at the helper
  * that threw.
  *
  * A `java.lang.AssertionError` records the stack where it was *constructed*. Constructed inside `GoldenFrames` or
  * `BufferAssertions`, its top frame is that helper — so a test calling `assertMatches` three times reports the same
  * source line for all three failures, and an IDE's "jump to failure" lands in this library rather than in the test.
  * (Rust solves the same problem with `#[track_caller]`; the JVM has no equivalent, so the fix is to edit the stack.)
  *
  * This drops the *leading* frames belonging to the helpers that throw, so the first frame a test reporter prints is
  * the caller's own. Nothing else about the error changes: the message, the cause and the remaining frames are
  * untouched.
  *
  * This is also where the library's two failure kinds part company: bad arguments a caller can fix stay
  * `IllegalArgumentException`, while a violated expectation about the test's own fixtures is an `AssertionError`
  * attributed here.
  *
  * Frames are only ever removed from the front, and never all of them. If every frame is a helper's — the library
  * calling itself, or a JVM that handed back a stack the trimming would empty — the original stack is kept, on the
  * grounds that a stackless error is strictly worse than a misattributed one.
  */
private[testsupport] object CallSite:

  private val LibraryPackage: String = "io.worxbend.tui.testsupport."

  /** The classes whose frames are dropped: the helpers that throw. Named one by one rather than matched by package,
    * because this library's own test suites live in that same package — trimming by package alone would throw away the
    * very frame the trimming exists to expose whenever a glyphora suite is the caller. The names are derived from
    * compile-time references, so renaming a helper cannot leave a stale string behind; a new helper that throws an
    * assertion adds its reference here.
    */
  private val Helpers: Set[String] =
    (Set[Object](BufferAssertions, EnvPaths, GoldenFixtures, GoldenFrames, Tape, CallSite).map(_.getClass.getName) +
      classOf[Pilot].getName)
      .map(_.stripPrefix(LibraryPackage).takeWhile(_ != '$'))

  /** Whether `frame` belongs to one of the [[Helpers]]. Companion objects and lambdas append `$…` to the class name, so
    * only the part before the first `$` is compared.
    */
  private def isHelperFrame(frame: StackTraceElement): Boolean =
    val name = frame.getClassName
    name.startsWith(LibraryPackage) && Helpers.contains(name.stripPrefix(LibraryPackage).takeWhile(_ != '$'))

  /** Returns `error` with this library's own leading frames removed, for throwing at the call site:
    * {{{
    * CallSite.fail(message)
    * }}}
    *
    * The argument is mutated and handed back rather than copied, which is safe because every caller passes a freshly
    * constructed error that nothing else has seen yet.
    */
  def attribute[E <: Throwable](error: E): E =
    val frames  = error.getStackTrace
    val trimmed = frames.dropWhile(isHelperFrame)
    if trimmed.nonEmpty && trimmed.length < frames.length then error.setStackTrace(trimmed)
    error

  /** Throws an [[AssertionError]] carrying `message`, attributed to the caller's line by [[attribute]]. The one way
    * this library reports a failed assertion — a helper that constructs and throws its own `AssertionError` instead
    * loses that attribution silently.
    */
  def fail(message: String): Nothing = throw attribute(AssertionError(message))

  /** [[fail]] with `cause` recorded as the underlying throwable. */
  def fail(message: String, cause: Throwable): Nothing = throw attribute(AssertionError(message, cause))
