### Fixed (2026-12-24 — #4049: the deployment engine kept entries for artifact versions that were gone)
- **Three collections of the deployment state machines grew with every new artifact version and never shrank until the leader or the node process rebuilt its model.** The leader kept a sighting time per (node, version) and a retry delay per (node, version) that had failed; every node kept an empty replica index entry per version another node had held.
- The sighting goes with the pair's last key, the retry delay when it is over, and the replica entry with its last row. A running retry delay survives a delete of the application. `[mechanism: Indexer.dropUnkeyedSighting, Failures.dropElapsedDelays, NodeFsmModel.withoutReplica]`
- **Operator:** no action.
