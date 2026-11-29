### Changed (2026-11-29 - #3413 P4: one drain ledger key replaces the per-target drain command key)
- **New runtime key `DrainLedgerKey`** (one per cluster, `drain-ledger/current`), wire tag 2971; it is a `LeaderAuthorizedKey`, so with no ledger a bare `Put`
  of an unmarked value under it is dropped. It is runtime state: no backup carries it, the worker replica excludes it and the worker projection gives it no scope.
- **`DrainCommandKey` (tag 2962) is removed.** It had no production writer or reader. Tag 2962 stays pinned to the retired name and is never reused.
  Rides the rc6 wire flag day of #3333: the baseline swaps the key's `SHAPE` and `TAG` lines.
