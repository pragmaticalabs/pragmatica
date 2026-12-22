### Changed (2026-12-22 — O-1219-ENC-B: encrypted DHT opens only after a remote backup covers its marker)
- **An encrypted DHT namespace now stays gated until a remote backup push has attested its marker.** After the open rule
  passes for an encrypted own mode, the open pass of every branch (voter, worker, observer) also requires
  `EncryptionMarkerCoveredKey(ns)` on this node. While it is absent, the attempt fails with the retryable
  `EncryptionMarkerNotBackedUp`, the existing retry loop polls it, the tier stays gated and the node stays not-ready.
  [mechanism: `StorageFactory.awaitCovered` after `requireOwnMode`; `EncryptionMarkerKv.covered` reads the local replica,
  with no barrier: the attestation only appears, so a stale absent read only retries]
- "Covered" means a remote push holding the marker capture completed. It does NOT mean that backup can be restored.
- Plaintext namespaces (keyless, or a marker of `false`) never wait, and neither does the read-only phase 1.
- Operator signal: for the first 65 s (`KvBackupService.Timing.DEFAULT` maxDelay plus `GitBackupRepository.DEFAULT_TIMEOUT`,
  a bound chosen by taste) each attempt logs an INFO line naming the cause; after that it is the usual WARN plus the
  `STORAGE_DHT_MARKER_UNVERIFIED` degrade. The `dht-admission` readiness detail names the instance and, from the first
  failed attempt, the cause (for example "not yet in a remote backup").
- **Boot refusal: an encrypted DHT namespace requires `[backup]` with a remote (`EncryptedDhtRequiresBackup`).** An
  instance encrypted over a DHT tier, or `streams_encrypted` with the DHT enabled, refuses the boot, naming the instance,
  when `[backup]` is off, has no path, or has a blank `remote` (a local-only backup is not a kept backup). The refused
  instance builds no tier and no encryption marker is written (a sibling instance may already have created its disk
  directory). An encrypted instance with no DHT tier (S3, or no DHT) and a plaintext DHT
  namespace are not refused. [mechanism: `StorageFactory.createOne` and the streams arm, on `backupWithRemote` that
  `StorageAssembly` derives once from `[backup]`]
