### Added (2026-12-18 — #4159: one TimeSpan)
- **`org.pragmatica.lang.io.TimeSpan.timeSpan(String)` parses human-friendly durations** ("30s", "1d16h10m", "500us"; a bare integer is seconds) into the one `TimeSpan`, with typed `TimeSpan.TimeSpanError` causes. The grammar and error messages are those of `parse.TimeSpan` [mechanism: parser moved; ported test suite]. A total above `Long.MAX_VALUE` ns is refused with `OutOfRange`, never clamped [pinned: io/TimeSpanTest unit-boundary table].

### Changed (2026-12-18 — #4159: one TimeSpan)
- **`TimeSpan.toString()` prints the human form** (`30s`) instead of `TimeSpan(30S)`. Log lines and error messages that print a duration change accordingly. The cluster config hash does not read `toString` (see the config-hash entry, PR0's ticket).
