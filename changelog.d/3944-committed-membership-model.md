### Added (2026-12-16 — #3944: Membership is a committed fact; reachability stays per-observer evidence)
- **The committed-membership model now lives beside its code.** The accepted TLA+ model `CommittedMembership` (Round 012)
  and its 16 configs are embedded in the new package `org.pragmatica.aether.deployment.membership.committed`; every action
  without code yet is marked with the lane that codes it, or with why it never will (`NO-CODE`, `ENVIRONMENT`). The
  extracted module equals the accepted one modulo comments and definition order, and all 16 configs are model-checked
  rows in `tools/tla/models.tsv` [mechanism: `tools/tla/extract.py` assembles the module from the fragments; `run.sh`
  checks every row]. A passing config is a bound, not a proof.
- **The leader's pure step for join and departure** (`NodeLifecycle`): static admission, `NodeReady` activation, join
  timeout, unplanned departure, peer-dead notice, leader failover and the quorum heartbeat, each carrying its model
  fragment verbatim. Not wired into the running node yet (lane L5a) [design intent — unverified on the live path].
- A NodeId is admitted once: a NodeId with a committed record in any phase, FREED included, is refused (amendment A-2)
  [mechanism: the `admitStatic` guard; unit-pinned in `NodeLifecycleTest`]. A `NodeReady` activates only the admitted
  life at the record's epoch, so a departed record is never resurrected [mechanism: the `handleNodeReady` guard;
  unit-pinned, including the input only its epoch term refuses]. A record write staged by a replaced leader is refused
  whole by the existing `LeaderTransaction` leader check [mechanism: `KVStore.leaderRefusal`; `RecordTermMonotonicTest`].
