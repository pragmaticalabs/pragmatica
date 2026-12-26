### Fixed (2026-12-26 — #4735: a node could still write a metadata snapshot after `node.stop()` had returned)
- **`AetherNode.stop()` did not wait for a metadata snapshot that was being written, and did not keep a new one from starting.**
  A snapshot started by the periodic tick, the management route, garbage collection or the stream sealer could write files into
  the snapshot directory after the stop had been reported as complete.
- The stop now closes each storage to snapshot writes and waits for the one that is running, beside the stop of the cluster node
  and under the same bound of 4 s, so the total stop budget is unchanged. When a write has not ended within the bound, the stop
  report names the storage and the write ends on its own. From then on every snapshot request of that storage is refused.
  `[verified: aether/node SnapshotStopBootTest; integrations/storage SnapshotDurableWriteTest]`
