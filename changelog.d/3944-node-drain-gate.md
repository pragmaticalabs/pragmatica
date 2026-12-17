### Added (2026-12-17 — #3944: membership Wave 1 node drain gate)
- **The node's pure drain gate** (`NodeDrainGate`): the node-side drain actions of the model `CommittedMembership`
  (start the push, drop a stale command, SAFE_HALT and AT_RISK reports, drop a stale PushAck, local lease expiry), each
  carrying its model fragment verbatim. Not wired into the running node yet (lane L6b) [design intent — unverified on
  the live path].
- A node that holds a copy reports SAFE_HALT only after a PushAck addressed to it for its current drain arrived
  (NoLastCopyLoss, node half) [mechanism: the `safeReport` guard; unit-pinned in `NodeDrainGateTest`, mutant-checked].
- A drain command starts a push only for the node's applied record epoch and its current boot, and only once the node
  applied the ring view the command was issued under; a command ahead of that view waits for it (membership.md:283,
  M-1(i)) [mechanism: the `isStartable` guard; unit-pinned, one failing input per conjunct, mutant-checked].
