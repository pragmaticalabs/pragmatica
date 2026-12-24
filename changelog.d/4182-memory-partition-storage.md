### Added (2026-12-18 — #4182: streams Wave 1, MemoryPartitionStorage)
- **`MemoryPartitionStorage`**, the memory-only `PartitionStorage` over a `StorageInstance`: it refuses an instance with any
  non-memory tier, buffers records in an open chunk, seals blocks into the instance, enforces a byte cap by dropping the
  oldest blocks, and answers `Closed` from every member after `close`. [verified:
  aether/aether-stream/src/test/java/org/pragmatica/aether/stream/storage/MemoryPartitionStorageTest.java]
