package io.worxbend.tui.terminal

/** Why a [[Backend]] operation could not be carried out. */
enum BackendError:

  /** The terminal's underlying I/O failed — a closed stream, a disconnected TTY, a write that could not complete. */
  case Io(cause: Throwable)

  /** The terminal lacks a capability the operation needs (no alternate screen, no TTY at all). */
  case UnsupportedTerminal(reason: String)

  /** Raw mode was asked to be left when it had never been entered. */
  case NotInRawMode

  /** One human-readable line describing the failure, for an app that reports it to the user.
    *
    * The generated `toString` of an enum case is a constructor call — `Io(java.io.IOException: Stream closed)` — which
    * is a fine debugging string and a poor thing to print at someone. This is the sentence to print instead.
    */
  def message: String =
    this match
      case Io(cause)                   =>
        val detail = Option(cause.getMessage).getOrElse(cause.getClass.getName)
        s"terminal I/O failed: $detail"
      case UnsupportedTerminal(reason) => s"terminal not supported: $reason"
      case NotInRawMode                => "the terminal is not in raw mode"
