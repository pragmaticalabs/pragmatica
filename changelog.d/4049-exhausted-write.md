### Fixed (2026-12-24 — #4049: a slice that was already removed could be recorded as FAILED)
- **A node could write FAILED for a slice whose goal had been removed.** When a state write for the slice was still in flight at the removal and then ran out of retry attempts, the node failed the slice.
- Such a write is now dropped without writing FAILED. A write that runs out of attempts while the slice is still wanted fails it as before. `[mechanism: exhausted retries fail a slice only while its chain exists]`
