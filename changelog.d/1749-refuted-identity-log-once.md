### Changed (2026-12-23 — #1749: re-dialing a dead node id no longer fills the log)
- **A refuted identity is logged at WARN when it is new; repeats are at DEBUG.** A dead id whose address another node
  answers is re-dialed while it stays in the desired set, and every dial logged warnings. The network now warns once per
  node id and address, and SWIM once per node id; dialing itself is unchanged. Both report the id again after it connected
  as itself. The network also does so after the id left the desired set and returned, SWIM after it swept the dead
  member `[mechanism: each layer remembers what it warned about and forgets it on those events]`.
