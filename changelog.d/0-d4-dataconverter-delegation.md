### Changed (audit D4)
- **`DataConverter` 2-arg and 3-arg reads now delegate to the offset form** (~-215 LOC, public API unchanged). One behaviour change: `toBytes(oid, bytes, true)` now returns a copy of the bytes, not the caller's array.
