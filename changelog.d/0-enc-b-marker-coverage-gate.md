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
  `STORAGE_DHT_MARKER_UNVERIFIED` degrade. The boot refusal for encrypted DHT without a backup remote, and the docs, follow
  in the same PR.
