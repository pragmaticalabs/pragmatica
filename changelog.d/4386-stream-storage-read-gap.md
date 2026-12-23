### Fixed (2026-12-23 — #4386: a read of the new stream storage could skip records without an error)
- **A tail read of `AhsePartitionStorage` that a seal and a log compaction overtook answered from a higher offset, or empty.** An
  answer is now one run of offsets that starts at `fromOffset`. Without one, the read looks at the live extent again: if it moved
  on, the read starts again from it, so a reclaimed offset is `CursorExpired`; if it did not, a missing sealed block is
  `SealedBlockMissing`, a gap in the log is the new `TailGap`, and only the log's end is empty. A sealed block reclaimed between
  the index lookup and its `get` takes the same path. No stream engine uses this class yet. [verified:
  aether/aether-stream/src/test/java/org/pragmatica/aether/stream/storage/AhsePartitionStorageReadGapTest.java]
