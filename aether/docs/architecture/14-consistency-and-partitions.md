# Consistency and Partition Behavior

**Status:** Current

This document states Aether's consistency and partition-behavior model **as a contract**: what each operation guarantees during normal operation and during a partition, and the mechanism that earns each guarantee. The model is decided, not aspirational — this page names it so a distributed-systems evaluator finds it where they look first.

Per-operation authority lives in [`../reference/guarantees.md`](../reference/guarantees.md) (the single source of truth for guarantees, traced to `file:line`). This page is the architecture-level companion: it explains the partition contract each tier honors and anchors every claim to the chaos/partition test that proves it. Scope boundaries — what is deliberately *not* yet guaranteed — live on [`../reference/known-limitations.md`](../reference/known-limitations.md); the two pages share terminology and cross-link each other.

## The partition contract, per tier

Aether prefers **consistency over availability** under partition, and enforces that choice at every tier by *dissolving* the side that cannot make progress rather than letting it operate autonomously. Consensus never commits on two sides of a partition (a commit needs a Rabia majority, and two disjoint groups cannot both hold one), so the KV plane does not diverge. That statement is about committed cluster state only: at the slice layer a bounded window of double execution is possible, and a cut that leaves no group with a majority halts every core (both below).

### Core cluster — the minority dissolves automatically

The core runs leaderless Rabia consensus over the KV write/metadata plane. Consensus commits only while a node sees a quorum (`core/2 + 1`, workers excluded; `QuorumLossDetector.java:429`). On quorum loss:

1. The engine **pauses and rejects writes** with `QuorumPaused` (`RabiaEngine.java:325,682`).
2. On a worker or a never-armed FSM2 core (the armed FSM2 case is the next paragraph), when the node's count of reachable cores has stayed below the threshold for the split timeout `T` (default 15 s, counted from when failure detection first drops the count below it), the minority node begins a self-drain and then **self-terminates** via `Runtime.halt(2)` — the self-drain / self-fence path (`DrainProcedure` + `QuorumLossDetector`, fed `MembershipConfig.splitTimeout()`). Measured with every core isolated, the drain begins **18 to 19 s after the cut**, not at 15 s: detection opens the window 3 to 4 s after the cut, then `T` runs `[measured: five-node Ember probe, 77 of 77 fires]`.

**An armed FSM2 core gates instead of halting.** FSM2 is the default engine. A core is *armed* once its quorum monitor has returned serving at least once. An armed core that stops applying majority-committed leader heartbeats refuses new slice invocations (HTTP 503, or an error reply to an inter-node invoke) and stream delivery, raises one operator warning on every closing edge and its resolved pair when it reopens, and resumes without a restart after the next majority heartbeat, once a consensus read of its own record answers ACTIVE or DRAINING while it is a voter. It keeps answering management requests (reads are local and possibly stale), DHT requests and stream-forward requests, so a minority core is not silent while the cut lasts; consensus writes still return `QuorumPaused`. The gate does not cover every path that runs slice code: durable-entity commands forwarded to the core and entity timers still run their mutators, a config-change notification still calls into the slice, and an operator's projection rebuild (a management request) still runs the projection's store calls. Losing the quorum does not make it exit. A closed gate does not reopen unless the core is a voter then. The read keeps a heartbeat older than the removal from reopening it, and the voter roster installed by its consensus engine keeps a record that still reads ACTIVE after the removal from doing so. A core that is out of the voters after the heal stays up with its gate closed and its warning raised until it is voted in again; nothing ensures that and nothing stops the core, so an operator has to replace one that stays out (known gap, #4502, [runbook](../operators/runbooks/incident-response.md#if-the-cores-gate-instead-of-halting)). Both checks guard a reopening only, and leaving the roster does not close an open gate: a removed core whose gate is open (link healed before the gate closed, a paused process or VM, or a removal that applies after the reopening) can execute slices until it applies its DEPARTED record or its quorum timeout runs out, and those slices may run elsewhere meanwhile. Boot before the first heartbeat is not refused (a stated gap). Because the heartbeat is ONE leader-written commit, a commit stall of 16 to 29 s closes the gate on every armed core together: a **cluster-wide serving outage** that ends when each core reopens after the next heartbeat and its own record read while it is a voter, not one core's.

The self-drain (worker, never-armed core) is **gated** so it never fires spuriously: it is armed only after the node was ever quorate (armed-latch), is suppressed during the 75 s cold-boot convergence window (`AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS`), and stands down when a false-`FAULTY` storm is co-confirmation-refuted. A fenced node never returns under its own NodeId. Replacing it (CTM auto-heal, or `POST /api/v1/nodes/replace/<node-id>`) needs a committed quorum, so it works only while a majority of the cores is alive; an external restart under the old NodeId is refused (exit 78) while any process of the old cluster that remembers its boot token is still running. When no majority is alive, use the whole-cluster path in [No-majority partition / every core halted](../operators/runbooks/incident-response.md#no-majority-partition--every-core-halted).

```mermaid
stateDiagram-v2
    [*] --> Quorate: was ever quorate (armed)

    Quorate --> QuorumLost: loses (core/2)+1 peers
    QuorumLost --> Quorate: quorum restored within T

    state QuorumLost {
        [*] --> WritesPaused: reject writes (QuorumPaused)
        WritesPaused --> SelfDrain: split timeout T elapses (worker, never armed)
        SelfDrain --> [*]: Runtime.halt(2) — node exits
        WritesPaused --> ServingGated: no majority heartbeat (armed FSM2)
        ServingGated --> [*]: majority heartbeat, own record read, still a voter (no restart)
    }
```

When one group holds a majority, it keeps committing throughout; the minority never accepts a conflicting write, so the two sides cannot diverge in committed state.

#### When no group holds a majority

The page above describes a partition with a majority side. A network event can instead leave **no** group with `core/2 + 1` reachable cores (a multi-way split, or a failure that cuts every core-to-core link). Then nobody commits, and the minority-dissolves rule applies to every core at once: every never-armed core whose window outlasts `T` drains and exits with code 2, and a heal after the drain started does not cancel it; an armed FSM2 core instead stays up with its gate closed and reopens after a heal on a majority heartbeat, once a consensus read of its own record answers ACTIVE or DRAINING while it is a voter. Measured on five cores with every core isolated from every other: a 10 s cut halted 0 of 25 core-runs, a 15 s cut 2 of 25, and cuts of 20, 25 and 30 s halted 25 of 25; 77 of 77 cores that fired halted, none returned. A 2/2/1 split was not run, and lengths between 15 s and 20 s were not sampled `[measured: five-node Ember probe on one host over loopback; the halt is Ember's exit hook, so production halt timing (up to the 30 s drain grace) is unmeasured]`. Consensus state is held in memory only, so declared state survives only in a `[backup]` that was pushed to a remote. Operator procedure: [No-majority partition / every core halted](../operators/runbooks/incident-response.md#no-majority-partition--every-core-halted); the limit is also stated in [known limitations](../reference/known-limitations.md#no-majority-network-cut-halts-every-core).

### Worker communities — an isolated community dissolves and drains

Worker communities are SWIM-gossip groups that execute application slices under a deterministic governor. A community is **not** an autonomous cluster: its right to run is leased from the core through a governor→core epoch acknowledgment (`GovernorAnnouncementKey`; `ClusterQuiescenceEvaluator.evaluateCommunity`). A community whose governor cannot reach the core, or whose core-side epoch ack lapses, transitions through its lifecycle to teardown:

```
minted → FORMING → ACTIVE → (DEGRADED ↔) DISSOLVING → DISSOLVED
```

(`CommunityState`). A community that times out or is partitioned from the core **dissolves and drains** — it does not continue serving on its own authority, and it rejoins by re-forming once the core is reachable. `DISSOLVED` is an explicit terminal fact, not an inferred absence.

### The consequence, stated plainly

**Core availability is the system's availability ceiling.** When the core is unreachable, affected communities dissolve and drain rather than operate autonomously; when the core loses quorum, its minority halts. This is a deliberate design contract — the price of never serving divergent state — not an apology. An operator sizes and places the core with that ceiling in mind.[^cap]

[^cap]: In CAP shorthand this is commonly called **CP**; we avoid the bare label because it under-specifies per-operation behavior — reads, for example, remain locally available and eventually consistent on *both* sides of a partition (see the guarantee table below). The precise per-operation contract is what this page documents instead.

## The dissolve timeout

The core's quorum-loss dissolve is governed by the split timeout `T` (TOML key `split_timeout`, `MembershipConfig.splitTimeout()`, default **15 s**); the worker-community dissolve has its own keys (`timeouts.cluster.core_absence`, `community_absence`; see [known limitations](../reference/known-limitations.md)). `T` sets the minority's quorum-loss self-drain and the terminal-eviction backstop window on the majority side, but it does not order the minority's halt before the majority's slice re-placement, and there is **no guarantee of no overlap**. The majority re-places the slices of a node it has declared dead on that declaration, with no `T` debounce (`fsm2/DepartureFlow.onDeparture` on `NodeRemoved` records the departure and removes the node's desired keys, and the following reconcile pass places again), while the minority core keeps serving until it fires and then until its drain completes (in-flight work, up to the 30 s grace). For that bounded window the same slice can execute on both sides; committed cluster state still cannot diverge. `[mechanism: code path above]` `[unverified: the window's length under a real partition, and its effect on stateful slices, were not traced or measured]`. `MembershipConfigSplitTimeoutOrderingTest` compares two local values and pins no production timer, so it is not evidence for the ordering.

The trade-off is two-sided:

| `split_timeout` | Effect |
|-----------------|--------|
| **Too low** | A transient core blip (GC pause, brief network hiccup, in-flight SWIM convergence) needlessly dissolves communities / halts minority nodes, converting a recoverable stall into a teardown. |
| **Too high** | Slow reaction to a *real* outage — the isolated side stays paused longer before dissolving, extending time-to-recover. |

The 15 s default is sized to absorb a brief GC/pause margin without dissolving on noise; it runs from the moment failure detection first drops the reachable-core count below the threshold, which was 3 to 4 s after a total cut when measured, so the drain begins at 18 to 19 s `[measured: five-node Ember probe, loopback]`. Operators tuning it are choosing a point on the blip-tolerance ↔ outage-reaction curve; the multi-community barrier run (#367) produces the recommended-default curve for hierarchical topologies (see [Pending validation](#pending-validation)).

## Per-operation guarantees

Each row states the guarantee during **normal operation** and during a **partition**, and the proof anchor. Consistency vocabulary (strongest→weakest): *linearizable · sequential · causal+session · snapshot · read-committed/bounded-staleness/eventual*. Durability: *crash-durable* (fsync-before-ack) · *quorum-durable* (committed on N replicas, in-memory) · *process-durable*. Full detail and `file:line` mechanisms are in [`../reference/guarantees.md`](../reference/guarantees.md); this table is the architecture-level summary.

| Operation | Normal operation | Under partition | Status / proof |
|-----------|------------------|-----------------|----------------|
| **KV / consensus write** (`kv.write`, `consensus.commit`) | Linearizable write order (single Rabia log, quorum-commit + local apply); quorum-durable **in memory** | Majority side only; minority returns `QuorumPaused`, then self-halts (worker, never-armed core) or keeps its serving gate closed (armed FSM2 core). With no majority anywhere, every side returns `QuorumPaused` and every core halted in cuts of 20, 25 and 30 s (five cores, every core isolated, Ember in-process; longer cuts not run) | LIVE · [02-chaos](../../tests/integration/suites/02-chaos) self-drain (C12–C16), kill-leader (C4) |
| **KV read** (`kv.read`) | **Not linearizable** — sequential, served from local applied map; may trail the committed frontier | **Both sides serve** (stale local state); no `sync()` / linearizable read path | LIVE (as local/eventual) · guarantees.md §1 |
| **KV delete** (`kv.delete`) | Total-ordered, epoch/leader-fenced symmetrically with `Put` (#379) | Majority only | LIVE · guarantees.md §1, `#379` closed |
| **Ownership fence** (`epoch.fence`) | Monotonic single-writer per ownership key — deposed owner's stale-epoch write rejected deterministically on every replica | Enforced when writes resume; decision rides the committed value | LIVE · guarantees.md §1 |
| **Stream append** (`stream.append`, default RF 3 / CF 2, #1547/#1564) | Per-partition total order; **crash-durable** on the owner (per-partition WAL, fsync-before-ack) | HRW-owner side; an event replicated before the owner's terminal removal is still held by the surviving replicas, and since #1555 (fixing #1550) ownership moves off a killed owner so the survivors serve it — for an RF 3 / CF 2 stream whose owner is stopped gracefully `[verified: aether/forge/forge-tests/src/test/java/org/pragmatica/aether/forge/StreamOwnerFailoverTest.java]`; at the default `confirmation_factor` 2 the ack waits for the owner and one peer, so an acked event survives the owner's loss `[design intent — unverified]`; at a declared `confirmation_factor = 1` the ack is owner-only and an event acked inside the replication window can be lost — see guarantees.md §4a | LIVE · Forge `StreamCrashDurabilityTest` (A6 restart), [02-chaos](../../tests/integration/suites/02-chaos) stream-replica-failover (C19: complete history) |
| **Stream append** (sync-replicated, `confirmation_factor ≥ 2`) | Publish awaits `confirmation_factor − 1` distinct non-self acks; `replication_factor` sets RF independently (#262 two-knob, keys renamed by #1564) | Intended: failover to an in-sync replica `[design intent — unverified]` — ownership moves off a killed owner since #1555 (#1550; see the row above), and the 02-chaos proof ran only at RF=2 before #1547; a blueprint stream's declared confirmation factor reaches the runtime since #1549. A too-small cluster fails clearly with `NOT_ENOUGH_REPLICAS` | PARTIAL · `ReplicaSetControllerTest`; [02-chaos](../../tests/integration/suites/02-chaos) stream-replica-failover C17/C18 (RF=2, pre-#1547; not run at RF=3) |
| **Stream read** (GOVERNOR / NEAREST default) | Eventual / local-first; NEAREST forwards to owner **only on empty** local read | Local node; stale non-empty read is not forwarded | LIVE · guarantees.md §4 |
| **Stream read** (`LINEARIZABLE`) | Linearizable — owner-routed + no-op consensus round + post-round epoch fence + catch-up gate | Owner only; degrades to `ANY_REPLICA` if the committed-owner source is unwired | LIVE (no-op-round mode) · guarantees.md §4 |
| **Stream consume** (`stream.consume`) | Per-partition order; **at-least-once** while the consumer runs (RAM cursor advances only post-ack, failures retried). On restart, cursor resume depends on the consumer kind: a declarative `[streams.X]` consumer resumes from a consensus-KV-backed checkpoint (`ClusterCursorStore`, the later of the local and cluster cursor) that also survives an ownership change; app `StreamAccess` consumers that commit + re-seek (`committedOffset()`) get bounded-window redelivery; non-committing apps and system consumers **replay from offset 0** (duplicate-heavy, still at-least-once — the per-partition WAL restores the log). Drops to at-most-once end-to-end **only if the log is lost** (every replica of the partition lost, or an owner lost inside the replication window at `confirmation_factor = 1`) — see [known-limitations](../reference/known-limitations.md) | Owner side; after an owner's terminal removal, what reached the surviving replicas | LIVE · guarantees.md §4 |
| **DHT op** (`dht.write` / `dht.read`, system maps: slice-node / route / endpoint) | **Eventual**, W=R=1 single-node ack; **not crash-durable** (in-memory) — reads may be stale across nodes, lost on full restart | Side with ≥W replicas (≈local); ack-then-crash before async replication loses the write | LIVE (eventual) · guarantees.md §2; downgrade tracked `#384` |
| **DHT op** (artifact repository) | Quorum **LWW by HLC** (W=R=majority); still eventual, concurrent writes LWW-dropped | Majority | LIVE · guarantees.md §2 |
| **Management read** (management-API snapshot reads) | Eventual / local snapshot of KV + DHT + event state — no hot-path cost, no linearizable read path | Served from local state; may be stale, like `kv.read` | LIVE · guarantees.md §1–§2 |
| **Pub/sub publish** (`topic.publish`) | **At-most-once, unordered, best-effort** — never persisted; subscriber down at publish time misses permanently; no retry, no dedup | Best-effort, no consensus on the hot path | LIVE · guarantees.md §5 |
| **Subscription register** | Crash-durable (Rabia-replicated KV write); topology self-heals across restart | Majority for the registration write | LIVE · guarantees.md §5 |

Durable-entity create, update and delete are wired into a deployed slice through `PartitionFencedDurableEntity`, built by `DurableEntityFactory`: epoch-fenced single-writer writes forwarded to the committed owner, with per-call read consistency (`BOUNDED_STALE`, `LINEARIZABLE`). `workflow.*` and `saga.*` have no code. Details and limits: guarantees.md §6 and [`../reference/known-limitations.md`](../reference/known-limitations.md).

## What proves this

Authority traces to something executable, not to prose. The partition contract is exercised by the destructive chaos suite ([`aether/tests/integration/suites/02-chaos`](../../tests/integration/suites/02-chaos), charter contracts C1–C20) and the Forge crash-durability suite:

| Claim | Proving test |
|-------|--------------|
| Quorum loss → each worker or never-armed survivor self-drains and exits `Runtime.halt(2)` (code 2) within the `T`-derived budget (≈45 s); on the default FSM2 engine each armed survivor instead refuses slice calls with 503 and is still up after that budget (`AETHER_S19_SURVIVOR_OUTCOME` selects which the suite asserts; neither is run in CI). S19 **kills** three of five nodes (SIGKILL), so the two survivors cannot reach a majority and there are no live peers that could heal; it is not a partition. S20 then restarts the same five containers and expects five healthy cores within 60 s (Docker; on cloud, after a full drain, S20 recovers by reap plus fresh bootstrap within a ~10 minute budget, #1051): a harness restart, not the supported operator recovery (fresh NodeIds plus restore) | `test-self-drain-quorum-loss.sh` (S19/S20, C12–C16) |
| The drain is single-shot, idempotent and force-exits when the grace expires, with or without in-flight work or a departure push outstanding | `DrainProcedureTest` (unit) |
| Leader loss by kill — a new leader is elected, id ≠ old. A kill does not leave two leaders alive, so this does not exercise a partition with two candidate leaders | `test-kill-leader.sh` (C3/C4) |
| Quorum survival + auto-heal under kill and under load (error rate < chaos-tier 10%) | `test-kill-node.sh`, `test-kill-multiple.sh`, `test-kill-under-load.sh` (C5–C8) |
| Stream owner kill → new owner serves the **complete** pre-kill history (all N events, in order) with no lagging CAUGHT_UP replica | `test-stream-replica-failover.sh` (C17–C20, #260/#261/#333) |
| Stream append is crash-durable across a full-cluster restart (per-partition WAL), **only with `[backup]` restored onto the same node ids and volumes**; without `[backup]` the stream is a new life and the old WAL is not read (tripwire) | Forge `StreamCrashDurabilityTest` (streaming-persistence A6) |
| Append epoch fence — deposed-but-alive owner's stale append rejected | Forge `StreamOwnershipDriverFenceTest` |

### Not tested

- A cut where no group holds a majority, in the repository's test suites. The only measurement is a five-node Ember probe (every core isolated, 10 to 30 s) that is not committed to the repository; no suite runs a 2/2/1 shape (`ChaosEvent.NetworkPartition` is defined and never consumed).
- A heal after a core has begun its drain, in a production-mode (non-Ember) node.
- Slice double execution during the minority's drain, with a majority alive on the other side.

### Pending validation

The **worker-community dissolve** contract (a community isolated from the core dissolves and drains, no rogue autonomous community) is **designed and wired** but its empirical confirmation is **pending validation** — it is proven today only at the single-tier core (the self-drain suite above runs a 5-node core). The hierarchical proof comes from the **multi-community scaling barrier run** (3-node core + 3×3 worker communities, chaos aimed at the core): partition a community from the core and confirm it dissolves rather than running autonomously.

> **Pending validation (#367)** — worker-community dissolve-on-core-isolation, the dissolve-timeout tuning curve for hierarchical topologies, and the core coordination-load slope at 1→2→3 communities. This is the headline GA gate; until it produces its three outputs, the worker-tier dissolve claim is stated as contract, not as measured fact. See [`#367`](https://github.com/pragmaticalabs/pragmatica/issues/367).

## Related Documents

- [01-consensus.md](01-consensus.md) — Rabia protocol, KV-Store state machine, leader election (the mechanism behind the core-tier contract)
- [05-worker-pools.md](05-worker-pools.md) — two-layer topology, governors, community lifecycle
- [09-storage.md](09-storage.md) — DHT data plane (the eventual, non-crash-durable tier)
- [10-security.md](10-security.md) — trust domain and mTLS
- [resilience-operability-principles.md](resilience-operability-principles.md) — recovery-first invariants and the failure-behavior-as-documentation discipline this page follows
- [../reference/guarantees.md](../reference/guarantees.md) — authoritative per-operation guarantees, traced to `file:line`
- [../reference/known-limitations.md](../reference/known-limitations.md) — deliberate scope boundaries (single source for scope)
- [../operators/runbooks/incident-response.md](../operators/runbooks/incident-response.md) — operator procedures for partition / quorum-loss events
