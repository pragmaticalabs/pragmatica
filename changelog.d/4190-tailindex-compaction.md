### Fixed (2026-12-19 — #4190: AppendLog compaction keeps the tail index and fences instance range reads)
- **An instance `AppendLog.readRange` that overlapped a compaction could refuse a healthy log as `LogDamaged`**: a reader that
  had read the promise and then opened the file after the compaction's rename scanned the compacted file at a position of the
  old layout. A compaction swap now moves the cut generation like a suffix cut, so such a read answers the retryable `CutRaced`
  [mechanism: the instance read compares the cut generation before its promise and after its scan;
  `AppendLogCutGenerationTest#aCompactionBetweenThePromiseAndTheFileOpen_isCutRaced`].
- **A compacted log reopened with a full scan**: compaction emptied the tail-index sidecar. It now writes the index of the
  compacted file once that file is synced and before the rename; a stop between the two leaves an index that recovery's
  exact-offset check rejects, so the open scans the whole log [mechanism: a hint is used only where its frame carries its
  offset; `AppendLogTailIndexTest`].
- **`AhsePartitionStorage.bounds()` waits out an odd cut generation in a loop, not by recursion**: a cut or compaction can hold the
  generation odd for as long as it runs, and the retry's stack depth no longer depends on that [mechanism: a `do`/`while` loop;
  `AhsePartitionStorageBoundsWindowTest`; the compaction fence is pinned by `AppendLogCompactionFenceTest`].
- **A fail-stopped `AppendLog` refuses instance `readRange` with its fail-stop cause**, as it already refused appends: a failed
  compaction reopen fail-stops the log, and its file must not be served half-swapped [mechanism: `readRange` folds on the stored
  fail-stop cause; `AppendLogCompactionFenceTest`].

### Added
- **`AppendLog.openAsync`** returns `Promise<AppendLog>` and runs recovery on a bounded storage-owned executor (4 recovery
  threads, a marked guess; the excess waits in a FIFO queue). Existing callers of the synchronous `open` are unchanged
  [mechanism: fixed-size thread pool; `AppendLogOpenAsyncTest`].
