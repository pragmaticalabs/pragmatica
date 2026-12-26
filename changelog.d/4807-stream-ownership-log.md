### Added (2026-12-26 — #4807: log line for each committed stream partition ownership change)

- The node that proposes a change of a stream partition ownership record (owner, ISR or fenced set) logs one INFO line once it is committed, with the old and new values, the ISR version, the reason and, for a leader's write, the live view it was computed from. `[verified: aether/aether-stream/src/test/java/org/pragmatica/aether/stream/replication/OwnershipChangeLogTest.java]`
