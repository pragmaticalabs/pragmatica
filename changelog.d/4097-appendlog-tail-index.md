### Added (2026-12-17 — #4097: AppendLog sparse tail index sidecar)
- **Open scans the WAL from the last index entry instead of from byte 0.** `<log>.idx` beside `<log>.wal` holds one
  CRC-protected `(offset, filePos)` entry per 64 KiB of WAL. It is a hint: an entry is used only when the WAL frame at
  `filePos` decodes with a valid CRC and exactly that offset, otherwise open scans the whole log as before. Damage below
  the hint is left in place and surfaces as `LogDamaged` on a range read over it; a suffix cut drops the entries above
  the kept end, compaction clears the index, and `deleteFiles` removes it. The WAL frame format is unchanged.
