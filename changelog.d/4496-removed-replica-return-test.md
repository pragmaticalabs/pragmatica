### Changed (2026-12-25 — #4496: the removed-replica checkpoint return test runs again)
- **The test for a removed replica that returns was disabled**, so nothing covered that case on the current engine.
- The test is rewritten and enabled: a replica is cut off, the survivors delete a checkpoint block and remove the replica, the connection
  returns, the replica halts, and no survivor holds or reads the deleted block at any observation
  `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberCheckpointReclaimTest.java]`. Test-only change.
