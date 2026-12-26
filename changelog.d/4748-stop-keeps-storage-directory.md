### Fixed (2026-12-26 — #4748: a stopping node gave a block storage directory up while a delete in it could still be running)
- **`AetherNode.stop()` gave up the claim on the `disk_path` of a block storage without waiting for a running write or delete.** A
  demotion or garbage collection pass that was under way could go on changing files in a directory that another holder had
  claimed in the meantime.
- The claim is now given up only when the last running write or delete has ended, and every later one is refused
  (`WriterGate.Closed`), as on the stream volume. Inside the same JVM a refused claim names the writer that is
  still running; another process gets the node id and process id of the holder.
- The stop waits for this beside the stop of the cluster node and under the same bound of 4 s, so the total stop budget is
  unchanged. Past the bound the stop report names the storage, and the directory stays claimed until the last write or delete ends.
  `[verified: aether/node StorageDeleteStopBootTest; integrations/storage MountClaimTest]`
- **Demotion took a block off its source tier's record even when the delete there failed or was refused.** The record now keeps
  the source tier beside the target, a cached copy that could not be deleted keeps its record, and a source that is closed
  to writers ends the pass over that tier. A block whose delete failed is not copied again while the target holds it, is tried
  after all other blocks, and is logged at WARN once. `[verified: integrations/storage DemotionManagerTest]`
