### Added (2026-12-23 — #1137: worker departures in the cluster event stream are covered end to end)
- **A drained worker is reported as left, and a worker that stops answering as failed, CRITICAL.** No product change. `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberWorkerDepartureEventsTest.java]` A worker process stopped without a drain is not told apart from a crash.
