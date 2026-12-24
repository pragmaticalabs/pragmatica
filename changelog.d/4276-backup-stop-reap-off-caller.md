### Fixed (2026-12-21 — #4276: a node stop could wait 60 s for an unkillable backup git instead of its 28 s budget)
- **The KV backup's stop could run its git reap on the stopping thread**, past every bound the node's stop puts on it: when the
  final flush had already resolved as the stop was chained (a fast flush, or a worker node's partial replica, whose flush resolves
  at once), `KvBackupService.stopFlushed` ran the reap, which waits up to the repository's 60 s command bound, inside the call itself,
  before `AetherNode` could attach its flush-plus-reap bound. A node stop then took about 62 s against its declared 28 s budget.
- The stop now runs on a thread of its own, so the promise is returned at once and the call site's bound cuts a reap that outlives it;
  the reap still runs to its own bound behind the cut, as documented. [mechanism: `stopFlushed` chains the stop with
  `Promise.async`, never as a transformation that a resolved promise runs on the chaining thread]
  [verified: `KvBackupStopOrderTest.stopFlushed_withTheFlushResolvedBeforeTheStopIsChained_settlesWithinTheDeclaredStopBudget`, unit level]
