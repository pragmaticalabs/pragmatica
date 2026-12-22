### Fixed (2026-12-22 — #4312: a stop resolved before a component still starting was torn down)
- **`stop()` no longer reports a clean stop while a component it found starting is still up.** A stop that raced `start()` left
  that component's teardown to the start and resolved at once, so a listener could be bound after a clean stop report, and a
  teardown that failed left no trace. The stop now waits for the teardown within the component's stop step's bound; past the
  bound the report names the component as torn down late, and the outcome is logged when the teardown settles. A teardown that
  fails inside the bound, a failed discovery deregistration included, is in the report. The node components' wait has its own
  5 s bound beside the sealer flush, so the declared stop budget is unchanged. Recovery for a component reported late: none is
  needed while the process exits; an embedder that keeps the process running waits for the logged outcome.
  [mechanism: every stopper returns the settlement of the component's one stop or teardown; pinned on a single in-JVM node by
  `AetherNodeStartStopRaceTest`, per starter kind by `ComponentLifecycleTest`]
