### Fixed (2026-12-25 — #4478: a capacity slot could be returned while the machine behind it was still running)
- **An AWS instance in `shutting-down` was reported as terminated**, so its capacity slot could be returned, when the label listing came back
  empty, while the guest, and the node in it, could still run. It is now reported as stopping; only `terminated`, or EC2 no longer knowing the instance, returns the slot. [verified:
  `AwsComputeProviderTest`] A termination that takes longer than about 2 minutes now raises an operator warning until a later check finds the
  machine gone.
- An empty inventory listing no longer releases the reservation of a node the operator started: such a node records no instance that could be
  read back. The operator's clear and the node's departure still release it. [verified: `CapacityControlledLifecycleTest`,
  `CapacityLifecycleGoldenTest`]
- On AWS a node replacement, and its rollback, now finishes only when the retired instance is `terminated`; before, `shutting-down` was enough. An instance still in `shutting-down` after the retiring budget (5 minutes by default) ends the replacement as `FAILED_KEPT_BOTH`: settle it once the instance is gone.
- A clear without force is refused while the node's instance is `shutting-down`.
