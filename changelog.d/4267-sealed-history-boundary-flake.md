### Fixed (2026-12-21 — #4262: SealedHistoryRecoveryTest boundary race loop exited before the ring evicted)
- **Test-only.** The boundary read loop now runs until an eviction is observed (and at least `BOUNDARY_MIN_READS` reads ran) instead of stopping at 500 reads; a miss fails naming reads and earliest offsets.
