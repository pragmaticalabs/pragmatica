### Fixed (2026-12-24 — #4419: an orderly stop lost the storage names written since the last periodic snapshot)
- **An orderly stop writes a final metadata snapshot of every storage instance.** Only the periodic tick wrote snapshots, so a planned restart
  came back without the names confirmed after the last one. Names confirmed before the stop began survive a planned restart, if the final
  snapshot was written; one confirmed during the stop may be lost. The snapshots are written beside each other after the node's components
  have stopped, and an instance's volume claim is given up only when its own write has ended. `[verified: AetherNodeFinalSnapshotBootTest]`
- **A final snapshot that fails or takes too long does not hold the stop.** The stop waits for at most `FINAL_SNAPSHOT_STOP_BOUND` (5 s),
  beside the config feed release, the HTTP listeners and the shared resources, so `STOP_BUDGET` stays 28 s. When a write fails, the stop
  report and one warning per instance name the instance and the age of the changes that may be lost. When a write outlasts the bound they
  say it was not confirmed: the snapshot may still have been written. An instance that keeps nothing on disk writes none and is not named.
  `[verified: AetherNodeFinalSnapshotBootTest, FinalSnapshotsTest, StopBudgetTest]`
