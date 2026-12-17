### Added (2026-12-17 — streams I-7: AppendLog cut generation fences range reads)
- **`AppendLog` gains `cutGeneration()` and an instance `readRange(fromOffset, maxRecords, startPosition)` that can never
  return a record a concurrent suffix cut removed.** The generation is a seqlock: odd from before a `truncateSuffix`'s first
  state change until after its last (on every outcome), even otherwise, never decreasing. The instance read snapshots it,
  scans, and compares again; a read that overlaps any part of a cut answers the typed, retryable `WalError.CutRaced`.
  A read that overlaps no cut answers exactly what the static `readRange(Path, ...)` answers. Prefix `truncate` and
  compaction do not move the generation (they remove only sealed records). The static read and its callers are unchanged.
  [verified: integrations/storage/src/test/java/org/pragmatica/storage/AppendLogCutGenerationTest.java]
