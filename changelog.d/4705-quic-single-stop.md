### Fixed (2026-12-25 — #4705: a second stop of the QUIC server could leave the first one to time out)
- **What was wrong:** stopping the server, or closing the client, twice at once let the second call end the event loop while the first still waited for a channel to close; the first then ended only by its 6 s timeout.
- `stop()` of the cluster QUIC server and `close()` of the client now run once, and every caller gets the same promise. [verified: integrations/consensus/src/test/java/org/pragmatica/consensus/net/quic/QuicClusterStopOnceTest.java]
