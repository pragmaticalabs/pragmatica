### Changed (2026-12-25 — #4587: CI test groups and Ember shards are balanced on measured wall time)
- **The merge-queue entry waited for `test-group-g3`** (median 30.7 min) while `test-group-g4` ended after 15.2 min.
- Thirteen modules move between `g2`, `g3` and `g4`, and the Ember shard weights are the median of five merge-group runs; the same modules and test classes run in the same number of jobs. [verified: `tools/test_ci_test_groups.py`, `tools/test_ember_shard.py`]
- `tools/regen-shard-weights.py` accepts several run ids and weighs each class by its median over them. [verified: `tools/test_regen_shard_weights.py`]
