### Changed (2026-12-17 — membership Wave 1: StorageId accepts only a UUID)
- **`StorageId.storageId(String)` returns `Result<StorageId>` and refuses a non-UUID string** (ruling C-SEAM-2 item 2); the codec still decodes through the canonical constructor. [verified: `StorageIdTest`]
