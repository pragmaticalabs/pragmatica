### Changed (2026-12-23 — #1749: re-dialing a dead node id no longer fills the log)
- **A refuted identity is logged at WARN when it is new; repeats are at DEBUG.** A dead id whose address another node
  answers is re-dialed while it stays in the desired set, and every dial logged warnings. The network now warns once per
  node id and address, and SWIM once per node id; dialing itself is unchanged. The id is reported again after it connected
  as itself, or after it left the desired set and returned
  `[verified: integrations/consensus/src/test/java/org/pragmatica/consensus/net/quic/QuicReconcilerGhostDialTest.java,
  integrations/swim/src/test/java/org/pragmatica/swim/SwimProtocolIdentityRefutationTest.java]`.
