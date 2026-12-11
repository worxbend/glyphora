package io.worxbend.tui.core

/** Modifier keys held during a key or mouse event, packed into an `Int` bitset (same pattern as [[Modifiers]]; the
  * arithmetic itself is [[FlagBits]], shared between the two).
  */
opaque type KeyModifiers = Int

object KeyModifiers:
  val None: KeyModifiers  = 0
  val Shift: KeyModifiers = 1 << 0
  val Ctrl: KeyModifiers  = 1 << 1
  val Alt: KeyModifiers   = 1 << 2

  extension (m: KeyModifiers)
    /** The modifiers held in either set: set union. */
    def |(other: KeyModifiers): KeyModifiers = FlagBits.union(m, other)

    /** The modifiers held in both sets: set intersection. Binds tighter than `|`, as on [[Modifiers]]. */
    def &(other: KeyModifiers): KeyModifiers = FlagBits.intersect(m, other)

    /** Whether *any* modifier of `flag` is held. With a single modifier — the overwhelmingly common call — that reads
      * exactly as it looks; with several ORed together it is an any-of test. Use [[hasAll]] for every-of.
      */
    def hasAny(flag: KeyModifiers): Boolean = FlagBits.hasAny(m, flag)

    /** Whether *every* modifier of `flags` is held, e.g. a Ctrl+Shift chord. */
    def hasAll(flags: KeyModifiers): Boolean = FlagBits.hasAll(m, flags)

    /** Whether no modifier is held. */
    def isEmpty: Boolean = FlagBits.isEmpty(m)

    /** This set with every modifier in `flags` cleared — the mirror of [[Modifiers.without]] on the other bitset.
      *
      * A decoder that has just folded Shift into an upper-case character still has to hand on the Ctrl and Alt that
      * came with it; without this it had to rebuild the set flag by flag, which silently drops any modifier added to
      * this enum afterwards.
      */
    def without(flags: KeyModifiers): KeyModifiers = FlagBits.without(m, flags)

    /** The names of the held modifiers, in declaration order; empty when none are held. */
    def names: Seq[String] = FlagBits.names(m, Named)

    /** The held modifiers as `"Ctrl|Shift"`, or `"None"` when none are — what a `toString` holding a `KeyModifiers`
      * should print instead of the raw `Int` the opaque type erases to.
      */
    def show: String = FlagBits.show(m, Named)

  /** Every modifier paired with its name, in bit order: the single table [[names]], [[show]] and the key-spec parser
    * ([[KeyEvent.parse]]) all read.
    */
  private[core] val Named: Seq[(KeyModifiers, String)] = Seq(
    Shift -> "Shift",
    Ctrl  -> "Ctrl",
    Alt   -> "Alt",
  )

  /** Every modifier this type defines, derived from [[Named]] so a modifier added there joins it. Declared after
    * [[Named]] because object initialisation runs top to bottom.
    */
  val All: KeyModifiers = Named.foldLeft(None) { case (accumulated, (flag, _)) => accumulated | flag }
