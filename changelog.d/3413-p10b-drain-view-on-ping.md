### Changed (2026-11-29 - #3413: the drain view rides the cluster-sync ping, the leader stamps it, the own-record tick is removed)
- **`ClusterSyncMessage.ClusterSyncPing` gains a final `Option<DrainView>` component** (the wire changes; the older constructors delegate to the full one with `Option.none()`). The wire-assignment baseline records the new shape; the generation stays 18.
- **`DrainViewStamp` (aether-metrics) stamps the leader's view onto the ping**; `ClusterSyncContext` holds the received view through a holder setter, and `ClusterSyncAssembly` wires both. A receiver offers a received view to its `DrainViewHolder`, which keeps the higher revision only.
- **`DrainAssembly` no longer ticks its own drain record**: the derived mirror is written only from the writer's commit.
- **Evidence:** `DrainViewStampTest` (stamp, broadcast, receive), `DrainViewWireTripwireTest`, `ClusterSyncPingTest` (codec round trips), `ClusterSyncWiringTest`, `WireAssignmentTripwireTest`.
