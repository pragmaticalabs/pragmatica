### Fixed (2026-12-26 — #4847: two voters waiting for a proposal flooded each other with held proposals)
- **A voter that knew its slot decides V1 but lacked a majority of equal proposals resent every proposal it held on each
  message it received for that slot.** Two such voters fed each other without limit, and the few useful messages waited behind
  the copies. A received message no longer triggers that resend; the periodic stall check still resends every held proposal
  while the slot waits. `[mechanism: the per-message call is gone, the stall check is the only caller of the resend]`
