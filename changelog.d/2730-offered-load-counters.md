### Changed (2026-12-25 - #2730: the offered-load counters cost less under contention)
- The offered-load counters of a slice method are now `LongAdder`s, so calls on many threads no longer contend on one memory word (#2730). A benchmark of the cost per slice call is in `aether/aether-stream-benchmark` (profile `bench-arrivals`).
