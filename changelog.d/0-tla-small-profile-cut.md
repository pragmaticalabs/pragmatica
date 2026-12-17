### Changed (2026-12-17 — TLA+ small profile cut so every model job fits 30 min)
- **Fsm2Leader, RabiaEpoch, RabiaAdopt keep every fail row and the cheapest pass rows in `small`; the other pass rows move to a full tier** (`full` in the `small` column of `tools/tla/models.tsv`, listed in the new `tools/tla/full-tier.tsv`, run by `run.sh full`). No constant is cut for these three.
- **`DHTDepartureDrain` small rows `waves`, `flapcode`, `flap`, `nocodrain` N=4 to N=3** (`flapcode` pin 18396824 to 316058); the isolation twins of `nocodrain` and `waves` run at N=4 in the full tier.
- **`plan-matrix.py` refuses a models.tsv row that is in no profile** (a `full` row with no `full-tier.tsv` row, or a small cell that is not constants, `-`, `heavy`, `full` or `dropped:<reason>`).
