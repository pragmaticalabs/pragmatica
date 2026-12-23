### Changed (2026-12-23 — #1749: re-dialing a dead node id no longer fills the log)
- **A refuted identity is logged once at WARN per node id and address.** A dead id whose address another node answers is
  re-dialed while it stays in the desired set, and every dial logged warnings. Repeats are now at DEBUG; dialing itself is
  unchanged, and the id is reported again after it leaves the desired set and returns
  `[verified: integrations/consensus/src/test/java/org/pragmatica/consensus/net/quic/QuicReconcilerGhostDialTest.java]`.
