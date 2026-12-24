### Fixed
- `AppendLog` forces the parent directory after a compaction's rename, before an append into the new file is acknowledged; a failed force fail-stops the log. Opening a log forces the file and its directory before any offset is reported durable, a compaction advances the durable offset, and `close()` closes the tail index even when a commit had already marked the log closed. (#4547)
