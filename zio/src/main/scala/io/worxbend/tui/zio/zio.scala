package io.worxbend.tui.zio

// Public surface for `import io.worxbend.tui.zio.*`: re-exports signal/stream adapters, hooks, process spawn, and `Loadable`.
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
