### Fixed (2026-12-25 — #4585: a node could report ready on a DHT ownership record that was about to be replaced)
- **What was wrong.** The leader can plan the core ownership record before the cluster incarnation is committed. It then writes a
  provisional record (incarnation 0) and rewrites it under the committed incarnation. `/health/ready` counted the provisional
  record as applied, so a node could answer ready with the rewrite pending, and a DHT put in flight while the rewrite applied was
  refused by the owner-epoch fence (`1 refused by owner-epoch fences`).
- **Now.** With the incarnation committed, the `owner-epoch` readiness component stays DOWN until the applied record carries an
  incarnation. With the incarnation not committed (a refused backup restore) a provisional record still counts, as before.
  `[verified: aether/node/src/test/java/org/pragmatica/aether/api/routes/StatusRoutesOwnerEpochTest.java]`
- **Not covered.** A later rewrite of the record (a takeover by another owner) can still refuse a put that is in flight across it;
  that is the fence working, and the outcome is reported as indeterminate. Writes a node makes on its own before it is ready are
  not gated by readiness. `[mechanism: DistributedDHTClient stamps a put once; HighWaterOwnerEpochGate refuses an older stamp]`
