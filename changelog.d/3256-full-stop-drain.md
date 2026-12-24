### Changed (2026-12-24 — #3256: documented how a full stop and a stale drain-set entry are reported)
- **A drain can report a key at risk that has a copy.** With partial replication, a node named in the drain set never counts as a
  holder, and when the set names every node each draining node that holds keys runs to its push deadline and reports every key it listed as at risk.
  Documented in `known-limitations.md` `[mechanism: DeparturePushRun.safeAtAny, claimExit]`. A test now covers the three-node full
  stop; no behaviour changed.
