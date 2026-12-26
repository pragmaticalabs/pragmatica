### Fixed (2026-12-23 — #4373: `NodeFsmFailedStepRecoveryTest` timed out waiting for the slice to become ACTIVE)
- **Test defect, no product change.** The test advanced the clock past the recovery period, which also fired the failed step's write probe; a recovery
  landing in the middle of the probe's chain met a test slice store that reported nothing loaded, so the slice was recorded FAILED. The test now fires
  the recovery alone, and a second test forces the mid-chain order with the slice store reporting the load.
