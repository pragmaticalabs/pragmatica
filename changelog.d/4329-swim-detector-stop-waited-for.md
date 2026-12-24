### Fixed (2026-12-23 — #4329: a node stop neither waited for a SWIM failure detector that was still starting nor reported it)
- **`stop()` could return while the SWIM port was still bound.** A detector still starting when the stop came was torn down
  by its own start, after `stop()` had returned, and neither the log nor the stop report named it. A node started at once
  on the same port could then fail to bind.
- The detector now follows the rule of the node's other starting components: `stop()` waits for its teardown for up to
  `COMPONENT_TEARDOWN_STOP_BOUND` (5 s); past that the stop report names it as torn down late, and the outcome of the late
  teardown is logged. `[verified: AetherNodeStartStopRaceTest]`
- A failure to stop the SWIM protocol or to close its transport is returned to the stop, or logged where no stop waits for
  it, instead of being dropped. [mechanism: `SwimHealthState` and `CoreSwimHealthDetector.stop()` return the stop outcome to their caller]
