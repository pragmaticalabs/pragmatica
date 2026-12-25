### Changed (2026-12-25 — #4587: CI test groups and Ember shards are balanced on measured wall time)
- **The merge-queue entry waited for `test-group-g3`** (27 to 31 min in five runs) while `test-group-g4` ended after 15 to 19 min. `aether/node` and `aether/aether-deployment` each test for about 20 min alone, which is the floor for the slowest job.
- Thirteen modules move between `g2`, `g3` and `g4`, and the Ember shard weights are the median of five merge-group runs; the same modules and test classes run in the same number of jobs. [verified: `tools/test_ci_test_groups.py`, `tools/test_ember_shard.py`]
- `tools/regen-shard-weights.py` accepts several run ids and weighs each class by its median over them. [verified: `tools/test_regen_shard_weights.py`]
