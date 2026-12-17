### Fixed (2026-12-17 — #4107: a tier read racing a seal could answer a held offset as reclaimed)
- **A consumer reading the first offset of a sealed-range hole while the hole was sealed could skip it.** The tiered
  reader decided from three separate index lookups (the run holding the offset, the next sealed start, the contiguous
  sealed watermark); a seal landing between them paired "not held" with the watermark the seal raised, answered
  `CursorExpired`, and the consumer reset its cursor past events that were never reclaimed. The reader now decides from
  one `SegmentIndex.readSnapshot`, which reads the watermark first and the segment map after it: a watermark covering
  the offset implies the map read sees its segment, so a held offset is read, never expired.
