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

The automatic-rollback cooldown is not a node timeout: it is cluster-wide policy, set in the committed
cluster TOML under `[rollback] cooldown` (see the deploy guide).

### `[timeouts.cluster]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `hello` | `5s` | Timeout for initial connection handshake between nodes |
| `reconciliation_interval` | `5s` | Interval for cluster state reconciliation |
| `ping_interval` | `1s` | Interval for cluster health check pings |
| `channel_protection` | `15s` | Grace period before closing an idle cluster channel |
| `core_absence` | `10s` | #590 — silence after which a node concludes it has lost the core and **dissolves itself locally** (stops serving, drains). Measured from the last term-accepted `ClusterSyncPing`; a node that has never heard the core is cold-starting and never fences. Must clear the worst-case leader-election gap, since pings originate from the leader and an election is a legitimate silence. The drain that follows ends within 5 s (not configurable, #3374): a request that runs longer on the cut-off worker is killed |
| `offline_buffer_cap` | `30s` (minimum `5s`, refused below) | #1996 — longest **any** frame may wait in a peer's offline buffer while the peer is unreachable; nothing is held for ever. A request with a caller deadline (invocation, HTTP/stream forward, stream replication, command forward) is dropped at the flush once that deadline has passed; every other frame (consensus, DHT, responses, fire-and-forget invocation) is bounded by this cap alone. A dropped frame raises the `offline-frames-expired` operator warning |
| `community_absence` | `20s` | #590 — silence after which the **core** reads a member as absent. Measured from the last `ClusterSyncPong`. It does not time the re-placement of slices: that follows the Dead verdict, see below. Replaces the community's own self-reported member count, which freezes rather than expires under partition |

> **The worker stop bound must be strictly less than `community_absence`** — the config load **refuses**
> anything else rather than clamping it. The stop bound is the latest time a running worker process stops after it
> lost the core: `core_absence` + 2 x `ping_interval` + the 5 s drain grace, 17 s at the defaults (#3374). A pair
> such as `core_absence = 14s`, `community_absence = 20s` was accepted before and is refused now. The gap is a
> timing margin, not a no-double-active guarantee.
>
> **`core_absence` + 2 x `ping_interval` must be strictly less than 30 s** (12 s at the defaults); the config load
> refuses anything else (#3374). 30 s after a core removed a node, it accepts that node's connection again. A worker
> that has not fenced itself by then would hear a core again and can keep running beside its replacement long after the stop bound; only the quorum-loss fence may still stop it.
> A pair such as `core_absence = 40s`, `community_absence = 60s` was accepted before and is refused now. The 30 s is
> not configurable.
>
> **Slices of a worker declared Dead or found stale are placed again after the stop bound**, counted from the commit of the
> departure record: 17 s at the defaults, and a longer `core_absence` or `ping_interval` lengthens it. The cases this
> does not cover are in [known limitations](known-limitations.md).
>
> Both defaults are multiples of the 1s `ping_interval`, the cadence at which the
> evidence actually arrives; a threshold below that interval would fence on a single missed ping.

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
| `suspect_timeout` | `10s` | Base duration a node stays in SUSPECT state before it can be declared FAULTY; the evidence rule in [SWIM Failure Detection](#swim-failure-detection) must also hold |

### `[timeouts.observability]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `metrics_sliding_window` | `2h` | Retention window for metrics history |
| `event_loop_probe` | `100ms` | Interval for event loop lag probing |
| `invocation_cleanup` | `60s` | Interval for cleaning up stale invocation tracking entries |

### `[timeouts.dht]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `operation` | `30s` | Timeout for individual DHT get/put operations |
| `anti_entropy_interval` | `30s` | Interval for anti-entropy digest exchange between replicas |

### `[timeouts.scaling]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `auto_heal_startup_cooldown` | `15s` | Delay before the leader's first formation check after activation (`ClusterTopologyManagerRecord.activateWithFormation`). Reaches the runtime via `Main.resolveAutoHeal` (#675). |
| `auto_heal_provisioning_timeout` | `60s` | Window an auto-heal replacement is granted to boot and join; also the provisioning-circuit backoff once three consecutive provisions fail, the drain grace before the leader reaps a drained node, and the reap re-check interval (`ClusterTopologyManagerRecord`). Reaches the runtime via `Main.resolveAutoHeal` (#675). |
| `auto_heal_swim_hints_ttl` | `15s` | How long a one-shot SWIM suspect keeps a node SUSPECTED in the quiesce health hint before the hint decays (`MembershipFsm`, #68); the membership state itself is unaffected. Reaches the runtime via `Main.resolveAutoHeal` (#675). |

**`auto_heal_retry` was removed (#675).** It parsed into `TimeoutsConfig` and no code path read it;
the runtime's auto-heal reconcile cadence is not a configured value. A leftover `auto_heal_retry` line
is refused at load like any other unknown key in a node-owned section (#3922), and so are
`[operations.auto_heal]` tunables in the CLUSTER config, at bootstrap (PF-26). The three `auto_heal_*` keys above are the three auto-heal timings the runtime
honours, and all three are wired: `auto_heal_startup_cooldown = "42s"` reaches `AutoHealConfig.startupCooldown()`,
`auto_heal_provisioning_timeout = "42s"` reaches the provisioning-circuit backoff and
`auto_heal_swim_hints_ttl = "42s"` reaches the SUSPECTED-hint decay (`MainAutoHealResolutionTest`). Their
defaults are `AutoHealConfig`'s own constants, so an absent key and the runtime default cannot disagree.

### `[timeouts.storage_maintenance]`

| TOML Key | Default | Description |
|----------|---------|-------------|
| `interval` | `5m` | Cadence of the periodic storage maintenance tick (`StorageMaintenanceDriver`) that runs tier demotion, tier promotion and garbage collection, in that order; on startup `AetherNode` logs `Storage maintenance enabled: demotion+promotion+GC cadence=<interval>, storage setups=<names>`. The promotion cycle runs on its own thread, so a slow shared-tier read never delays the tick, and a tick that finds the previous cycle still running skips promotion |

### Removed keys (#3922)

These 25 keys were parsed and never read by any node component. Since rc6 the node layer refuses a file that
sets any of them, with an error naming the key and `removed in rc6`; delete the line to load the file.

| Section | Removed keys |
|---------|--------------|
| `[timeouts.invocation]` | `retry_base_delay` |
| `[timeouts.rolling_update]` | `kv_operation`, `terminal_retention`, `cleanup_grace_period` |
| `[timeouts.consensus]` | `sync_retry_interval`, `cleanup_interval`, `proposal_timeout`, `phase_stall_check`, `git_persistence` |
| `[timeouts.observability]` | `sampler_recalculation`, `trace_store_capacity`, `alert_history_size`, `dashboard_broadcast` |
| `[timeouts.worker]` | `heartbeat_interval`, `heartbeat_timeout`, `metrics_aggregation` |
| `[timeouts.security]` | `websocket_auth`, `dns_query`, `cert_renewal_retry` |
| `[timeouts.repository]` | `http_timeout`, `locate_timeout` |
| `[timeouts.scaling]` | `evaluation_interval`, `warmup_period`, `slice_cooldown`, `community_cooldown` |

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

SWIM is the failure detector: it probes peers over UDP.

```
period (1s)  ──> probe_timeout (500ms) ──> SUSPECT ──> suspect_timeout (10s) ──> FAULTY
```

Every `period`, each node probes one random peer. If the direct probe fails within `probe_timeout`, indirect probes are sent through K other nodes. If all probes fail, the target enters SUSPECT state. When the suspicion window ends, the observer declares the node FAULTY only with enough evidence; `suspect_timeout` is the base of that window, which grows with the cluster size and shrinks as more nodes accuse the same peer. For a peer that was healthy before, enough evidence is one of:

- two different nodes whose own probes of the peer failed (the observer can count as one of them). If the observer's transport also reports the peer lost or unresponsive, the window is 3 s;
- the observer's own failed probe together with its transport reporting the peer lost or unresponsive. This is one observer only, so its window is not shortened to 3 s. It lets the last two nodes reach a verdict.

Without that evidence the node stays SUSPECT and is probed on. A lost link counts as evidence for as long as it is down, but it shortens the window only until the peer's first sign of life. These rules cover a suspicion that runs out at the observer itself; a process replaced under the same node id is declared FAULTY at once.

A node decides about itself sooner: a core stops counting a voter toward its own majority once its own probe of that voter failed, its transport reports the voter lost or unresponsive, and the suspicion is 3 s old. This changes no member state and is not gossiped; an answer from the voter or the restored link ends it.

The nominal time for SWIM to declare a dead node is about 10.5 s (see [guarantees](guarantees.md)).

#### Time to Dead for a silent node that is still connected

A node can stop answering while its connections stay open (a hung process, a partial network failure). A node is *Dead* for an observer when the observer's membership view no longer counts it, and that time differs from observer to observer. The times below hold for default settings only. They move with `ping_interval` (`[timeouts.cluster]`, default 1 s), [`split_timeout`](../architecture/14-consistency-and-partitions.md) (default 15 s), `swim.period`, `swim.probe_timeout` and `swim.suspect_timeout`. Several detectors race to produce the result, so no formula is given for another value of these settings. The threshold of three missed pings, the 3 s suspicion window and the 1 s presence sample are fixed.

**Measured, 5 repetitions per cell, simulated silence.** The values are approximate; they are not a guaranteed bound. They were measured before a verdict needed the evidence described above and have not been measured again since.

| Before the silence | Observer | With default settings | Measured |
|---|---|---|---|
| Node was healthy | Leader | about 9 s or less | 5.2-8.3 s |
| Node was healthy | Every other node | about 20 s | 16.0-18.9 s |
| Node was never seen healthy (measured at cluster start) | Every node, leader included | about 16-17 s, counted from the first connection | 15.9-16.3 s |

For the other survivors, with the default `suspect_timeout`, a node reads Dead about `split_timeout` after that observer first suspects it. A shorter `suspect_timeout` can make it much earlier (about 5.5 s measured at 3 s).

A shorter `suspect_timeout` makes the cluster replace a node's work sooner, but the silent node itself stops no sooner than its `split_timeout` (default 15 s), so both can work for longer at the same time (scheduled tasks can overlap).

Conditions: 3 and 5 core nodes in one process over loopback, default SWIM and `split_timeout` settings on the observers, `ping_interval` 1 s. The silent node's health probes and application traffic were dropped while its connections and timers kept running. The silent node's own `split_timeout` was raised so that it did not drain itself during the measurement. Other hardware, load or settings give other values.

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

## Scaling and Control

| Timeout | Purpose |
|---------|---------|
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
| `invocation_cleanup` (60s) | Cleanup interval for stale invocation tracking entries |

## Configuration Profiles

### Low-Latency Profile

Aggressive timeouts for fast failure detection and quick recovery. Suitable for latency-sensitive workloads with reliable infrastructure.

```toml
[timeouts.invocation]
timeout = "10s"
invoker_timeout = "15s"
max_retries = 2

[timeouts.forwarding]
retry_delay = "100ms"
max_retries = 2

[timeouts.swim]
period = "500ms"
probe_timeout = "250ms"
# Default. No shorter value is measured, and a shorter one widens the overlap described under "Time to Dead".
suspect_timeout = "10s"

[timeouts.cluster]
hello = "3s"
reconciliation_interval = "3s"
ping_interval = "500ms"
channel_protection = "10s"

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

[timeouts.observability]
metrics_sliding_window = "6h"
```

### Resilient Profile

Generous retries and long retention. Suitable for clusters with unreliable network or nodes that may experience transient failures.

```toml
[timeouts.invocation]
timeout = "45s"
invoker_timeout = "60s"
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

[timeouts.cluster]
hello = "10s"
reconciliation_interval = "10s"
channel_protection = "30s"

[timeouts.swim]
period = "2s"
probe_timeout = "1s"
suspect_timeout = "15s"

[timeouts.scaling]
auto_heal_startup_cooldown = "30s"
auto_heal_provisioning_timeout = "90s"
auto_heal_swim_hints_ttl = "20s"

[timeouts.observability]
metrics_sliding_window = "12h"
```

## Interaction Effects

Certain timeouts have ordering constraints. Violating these constraints may cause unexpected behavior such as premature timeouts or retries that never have time to complete.

| Constraint | Reason |
|------------|--------|
| `invoker_timeout` > `invocation.timeout` | Invoker wraps invocation; must allow time for retries |
| `invocation.timeout` > `forwarding.app_timeout` | Forwarding is one step within invocation |
| `swim.suspect_timeout` > 2 x `swim.period` | Node needs at least two probe rounds before being declared dead |
| `swim.period` > `swim.probe_timeout` | Probe must complete within a single round |
| `deployment.activation_chain` >= `deployment.activating` | Chain covers one or more activations |
| `election.base_delay` > `election.retry_delay` | Initial election should take longer than retries |

---

*Last updated: 2026-03-16 (v0.20.0)*
