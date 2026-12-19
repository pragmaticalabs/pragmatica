### Changed (2026-12-19 — DHT Wave 1 D6: the DHT namespace encryption marker moves to Core KV)
- **The marker that refuses a keyless boot over an encrypted DHT namespace now lives in Core KV, not in the DHT.**
  A keyring node commits `EncryptionMarkerValue(true)` under the namespace's `EncryptionMarkerKey`; a node with no
  keyring reads it and refuses with `EncryptedTierRequiresKeyring`, which no longer names a key id (the Core KV marker
  records only that the namespace is encrypted). [mechanism: `StorageFactory#refuseIfMarkedWithoutKeyring` is the one
  enforcer; `StorageFactoryKvMarkerGateTest`]
- The keyless check reads the marker only once the read is current: on a core node after the `[backup]` restore
  decision is final (with `[backup]` on) and a `KVCommand.Noop` barrier round has applied on the node; on a worker
  after its replica reports ready, re-polled on every attempt, and the restore decision is final. Until then it
  answers a retryable "pending", the tier stays gated and the node stays not ready. [mechanism:
  `EncryptionMarkerKv#readable`; `StorageFactoryKvMarkerGateTest`]
