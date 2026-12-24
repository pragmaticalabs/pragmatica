### Fixed (2026-12-23 — #4354: upload refused as stalled while storage was progressing)
- **The stall bound covered one whole `accept` of a body chunk.** A chunk holding many small files, each written in
  time, could outlast it and be answered 503. The bound now counts from the last completed storage write: each stored
  block of the open writer and each committed object. A write that never completes still ends the upload at the bound.
  `[verified: aether/node/src/test/java/org/pragmatica/aether/http/AppHttpServerStreamingIngestGateTest.java]`
