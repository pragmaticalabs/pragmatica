### Fixed (2026-12-22 — #4246 part (a), #4255: a cold restore committed a consumer group at its backed-up generation)
- **A client of the cluster that wrote a backup could still commit a cursor after a cold restore**, under the restored
  group's backed-up generation, while the restored assignment named a node the restoring cluster does not have. The
  restore now installs each consumer group one generation above the backed-up one with every assignment removed, so the
  old generation is never committed and the applier's token-equality arm refuses such a commit on every replica.
  Reassigning the partitions at the next generation is the leader's consumer group reconcile, which is not yet built: until
  it lands a restored group stays unassigned (no main code writes these groups besides the restore); that remainder of
  #4246 is open as #4304. Recovery:
  none available yet; it arrives with that reconcile. [design intent — unverified] for the reassignment; [mechanism: `BackupRestoreCoordinator.normalised` installs the group at G+1; `KVStore.heldAssignment` admits a cursor put only at the committed group's token]
- **A restored cursor no longer stops the restore.** The guard arm checks a restore chunk's cursor put against the
  committed group, so each restored cursor is installed under its group's installed generation, in a chunk applied
  after every group's. [mechanism: `BackupRestoreCoordinator.phased` and `normalised`]
- **A restored cursor whose consumer group the backup does not hold is dropped instead of stopping the restore.** No
  group can admit it, so installing it stopped the restore; it is now withheld, the restore completes, and each dropped
  cursor raises one INFO operator event, `backup-restore-orphan-cursor-dropped`, naming it. That consumer position is
  lost. [mechanism: `BackupRestoreCoordinator.normalised` and `orphanCursorsNotRestored`]
- **Every key class a worker index files under a node scope is now classified**: handled by the worker's own-scope
  selection or reviewed as node-only; a key class that gains a node scope unreviewed fails the tripwire.
  [verified: aether/node/src/test/java/org/pragmatica/aether/worker/metadata/WorkerMetadataIndexTest.java]
