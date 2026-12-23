### Added (2026-12-23 — #4381: a storage memory tier that evicts, and reads without a second hash)
- **`MemoryTier.evictingMemoryTier` drops its least recently used blocks to make room for a put**, where every other
  `MemoryTier` still refuses with `TierFull`. A block is dropped only after a durable tier of the same store answers that it holds
  it, so with no durable tier nothing is dropped. Used bytes never exceed the maximum. [mechanism: the bytes are reserved before
  a block is stored, and the durable tier is asked before each drop]
- **`StorageInstance.view` returns a block read-only.** With an evicting tier, a block is verified against its id when it enters
  memory and not again on each read; damage to the heap after that is not detected. A block that does not fit is served without
  being kept, and one deleted while it is being read does not stay in memory. No configuration selects this tier yet.
  [mechanism: every block read from another tier is hashed before it is kept, and the keep is undone if the block was removed]
