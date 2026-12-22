### Fixed (2026-12-22 — #4273: a stop racing a node's start left components running)
- **A `stop()` that raced `start()` no longer leaves components running on the stopped node.** Each component the start starts
  (snapshot collector, worker metrics aggregator, slice invoker, certificate renewal, management and app HTTP listeners, cluster
  node, deployment wiring, and the discovery registration that follows cluster formation) now has its own lifecycle: a stop that claims a component first refuses its later start, and a stop
  that arrives while the component is starting returns at once and leaves the teardown to the start, which then fails with
  `StartAfterStop`. `stop()` never waits on the start, and its step order and bounds are unchanged.
  [mechanism: one atomic state per component, so exactly one of the stopper and the starter runs its stop; the four
  interleavings are pinned on a single in-JVM node by `AetherNodeStartStopRaceTest`]
