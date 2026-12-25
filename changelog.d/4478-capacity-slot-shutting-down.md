### Fixed (2026-12-25 — #4478: a capacity slot could be returned while the machine behind it was still running)
- **An AWS instance in `shutting-down` was reported as terminated**, so its capacity slot was returned while the guest, and the node in it,
  could still run. It is now reported as stopping; only `terminated`, or EC2 no longer knowing the instance, returns the slot. [verified:
  `AwsComputeProviderTest`] A termination that takes longer than about 2 minutes now raises an operator warning until a later check finds the
  machine gone.
- An empty inventory listing no longer releases the reservation of a node the operator started: such a node records no instance that could be
  read back. The operator's clear and the node's departure still release it. [verified: `CapacityControlledLifecycleTest`,
  `CapacityLifecycleGoldenTest`]
