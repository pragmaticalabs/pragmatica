### Fixed (2026-12-22 — #4350: flaky many-file ingest gate test)
- **The test waited on 150 durable block writes against a fixed client read bound.** The three 150-file ingest gate
  tests now keep content in memory, and the HTTP/1 test client names why an exchange produced no status instead of
  returning `-1`. Test-only. `[verified: aether/node/src/test/java/org/pragmatica/aether/http/AppHttpServerStreamingIngestGateTest.java]`
