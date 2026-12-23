### Fixed (2026-12-23 — #4410: a tail read that races an append and sync could report a healthy log as damaged)
- **A read of the log's tail no longer fails `LogDamaged` because a writer moved the log during the read.** The reader took
  the file size, scanned up to it, and only then loaded the tail index, so an entry published in between named a frame
  the scan never read. An index entry now counts only if its whole frame lies within the scanned size; otherwise the
  last entry that does is used. No record was lost and the log was not stopped by the old behaviour.
- **The entry is confirmed in the file that was scanned**, not in the file now at that path: a compaction followed by an
  append during a static `readRange` or `inspect` caused the same false report.
- A bad frame below an index entry the scan covers is still `LogDamaged`, also when a newer entry lies above the scanned
  size. A bad frame above every covered entry is the torn end for that read, as before, and `LogDamaged` for the next
  read once a newer entry covers it.
- **A replay takes its promise and opens the file as one step**: a compaction that emptied the log between the two made
  the replay report the empty, healthy file as damaged. A replay now waits for a running append or compaction before it
  starts; its scan still runs beside them.
