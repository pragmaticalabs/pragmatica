### Fixed (2026-12-21 — #4281: EmberObserverQuorumLossWiringTest timed out waiting for a heal end state the product never reaches)
- **The test waited for the voter roster to equal the survivors captured at the kill, a roster the heal reaches only in one
  kill order and only until the leader's deficit provisioning seats a replacement core.** When both deaths commit before
  the observer is added, the three remaining voters plus the observer are no full selection of the desired 5, so the
  observer is seated only beside the replacement, and the end state is the five live cores. The test now waits until every
  live node, read per poll, installs exactly the live nodes.
  [verified: aether/ember EmberObserverHealTrajectoryTest, both kill orders driven over the production CoreVoterReconciler]
- The product is unchanged: in CI job 157088344590 the heal seated the five live cores 25 s after the second kill.
