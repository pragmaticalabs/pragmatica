### Fixed (2026-12-26 — #4748: a stopping node gave a block storage directory up while a delete in it could still be running)
- **`AetherNode.stop()` gave up the claim on the `disk_path` of a block storage without waiting for a running write or delete.** A
  demotion or garbage collection pass that was under way could go on changing files in a directory that another holder had
  claimed in the meantime.
- The claim is now given up only when the last running write or delete has ended, and every later one is refused
  (`WriterGate.Closed`), as on the stream volume. A refused claim names the writer that is still running.
- The stop waits for this beside the stop of the cluster node and under the same bound of 4 s, so the total stop budget is
  unchanged. Past the bound the stop report names the storage, and the directory stays claimed until the last write or delete ends.
  `[verified: aether/node StorageDeleteStopBootTest; integrations/storage MountClaimTest]`
