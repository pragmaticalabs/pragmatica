### Fixed (2026-12-23 — #4352: flaky drain test read the membership state before the drain was applied)
- **A test-only timing flake, no production change.** `NodeDrainPortIdentityBootTest` read the membership state machine once, right after the drain request succeeded.
- The request's answer is the ledger ACCEPT's own; the state machine is told from an `onSuccess` handler that can still be pending then `[mechanism: DrainSink.acknowledging]`. The test now waits, with a bound, for `Departing`.
