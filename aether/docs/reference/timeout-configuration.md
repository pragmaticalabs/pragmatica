# Timeout Configuration Reference

Complete reference for configuring timeouts across all Aether subsystems.

## Overview

Every operator-facing timeout in Aether is configurable via TOML using human-readable duration strings. All durations are standardized on `TimeSpan` internally. The centralized `TimeoutsConfig` record groups timeouts by subsystem, ensuring consistent defaults and a single place to tune cluster behavior.

Timeouts are loaded from the `[timeouts]` section of the node TOML configuration file. Any value not specified in TOML uses the compiled default.

## Duration Format

Duration strings support the following units:

| Unit | Suffix | Example |
|------|--------|---------|
| Days | `d` | `"1d"` |
| Hours | `h` | `"2h"` |
| Minutes | `m` | `"5m"` |
| Seconds | `s` | `"30s"` |
| Milliseconds | `ms` | `"500ms"` |
| Microseconds | `us` | `"100us"` |
| Nanoseconds | `ns` | `"1000ns"` |

Compound durations are supported: `"1m30s"`, `"2h30m"`, `"1d12h"`.

Plain numbers without a suffix are treated as seconds: `30` is equivalent to `"30s"`.

**Note:** The `w` (weeks) suffix is supported by `IntervalParser` in `ScheduledTaskManager` for scheduled task intervals, but is NOT supported by `TimeSpan`. Use `"7d"` instead of `"1w"` in timeout configuration.

## Quick Reference Table

All configurable timeouts in a single table, grouped by TOML section.

### `[timeouts.invocation]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `timeout` | `15s` | Maximum time for a single slice invocation |
| `invoker_timeout` | `20s` | Outer timeout wrapping invocation + retry overhead |
| `retry_base_delay` | `100ms` | Not read by any invocation path: a NotSent re-route goes to another instance at once, with no backoff |
| `max_retries` | `3` | Most NotSent re-routes of one slice-to-slice call (see "Retry behavior" below). It never re-sends a call that may have run; `0` or less disables re-routing |

### `[timeouts.forwarding]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `retry_delay` | `200ms` | Delay between HTTP forwarding retries |
| `max_retries` | `3` | Maximum number of forwarding retry attempts |
| `app_timeout` | `5s` | Per-attempt timeout for application HTTP request forwarding to the target node |
| `management_timeout` | `5s` | Per-attempt timeout for management API request forwarding (task-group / any-core targets) |
| `request_budget` | `10s` | Per-request deadline budget minted when a client request enters the app HTTP server. Every waiting layer under the request (forward hops, entity owner-forwards, remote stream reads) caps its own timeout by what remains of this budget, and the remaining budget travels with forwarded requests so a receiver drops work whose sender has already given up. Bounds the total server-side wait for one request; sized under the typical client timeout (e.g. a 30s curl). |
| `management_request_budget` | `10s` | Same budget, minted when a management request is forwarded off-node (leader / task-group / per-node targets). Caps the whole forward chain including ownership-retry loops. |

### `[timeouts.deployment]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `loading` | `2m` | Maximum time for slice loading (downloading + classloader setup) |
| `activating` | `1m` | Maximum time for slice activation (dependency resolution + start) |
| `deactivating` | `30s` | Maximum time for slice deactivation (stop + cleanup) |
| `unloading` | `2m` | Maximum time for slice unloading (classloader teardown) |
| `activation_chain` | `90s` | Maximum time for the full activation chain (all dependencies) |
| `transition_retry_delay` | `2s` | Delay between lifecycle state transition retries |
| `reconciliation_interval` | `30s` | Interval for deployment state reconciliation (CDM) |
| `max_lifecycle_retries` | `60` | Maximum number of lifecycle transition retries |
| `apply_deadline` | `15m` | FSM2 only (the LEGACY engine ignores this key). Longest an open blueprint apply may stay unresolved (not every declared slice ACTIVE), in unpaused time, measured from when the leader first saw it; slice progress does not reset the clock (#970). Past it the apply reaches a terminal: ROLLED_BACK under ALL_OR_NOTHING, FAILED under BEST_EFFORT, cause `apply-deadline-exceeded`, with the `apply-deadline-exceeded` warning. Must be positive. The clock restarts when the leader changes, so leader tenures shorter than the deadline can postpone it indefinitely (see #3120). Recovery: republish or delete the blueprint |
| `apply_schema_pause_max` | `2h` | FSM2 only (ignored by LEGACY). Most time an open schema migration (PENDING or MIGRATING datasource of the blueprint) may pause the `apply_deadline` clock; a FAILED datasource does not pause it. `0` disables the pause. Must not be negative |

### `[timeouts.rolling_update]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `kv_operation` | `30s` | Timeout for KV-Store operations during rolling updates |
| `terminal_retention` | `1h` | How long completed/failed rolling update records are retained |
| `cleanup_grace_period` | `5m` | Grace period before cleaning up old version artifacts |

The automatic-rollback cooldown is not a node timeout: it is cluster-wide policy, set in the committed
cluster TOML under `[rollback] cooldown` (see the deploy guide).

### `[timeouts.cluster]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `hello` | `5s` | Timeout for initial connection handshake between nodes |
| `reconciliation_interval` | `5s` | Interval for cluster state reconciliation |
| `ping_interval` | `1s` | Interval for cluster health check pings |
| `channel_protection` | `15s` | Grace period before closing an idle cluster channel |
| `core_absence` | `10s` | #590 — silence after which a node concludes it has lost the core and **dissolves itself locally** (stops serving, drains). Measured from the last term-accepted `ClusterSyncPing`; a node that has never heard the core is cold-starting and never fences. Must clear the worst-case leader-election gap, since pings originate from the leader and an election is a legitimate silence |
| `offline_buffer_cap` | `30s` (minimum `5s`, refused below) | #1996 — longest **any** frame may wait in a peer's offline buffer while the peer is unreachable; nothing is held for ever. A request with a caller deadline (invocation, HTTP/stream forward, stream replication, command forward) is dropped at the flush once that deadline has passed; every other frame (consensus, DHT, responses, fire-and-forget invocation) is bounded by this cap alone. A dropped frame raises the `offline-frames-expired` operator warning |
| `community_absence` | `20s` | #590 — silence after which the **core** stops counting a member as live and re-places its community's slices. Measured from the last `ClusterSyncPong`. Replaces the community's own self-reported member count, which freezes rather than expires under partition |

> **`core_absence` must be strictly less than `community_absence`** — the config load **refuses** an
> inverted or equal pair rather than clamping it. This is the no-double-active ordering: the community
> has to stop serving before the core hands its work to other nodes, and the gap between the two is the
> hand-off margin. Both defaults are multiples of the 1s `ping_interval`, the cadence at which the
> evidence actually arrives; a threshold below that interval would fence on a single missed ping.

### `[timeouts.consensus]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `sync_retry_interval` | `5s` | Interval for retrying consensus state synchronization |
| `cleanup_interval` | `60s` | Interval for cleaning up old consensus phases |
| `proposal_timeout` | `8s` | Maximum time to wait for a consensus proposal to complete |

### `[timeouts.election]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `base_delay` | `2s` | Base delay before initiating leader election |
| `per_rank_delay` | `1s` | Additional delay per node rank (stagger elections) |
| `retry_delay` | `500ms` | Delay between election retry attempts |

### `[timeouts.swim]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `period` | `1s` | SWIM protocol round period |
| `probe_timeout` | `500ms` | Timeout for direct and indirect SWIM probes |
| `suspect_timeout` | `10s` | Duration a node stays in SUSPECT state before being declared DEAD |

### `[timeouts.observability]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `metrics_sliding_window` | `2h` | Retention window for metrics history |
| `event_loop_probe` | `100ms` | Interval for event loop lag probing |
| `sampler_recalculation` | `5s` | Interval for recalculating adaptive sampling rates |
| `invocation_cleanup` | `60s` | Interval for cleaning up stale invocation tracking entries |
| `trace_store_capacity` | `50000` | Maximum number of traces in the ring buffer (count, not duration) |
| `alert_history_size` | `100` | Maximum number of alerts retained in history (count, not duration) |

### `[timeouts.dht]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `operation` | `30s` | Timeout for individual DHT get/put operations |
| `anti_entropy_interval` | `30s` | Interval for anti-entropy digest exchange between replicas |

### `[timeouts.worker]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `heartbeat_interval` | `500ms` | Interval for worker heartbeat messages to governor |
| `heartbeat_timeout` | `2s` | Time without heartbeat before a worker is considered unhealthy |
| `metrics_aggregation` | `5s` | Interval for aggregating worker metrics |

### `[timeouts.security]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `websocket_auth` | `5s` | Maximum time for WebSocket authentication handshake |
| `dns_query` | `10s` | Timeout for DNS resolution queries |
| `cert_renewal_retry` | `1h` | Delay between certificate renewal retry attempts on failure |

### `[timeouts.repository]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `http_timeout` | `30s` | Timeout for HTTP artifact downloads from remote repositories |
| `locate_timeout` | `10s` | Timeout for locating artifacts in local repository |

### `[timeouts.scaling]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `evaluation_interval` | `1s` | Interval for auto-scaler evaluation tick |
| `warmup_period` | `30s` | Suppression period after slice activation before scaling decisions |
| `slice_cooldown` | `10s` | Minimum time between scaling actions for a single slice |
| `community_cooldown` | `60s` | Minimum time between scaling actions for a worker community |
| `auto_heal_startup_cooldown` | `15s` | Delay before the leader's first formation check after activation (`ClusterTopologyManagerRecord.activateWithFormation`). Reaches the runtime via `Main.resolveAutoHeal` (#675). |
| `auto_heal_provisioning_timeout` | `60s` | Window an auto-heal replacement is granted to boot and join; also the provisioning-circuit backoff once three consecutive provisions fail, the drain grace before the leader reaps a drained node, and the reap re-check interval (`ClusterTopologyManagerRecord`). Reaches the runtime via `Main.resolveAutoHeal` (#675). |
| `auto_heal_swim_hints_ttl` | `15s` | How long a one-shot SWIM suspect keeps a node SUSPECTED in the quiesce health hint before the hint decays (`MembershipFsm`, #68); the membership state itself is unaffected. Reaches the runtime via `Main.resolveAutoHeal` (#675). |

**`auto_heal_retry` was removed (#675).** It parsed into `TimeoutsConfig` and no code path read it;
the runtime's auto-heal reconcile cadence is not a configured value. A leftover `auto_heal_retry` line
is ignored like any other unknown key in `aether.toml` (the node config has no unknown-key gate);
`[operations.auto_heal]` tunables in the CLUSTER config, by contrast, are refused at bootstrap (PF-26)
because that parser can. The three `auto_heal_*` keys above are the three auto-heal timings the runtime
honours, and all three are wired: `auto_heal_startup_cooldown = "42s"` reaches `AutoHealConfig.startupCooldown()`,
`auto_heal_provisioning_timeout = "42s"` reaches the provisioning-circuit backoff and
`auto_heal_swim_hints_ttl = "42s"` reaches the SUSPECTED-hint decay (`MainAutoHealResolutionTest`). Their
defaults are `AutoHealConfig`'s own constants, so an absent key and the runtime default cannot disagree.

### `[timeouts.storage_maintenance]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `interval` | `5m` | Cadence of the periodic storage maintenance tick (`StorageMaintenanceDriver`) that runs tier demotion, tier promotion and garbage collection, in that order; on startup `AetherNode` logs `Storage maintenance enabled: demotion+promotion+GC cadence=<interval>, storage setups=<names>`. The promotion cycle runs on its own thread, so a slow shared-tier read never delays the tick, and a tick that finds the previous cycle still running skips promotion |

### Other Timeout-Related Configuration

These timeouts live outside `[timeouts]` for historical reasons but use the same duration format:

| Section | TOML Key | Default | Description |
|---------|----------|---------|-------------|
| `[dht.replication]` | `cooldown_delay` | `10s` | Delay after node startup before upgrading to target RF (also accepts legacy `cooldown_delay_ms` in milliseconds) |

## Request Path Timeouts

When a client request arrives at an Aether node, it passes through a chain of timeouts:

```
Client Request
  |
  v
[timeouts.forwarding] app_timeout = 5s   <-- HTTP forwarding to target node (per-attempt)
  |
  v
[timeouts.invocation] timeout = 15s      <-- Slice method execution
  |
  v
[timeouts.invocation] invoker_timeout = 20s  <-- Outer wrapper (includes retry overhead)
```

**Constraint:** `invoker_timeout` (20s) > `timeout` (15s) > `forwarding.app_timeout` (5s)

The 5-second gap between `invoker_timeout` and `timeout` accommodates retry delays and routing overhead. The forwarding timeout is shorter because it covers only the network hop, not the execution.

**Retry behavior (slice-to-slice invocation, #2807).** The runtime never re-sends a slice-to-slice call that may
have reached its target. The guarantee, per outcome of a typed request/response call:

- **Not sent** (the transport refused the write: back-pressure, no peer state, or an encode failure): the call
  fails at once with `ForwardError.NotSent` instead of waiting out its timeout, and is re-routed to another
  instance chosen by the normal endpoint selection, excluding every instance that refused it. At most
  `max_retries` (default 3) re-routes per call, and none once the caller's deadline has passed. When no other
  instance is left, the call fails with the `NotSent` itself. `[mechanism: a refused WriteOutcome proves the
  frame never left this node (ClusterNetwork.send contract); SliceInvoker re-routes only on ForwardError.NotSent]`
  `[verified: aether/aether-invoke/src/test/java/org/pragmatica/aether/invoke/SliceInvokerNotSentRerouteTest.java,
  unit level with a stub transport]`
- **Outcome unknown** (the write was accepted, including a dead connection whose frame sits in the offline buffer,
  and no answer arrived in time): one timeout failure, never re-sent.
- **Target departed after the send:** one `SliceInvokerError.TargetDeparted` failure, never re-sent.
- **The callee answered with a failure:** surfaced as it is, never re-sent.

A caller that knows its operation is idempotent may retry an unknown outcome itself; the runtime does not,
because a non-idempotent call must not run twice. Fire-and-forget calls and completion-awaited calls (scheduled
tasks) are never re-routed. Forwarding failures retry up to `forwarding.max_retries` (3) times with a fixed
`retry_delay` (200ms), under the forwarding path's own rules.

**Which version an internal call reaches.** A slice-to-slice call goes only to an instance of exactly the artifact
version the caller names, in every form (typed, fire-and-forget, completion-awaited, key-routed, re-routed). An
active rollout does not move it. When that version has no registered instance, the call fails.

**What a fire-and-forget caller learns.** To a remote callee it is told success once a node is chosen and the request
handed to the transport. The hand-over is not acknowledged, so the caller learns nothing about what happens next: a
refused write, or a node that no longer hosts the named version, still reads as success and the call does not run.
A typed or completion-awaited call to such a node fails with `Slice not found`.

**The request budget caps the forward chain.** The per-layer timeouts above are ceilings for a single
attempt; without a shared budget they *stack* — hops × retries × downstream forwards can add up to
minutes of server-side work for a client that gave up after 30 seconds. `request_budget` (default
10s) is minted once when the request enters the app HTTP server, and the layers that consume it take
`min(own timeout, remaining budget)`:

- each forward hop gets `min(app_timeout, remaining / attempts-left)` — counting an outer retry
  loop's attempts too — and the hunt stops with a typed failure when less than 200ms remains;
- the remaining budget rides on the forwarded message, so a receiving node refuses (rather than
  dispatches) a request whose sender has already timed out — under 50ms remaining, the answer
  cannot arrive before the sender's hop timer fires — and re-binds the budget for its local
  dispatch;
- entity owner-forwards refuse below a 50ms floor and cap their correlation wait by the remainder;
- remote stream reads and publishes cap their ack waits, including the shared forward-publish
  retry ladder (which also stops retrying once the backoff would outlive the budget).

**Not yet budgeted:** the invocation-layer timeouts (`timeout`/`invoker_timeout`, east-west slice
invocation) — capping them requires budget propagation on the invoke wire message; and the entity
forward message itself carries no budget, so the owner-side apply of a forwarded entity command
runs unbudgeted. Both are recorded follow-ups.

Background work (schedulers, reconcilers — anything outside a client request) carries no budget and
keeps the full per-layer defaults.

## Cluster Infrastructure

### SWIM Failure Detection

SWIM provides failure detection with sub-second accuracy:

```
period (1s)  ──> probe_timeout (500ms) ──> suspect_timeout (10s) ──> DEAD
```

Every `period`, each node probes one random peer. If the direct probe fails within `probe_timeout`, indirect probes are sent through K other nodes. If all probes fail, the target enters SUSPECT state. After `suspect_timeout` without a successful probe, the node is declared DEAD and removed from the cluster.

Typical detection latency: 1-2 seconds (vs 15s-2min with TCP disconnect detection).

### Consensus Timing

| Timeout | Purpose |
|---------|---------|
| `proposal_timeout` (8s) | Maximum time for a single Rabia consensus round |
| `sync_retry_interval` (5s) | Catches up nodes that fell behind |
| `cleanup_interval` (60s) | Removes phases older than 100 behind current |

### Leader Election

Election timing uses staggered delays to minimize contention:

```
Total delay = base_delay (2s) + (rank * per_rank_delay (1s))
```

Node with rank 0 (lowest NodeId) starts election after 2 seconds. Rank 1 starts after 3 seconds. This ensures deterministic, contention-free elections. On retry, `retry_delay` (500ms) is used.

### Channel Protection

`channel_protection` (15s) prevents premature closure of cluster TCP channels. After a node departs, its channel remains open for this duration to allow in-flight messages to drain.

## Deployment Lifecycle

### Slice State Machine Timeouts

Each lifecycle transition has its own timeout:

```
DOWNLOADING ──> LOADING (2m) ──> ACTIVATING (1m) ──> ACTIVE
                                                        |
UNLOADED <── UNLOADING (2m) <── DEACTIVATING (30s) <────┘
```

If any transition exceeds its timeout, the slice transitions to FAILED. The `max_lifecycle_retries` (60) with `transition_retry_delay` (2s) controls automatic recovery attempts.

### Activation Chain

`activation_chain` (90s) is the time budget for the slice's post-loading activation sub-chain (registering for invocation, publishing topic/stream subscriptions and scheduled tasks, config registration, route publication, and transitioning to ACTIVE) — it does not include the separate `loading` phase timeout. A slice with many dependencies needs the chain timeout to cover the cumulative activation time across that sub-chain.

### Rolling Updates

| Timeout | Purpose |
|---------|---------|
| `kv_operation` (30s) | KV-Store reads/writes during update orchestration |
| `cleanup_grace_period` (5m) | Old version artifact cleanup after successful update |
| `terminal_retention` (1h) | How long completed update records stay visible in API |

## Scaling and Control

| Timeout | Purpose |
|---------|---------|
| `evaluation_interval` (1s) | How often the auto-scaler evaluates metrics |
| `warmup_period` (30s) | Suppresses scaling decisions for newly activated slices |
| `slice_cooldown` (10s) | Prevents rapid scale up/down oscillation per slice |
| `community_cooldown` (60s) | Prevents rapid scaling across a worker community |
| `auto_heal_startup_cooldown` (15s) | Formation-check delay after leader activation — see `[timeouts.scaling]` above (#675). |
| `auto_heal_provisioning_timeout` (60s) | Replacement boot window, provisioning-circuit backoff, drain grace — see `[timeouts.scaling]` above (#675). |
| `auto_heal_swim_hints_ttl` (15s) | SUSPECTED-hint decay in the quiesce gate — see `[timeouts.scaling]` above (#675). |

## Data Layer

| Timeout | Purpose |
|---------|---------|
| `dht.operation` (30s) | Timeout for individual DHT get/put operations |
| `dht.anti_entropy_interval` (30s) | How often replicas exchange CRC32 digests to detect drift |
| `dht.replication.cooldown_delay` (10s) | Startup delay before upgrading from RF=1 to target RF |

Anti-entropy runs periodically: each node compares partition digests with its replica peers. Mismatches trigger targeted data migration. The `operation` timeout bounds individual get/put calls during both normal operation and repair.

## Observability

| Timeout | Purpose |
|---------|---------|
| `metrics_sliding_window` (2h) | How long historical metrics are retained |
| `event_loop_probe` (100ms) | Frequency of event loop lag measurement |
| `sampler_recalculation` (5s) | How often adaptive sampling rates are adjusted |
| `invocation_cleanup` (60s) | Cleanup interval for stale invocation tracking entries |
| `trace_store_capacity` (50,000) | Maximum traces in the ring buffer |
| `alert_history_size` (100) | Maximum alerts retained in history |

## Security

| Timeout | Purpose |
|---------|---------|
| `websocket_auth` (5s) | WebSocket clients must authenticate within this window |
| `dns_query` (10s) | DNS resolution timeout for node discovery |
| `cert_renewal_retry` (1h) | Retry interval when certificate renewal fails |

## Repository

| Timeout | Purpose |
|---------|---------|
| `http_timeout` (30s) | Maximum time for downloading artifacts from remote Maven repositories |
| `locate_timeout` (10s) | Maximum time for locating artifacts in local repository |

## Configuration Profiles

### Low-Latency Profile

Aggressive timeouts for fast failure detection and quick recovery. Suitable for latency-sensitive workloads with reliable infrastructure.

```toml
[timeouts.invocation]
timeout = "10s"
invoker_timeout = "15s"
retry_base_delay = "50ms"
max_retries = 2

[timeouts.forwarding]
retry_delay = "100ms"
max_retries = 2

[timeouts.swim]
period = "500ms"
probe_timeout = "250ms"
suspect_timeout = "2s"

[timeouts.cluster]
hello = "3s"
reconciliation_interval = "3s"
ping_interval = "500ms"
channel_protection = "10s"

[timeouts.scaling]
evaluation_interval = "500ms"
warmup_period = "15s"
slice_cooldown = "5s"

[timeouts.observability]
event_loop_probe = "50ms"

[timeouts.forwarding]
app_timeout = "3s"
```

### High-Throughput Profile

Relaxed timeouts with larger windows. Suitable for batch processing or high-volume workloads where occasional latency spikes are acceptable.

```toml
[timeouts.invocation]
timeout = "60s"
invoker_timeout = "90s"
retry_base_delay = "200ms"
max_retries = 5

[timeouts.forwarding]
retry_delay = "500ms"
max_retries = 5

[timeouts.deployment]
loading = "5m"
activating = "3m"
activation_chain = "5m"

[timeouts.swim]
period = "2s"
probe_timeout = "1s"
suspect_timeout = "10s"

[timeouts.scaling]
evaluation_interval = "5s"
warmup_period = "60s"
slice_cooldown = "30s"
community_cooldown = "120s"

[timeouts.observability]
metrics_sliding_window = "6h"
trace_store_capacity = 200000
```

### Resilient Profile

Generous retries and long retention. Suitable for clusters with unreliable network or nodes that may experience transient failures.

```toml
[timeouts.invocation]
timeout = "45s"
invoker_timeout = "60s"
retry_base_delay = "500ms"
max_retries = 5

[timeouts.forwarding]
retry_delay = "1s"
max_retries = 5

[timeouts.deployment]
loading = "5m"
activating = "3m"
deactivating = "2m"
unloading = "5m"
activation_chain = "5m"
transition_retry_delay = "5s"
max_lifecycle_retries = 120

[timeouts.rolling_update]
kv_operation = "60s"
terminal_retention = "6h"
cleanup_grace_period = "15m"

[timeouts.cluster]
hello = "10s"
reconciliation_interval = "10s"
channel_protection = "30s"

[timeouts.consensus]
sync_retry_interval = "10s"
proposal_timeout = "10s"

[timeouts.swim]
period = "2s"
probe_timeout = "1s"
suspect_timeout = "15s"

[timeouts.scaling]
auto_heal_startup_cooldown = "30s"
auto_heal_provisioning_timeout = "90s"
auto_heal_swim_hints_ttl = "20s"

[timeouts.security]
cert_renewal_retry = "30m"

[timeouts.observability]
metrics_sliding_window = "12h"
alert_history_size = 500
trace_store_capacity = 100000
```

## Interaction Effects

Certain timeouts have ordering constraints. Violating these constraints may cause unexpected behavior such as premature timeouts or retries that never have time to complete.

| Constraint | Reason |
|------------|--------|
| `invoker_timeout` > `invocation.timeout` | Invoker wraps invocation; must allow time for retries |
| `invocation.timeout` > `forwarding.app_timeout` | Forwarding is one step within invocation |
| `worker.heartbeat_timeout` > `worker.heartbeat_interval` | Must allow at least one heartbeat cycle |
| `swim.suspect_timeout` > 2 x `swim.period` | Node needs at least two probe rounds before being declared dead |
| `swim.period` > `swim.probe_timeout` | Probe must complete within a single round |
| `deployment.activation_chain` >= `deployment.activating` | Chain covers one or more activations |
| `consensus.cleanup_interval` > `consensus.sync_retry_interval` | Sync must have time to catch up before cleanup runs |
| `scaling.warmup_period` > `scaling.evaluation_interval` | Multiple evaluations should occur during warmup |
| `scaling.community_cooldown` >= `scaling.slice_cooldown` | Community-level decisions should be less frequent |
| `election.base_delay` > `election.retry_delay` | Initial election should take longer than retries |

---

*Last updated: 2026-03-16 (v0.20.0)*
