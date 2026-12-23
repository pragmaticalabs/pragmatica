### Added (2026-12-23 — #4381: a storage memory tier that evicts, and reads without a second hash)
- **`MemoryTier.evictingMemoryTier` drops its least recently used blocks to make room for a put**, where every other
  `MemoryTier` still refuses with `TierFull`. A block is dropped only after a durable tier of the same store answers that it holds
  it, so with no durable tier nothing is dropped. Used bytes never exceed the maximum. [mechanism: the bytes are reserved before
  a block is stored, and the durable tier is asked before each drop]
- **`StorageInstance.view` returns a block read-only.** With an evicting tier, a block is verified against its id when it enters
  memory and not again on each read; damage to the heap after that is not detected. A block that does not fit is served without
  being kept, and one deleted while it is being read does not stay in memory. No configuration selects this tier yet.
  [mechanism: every block read from another tier is hashed before it is kept, and the keep is undone if the block was removed]
- **A read of a sealed stream block decodes only the records it returns.** It takes the block as a `view`, starts at the nearest
  mini-index entry and copies only the payloads it serves; before, each read decoded the whole block. An index entry or a record
  offset that is not what the block's header implies fails the read. The block's CRC32C is no longer computed on a read: the block
  is verified against its id by `view`. [mechanism: `StreamBlockCodec.page` checks the entry it starts from and the offset of every
  record it passes]
- **A lost sealed block is reported on the first read, also while seals go on.** Before, every seal of later records made such a
  read start again. A sealed read now starts again only if a reclaim took its block out of the index. [mechanism: the index entry
  for the offset is compared, not the whole extent]
