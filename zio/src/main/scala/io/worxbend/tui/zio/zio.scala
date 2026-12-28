package io.worxbend.tui.zio

// Public surface for `import io.worxbend.tui.zio.*`: re-exports signal/stream adapters, hooks, process spawn, and `Loadable`.
// Top-level package types (`StreamStatus`, `ZioBridge`, `ZioSignals`, `ZioHooks`, `ZioTuiApp`, etc.) are already in scope.
export ZioSignals.{
  getZio,
  pipeStreamDebounced,
  pipeStreamSampled,
  pipeStreamToSignal,
  setZio,
  syncSubscriptionRef,
  syncSubscriptionRefSampled,
  updateZio,
}
export ZioHooks.{useZStream, useZStreamSampled, useZStreamStatus, useZioEffect, useZioTask}
export ZioProcess.spawn
export io.worxbend.tui.dsl.Loadable
