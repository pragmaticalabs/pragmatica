### Fixed (2026-12-23 — #4396, #4394: a cut of the new stream storage could overlap a seal, reclaim, append, sync, read or close)
- **A `truncateFrom` of `AhsePartitionStorage` that overlapped a running seal could lose accepted records.** Cuts now run one at a
  time with seals and reclaims, in call order. An append or batch is refused with `CutPending` from the call of a cut until the cut
  is over. A `sync` whose commit resolves after a cut that removed records is `SyncOvertakenByCut` for every write made before the
  cut, also for a record that survived it (the safe side; `bounds()` tells what is durable). A tail read or a seal does not use
  records and epochs that a cut or compaction separated (`CutRaced`). After `close`, a seal, reclaim or cut that takes its turn, an
  anchor write not yet started, and a read that `close` overtakes are refused with `Closed`.
- **A seal could cover records above the committed offset.** `seal` now takes the caller's committed offset and refuses a higher
  `toOffset` with `SealAboveCommitted`.
- `PartitionStorage.truncateFrom` now returns a `Promise<Long>` instead of a `Result<Long>`.
- `MemoryPartitionStorage` refuses an overtaken `sync` in the same way. No stream engine uses these classes yet. [mechanism: cuts,
  seals and reclaims run in one chain, one at a time; forced overlaps in `AhsePartitionStorageOverlapTest`]
