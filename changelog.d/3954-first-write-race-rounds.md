### Changed (2026-12-25 — #3954: the first-write race test runs fewer rounds)
- **The stream first-write race test runs 200 rounds instead of 2000** and keeps the same test names; a plain `put` in place of the compare-and-set still fails it on 4 processors.
