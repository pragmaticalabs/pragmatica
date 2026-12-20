### Added
- Membership Wave 1 (L5b1, A-6): `RingStateKey`/`RingStateValue`/`RingFence` wire types for the per-ring state a new leader reads at activation (`ringEpoch`, last `drainSeq`, push-lease fence), pinned at tags 3147..3149; the GLOBAL ring state refuses a `ringEpoch` (C-L5B-3). The membership slice writes the GLOBAL row (L5b2).
