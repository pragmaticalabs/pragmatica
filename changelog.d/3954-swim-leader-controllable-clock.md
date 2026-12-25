### Changed (2026-12-25 — #3954: failure detection and leader election tests run on the controllable clock)
- **Eight test classes (99 tests) no longer wait on real time** and keep the same test names; observation spans are unchanged.
- Leader election reads elapsed time through the shared time source instead of `System.nanoTime()` `[mechanism: LeaderElectionState]`.
