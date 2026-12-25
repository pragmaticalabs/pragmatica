### Changed (2026-12-25 — #4496: the removed-replica checkpoint return test runs again)
- **The test for a removed replica that returns was disabled**, so nothing covered that case on the current engine.
- The test is rewritten and enabled: a replica is cut off, the survivors delete a checkpoint block and remove the replica, the connection
  returns, the replica halts, and no survivor holds or reads the deleted block at any observation
  `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberCheckpointReclaimTest.java]`.
- The cluster test is a scenario pin: with the "a tombstone beats a live stored copy" rule broken it may or may not fail. That rule
  holds at the same owner epoch only (a live copy with a newer owner epoch does replace a tombstone) and is
  enforced by the direct storage tests `MemoryStorageEngineTombstoneTest#olderValueCopy_losesToTheTombstone` and
  `#liveCopyAtTheTombstoneVersion_losesToTheTombstone` (the second is new). Test-only change.
