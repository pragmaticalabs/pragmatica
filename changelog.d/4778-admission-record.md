### Changed (2026-12-26 — #4778: a capacity reservation records the admission of its node)
- **A reservation carries an admission state** (`NOT_ADMITTED`, `ADMITTED`, `DRAINED`, `KEPT`, `DELETING`; `UNKNOWN` for a reservation
  that does not record one). The store checks every change of it when it commits: `DELETING` is final, and a node whose drain completed
  is not admitted again.
- **The leader admits a node before it is used.** A node that reports ready becomes a candidate for slices and for a voter seat once
  its `ADMITTED` is committed; a worker joins the membership after the same step. A node whose reservation is `UNKNOWN`, or that has
  none, is treated as before.
- The admission step runs once a second on the leader, so a join can take up to about one second longer.
