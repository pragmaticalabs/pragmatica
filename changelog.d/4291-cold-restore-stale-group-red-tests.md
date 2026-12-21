### Added (2026-12-22 — #4291: cold-restore stale group assignments, red-first, and a node-scope tripwire)
- **A cursor commit under a restored consumer group's backed-up generation is pinned as refused** when the restored
  assignment names a node the restoring cluster does not have. The test is red by design until the Wave 3 consumer
  group service lands: today nothing reads a restored group, so the old generation is committed as backed up and the
  stale commit is admitted. [verified: aether/node/src/test/java/org/pragmatica/aether/node/backup/BackupRestoreCoordinatorTest.java]
- **Every key class a worker index files under a node scope is now classified**: handled by the worker's own-scope
  selection or reviewed as node-only; a key class that gains a node scope unreviewed fails the tripwire.
  [verified: aether/node/src/test/java/org/pragmatica/aether/worker/metadata/WorkerMetadataIndexTest.java]
