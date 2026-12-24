### Fixed (2026-12-23 — #4061: the all-instances-failed alert reached no webhook, was not listed and never cleared)
- **The all-instances-failed alert now follows the other alerts' lifecycle** (#4061). The leader forwards it once to the configured alert webhooks (`SLICE_ALL_INSTANCES_FAILED`) and lists it in `GET /api/alerts` with `source: "slice_failure"` until the failed method records a success again, on the failed version or, when that version has no instance left, on another version of the slice, or until the slice's deployment target is removed. A repeat report while it is still listed sends nothing.
- **What it does not do.** No resolution webhook is sent. Silence does not clear the alert: a method that gets no more traffic stays listed. Alert state is held by the leader only and is not replicated: a node that loses leadership drops it, and the new leader raises it again only after it observes the failures itself.

### Fixed (2026-12-23 — #4061 folded findings: node-health webhooks, alerts left after threshold removal)
- **Node-health alerts now reach the alert webhooks.** Each node that observes a confirmed death forwards its alert once per raise; a re-observation sends nothing. Before, they were listed only.
- **Removing a threshold ends that metric's active alerts.** They leave `GET /api/alerts`, and `THRESHOLD_CLEARED` is written with `reason: threshold_removed`. Before, they stayed listed with nothing left to clear them.
- **A departed node's threshold alerts end.** They end when the observing node's membership declares it dead (`THRESHOLD_CLEARED`, `reason: node_departed`), and its retained metrics raise none until it is a member again. Missing or stale metrics alone end nothing.
- **Undeploying a slice ends its all-instances-failed alert.** The removal of the slice's deployment target ends it; absent or stale instance rows alone do not.
- **A webhook URL that does not parse fails that delivery.** Before, it threw into the caller that raised the alert.

