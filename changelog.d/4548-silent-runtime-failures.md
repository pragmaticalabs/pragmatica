### Fixed (2026-12-26 — #4548: failures the runtime skipped in silence)
- **Seven failures a node skipped without a word are now in its log, once while they last** (#4548). Each line is a WARN that says what is missing and whether the node retries; a failure that ends and comes back is said again.
  - A worker that cannot install the cluster directory it received names the reason; until one installs it may stay not ready. [verified: `ReplicaClientAssemblyTest`]
  - A projection that is not followed, because its slice has several durable subscribers or its replay status cannot be read, is named with its slice and stream; a replay of it stays REBUILDING on that node until that is cured. [verified: `ProjectionAwareCursorStoreCheckpointPutTest`]
  - A sealed-segment or reclaim-floor ref that cannot be read is named and left out of the segment index. [verified: `SegmentIndexTest`]
  - A failed stream retention pass is said; expired segments may stay on disk until a pass succeeds. [verified: `RetentionAgeLearningBoundsTest`]
  - Deployment metrics a peer sends under an artifact name that cannot be read are named. [verified: `DeploymentMetricsCollectorTest`]
  - When the marker of a failed stop-time KV backup flush cannot be deleted, `BACKUP_STOP_FLUSH_RECOVERED` is now sent all the same and the log asks to delete the marker by hand. While the marker stays, each later start sends the event once more. [verified: `KvBackupServiceTest`]
  - Ember: a node stop that was already in flight and failed is said, with the exit code that is not reported. [mechanism: the failure of the stop in flight is logged where its exit code is dropped]
- Unreadable names are held in memory for the life of the process, so at most 100 refs and 100 artifact names are listed; one last line says that further ones are left out unnamed.
