### Added (2026-12-19 — #4222: Rabia `EngineFsm` total transition table with the ballot eligibility gate)
- **`EngineFsm.step(view, event)` is a total transition table** of 83 rows (T-01..T-39b) over 5 states and 19 events: for every state, event and guard valuation exactly one row matches, pinned by `EngineFsmTotalityTest` (95 cells, 15900 valuations, all rows reachable).
- **`EngineFsm.eligibleBallot` enforces R-I1b**: exact epoch, roster sender and `currentPhase <= slot <= currentPhase + 100`; a ballot of a higher epoch is deferred (T-16e). Not wired into the engine yet.
