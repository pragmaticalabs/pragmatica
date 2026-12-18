### Added (2026-12-17 — membership Wave 1: NodeRecordValue wire value types)
- **`NodeRecordValue` wire value types (tags 3130..3144)** carry a per-node record epoch; the KVStore `VersionFenced` arm enforces `RecordEpochStepMonotonic` (a Put must be committed+1). Nothing writes them yet; no `WIRE_GENERATION` bump. [verified: `NodeRecordEpochFenceTest`]
- **`StorageId.storageId(String)` returns `Result<StorageId>` and refuses a non-UUID string** (ruling C-SEAM-2 item 2); the codec still decodes through the canonical constructor. [verified: `StorageIdTest`]
