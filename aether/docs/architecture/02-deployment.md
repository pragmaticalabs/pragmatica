# Deployment and Lifecycle

**Status:** Current

This document describes how slices are deployed, managed, and scaled across the cluster.

## Blueprint Model

A **blueprint** declares the desired state - which slices to run and how many instances:

```toml
id = "org.example:commerce:1.0.0"

[[slices]]
artifact = "org.example:inventory-service:1.0.0"
instances = 3

[[slices]]
artifact = "org.example:order-processor:1.0.0"
instances = 5
```

Blueprints are stored in the KV-Store under `AppBlueprintKey` and replicated to all nodes via consensus.

## Deployment Flow

```mermaid
sequenceDiagram
    participant Op as Operator / AI
    participant API as Management API
    participant KV as KV-Store (Rabia)
    participant CDM as ClusterFsm<br/>(Leader only)
    participant NDM as NodeFsm<br/>(Each node)
    participant SS as SliceStore

    Op->>API: blueprint apply commerce.toml
    API->>KV: Put AppBlueprintKey
    KV-->>CDM: Blueprint change notification

    CDM->>CDM: Place instances<br/>(least-loaded first)

    loop For each placed (node, artifact)
        CDM->>KV: Put SliceDesiredKey → goal LOADED
        KV-->>NDM: Desired row

        NDM->>KV: Put SliceObservedKey → LOADING
        NDM->>SS: Load artifact
        SS-->>NDM: Loaded
        NDM->>KV: Put SliceObservedKey → LOADED

        KV-->>CDM: Observed LOADED
        CDM->>KV: Put SliceDesiredKey → goal ACTIVE
        KV-->>NDM: Desired row

        NDM->>KV: Put SliceObservedKey → ACTIVATING
        NDM->>SS: Activate slice
        Note over SS: Materialize deps,<br/>call start()
        SS-->>NDM: Active
        NDM->>NDM: Register bridge, topics, streams,<br/>tasks, config, HTTP routes
        NDM->>KV: One batch: ACTIVE + endpoints + subscriptions
    end

    CDM-->>Op: Deployment complete
```

`[mechanism: cluster/fsm2/Placement and Slices issue the goals; node/machine/Plans orders the node's writes and steps]`

## ClusterFsm (leader)

The cluster deployment state machine (`deployment/cluster/fsm2`). It runs on the leader. It is the only writer of
`SliceDesiredKey`, the goal (`LOADED`, `ACTIVE` or `UNLOADED`) for one (node, artifact) pair.

### Placement

- The audience of a target is its placement policy applied to the ready, non-draining cores and the placeable workers
  of ACTIVE communities
- **Least-loaded first**, ties by node id; scale-down takes from the most-loaded node first, down to `minInstances`
- **Load before unload**: a displaced instance is retired only after the instances in the audience are ACTIVE

`[mechanism: cluster/fsm2/Placement]`

### Deployment Atomicity

| Mode | Behavior |
|------|----------|
| **ALL_OR_NOTHING** (default) | A failed slice rolls back each open apply that declares it |
| **BEST_EFFORT** | The failure is recorded in the blueprint's deployment outcome; sibling slices are not rolled back |

`[mechanism: cluster/fsm2/Failures and Outcomes]`

### Reconciliation

A reconcile pass re-derives what should be true from the committed rows: awaited targets, placement, drains, orphans,
missed departures, goal/observation divergence and garbage collection. A pass runs only while the committed leader
names this node. `[mechanism: cluster/fsm2/Reconcile]`

### Auto-Healing

When a node departs the cluster:

1. The leader records the departure (`NodeDepartureKey`) and, in the same transaction, removes the node's desired keys
   and route keys
2. After that record commits, it removes the node's observed rows
3. The next reconcile pass places the missing instances on other nodes

`[mechanism: cluster/fsm2/DepartureFlow]`

## NodeFsm (every node)

The node deployment state machine (`deployment/node/machine`). It reads the `SliceDesiredKey` rows of its own node,
runs the lifecycle locally and is the writer of the matching `SliceObservedKey` rows.

### State Machine

```mermaid
stateDiagram-v2
    [*] --> LOADING: goal LOADED or ACTIVE

    LOADING --> LOADED: Artifact ready
    LOADING --> FAILED: Load error or timeout

    LOADED --> ACTIVATING: goal ACTIVE
    ACTIVATING --> ACTIVE: Slice running,<br/>endpoints registered
    ACTIVATING --> FAILED: Startup error

    ACTIVE --> DEACTIVATING: goal LOADED or UNLOADED
    DEACTIVATING --> LOADED: Slice stopped,<br/>endpoints removed

    LOADED --> UNLOADING: goal UNLOADED
    FAILED --> UNLOADING: goal UNLOADED
    UNLOADING --> [*]: Observed row removed

    note right of ACTIVE
        Endpoints registered
        Routes published
        Processing requests
    end note

    note right of FAILED
        Reason carried on
        the DeploymentFailed event
    end note
```

`[mechanism: node/machine/NodeFsm and Plans]`

### Transitional State Timeouts

| State | Timeout | Description |
|-------|---------|-------------|
| `LOADING` | 2 minutes | Download and setup |
| `ACTIVATING` | 1 minute | Startup, dependency materialization |
| `DEACTIVATING` | 30 seconds | Graceful shutdown |
| `UNLOADING` | 2 minutes | Cleanup and removal |

The leader gives a goal that its observation does not reflect a bounded time, re-issues it twice, then retracts it
and marks the node unresponsive. `[mechanism: cluster/fsm2/Divergence]`

### Lifecycle Hooks

| Hook | Phase | Timeout | Purpose |
|------|-------|---------|---------|
| `start()` | ACTIVATING | `startStopTimeout` (default 5s) | Initialize resources, warm caches |
| `stop()` | DEACTIVATING | `startStopTimeout` (default 5s) | Graceful cleanup, drain connections |

### Node Lifecycle

Separate from slice lifecycle, nodes have their own state machine:

```mermaid
stateDiagram-v2
    [*] --> JOINING: Node starts
    JOINING --> ON_DUTY: Quorum established
    ON_DUTY --> DRAINING: Graceful shutdown requested
    DRAINING --> DECOMMISSIONED: All slices evicted
    DECOMMISSIONED --> SHUTTING_DOWN: Final cleanup
    ON_DUTY --> SHUTTING_DOWN: Fatal error
    DRAINING --> SHUTTING_DOWN: Fatal error
```

During **DRAINING**, the leader performs sequential eviction: one slice at a time, deploying a replacement on another node before unloading from the draining node.

### Activation Sequence

```mermaid
sequenceDiagram
    participant NDM as NodeFsm
    participant SS as SliceStore
    participant Slice
    participant KV as KV-Store

    NDM->>KV: SliceObservedKey → ACTIVATING
    NDM->>SS: Activate slice

    SS->>SS: Materialize dependency handles
    Note over SS: Verify each dependency<br/>exists in EndpointRegistry

    alt Any dependency unavailable
        SS-->>NDM: Activation failed
        NDM->>KV: SliceObservedKey → FAILED
    else All dependencies available
        SS->>Slice: start() with timeout
        Slice-->>SS: Started

        NDM->>NDM: Publish HTTP routes
        NDM->>KV: One batch: ACTIVE + EndpointKeys + subscriptions
    end
```

Dependencies are validated eagerly - if a required slice isn't available, activation fails immediately, not at first request time.

## Rolling Updates

A rollout runs the old and new versions side by side. It does not split traffic by percentage yet ([what a rollout does to traffic](../guides/deploy-guide.md#what-a-rollout-does-to-traffic)).

```mermaid
stateDiagram-v2
    [*] --> DEPLOYED: Start rollout (routing value 0 to 1)

    DEPLOYED --> ROUTING: Canary promote records a stage
    ROUTING --> ROUTING: Canary promote records the next stage
    DEPLOYED --> PROMOTING: Promote records 100 % new
    ROUTING --> PROMOTING: Promote records 100 % new

    DEPLOYED --> COMPLETED: Complete keeps the new version
    ROUTING --> COMPLETED: Complete keeps the new version
    PROMOTING --> COMPLETED: Complete keeps the new version

    DEPLOYED --> ROLLED_BACK: Rollback by operator
    ROUTING --> ROLLED_BACK: Rollback by operator
    PROMOTING --> ROLLED_BACK: Rollback by operator
```

The diagram leaves out transient and failure states.

### Routing Value

Each rollout stores a `new:old` routing value under `VersionRoutingKey`. It starts at `0:1`, and a final `promote` records `1:0`. The new version does real work from the start, whatever the value says.

### Health Settings

`maxErrorRate`, `maxLatencyMs`, `requireManualApproval` and the cleanup policy are accepted with a rollout. Nothing evaluates the thresholds or acts on the cleanup policy, and every `promote` is manual.

### CLI Commands

```bash
aether deploy org.example:order-processor:2.0.0 --rolling -n 3
aether deploy promote <id>           # record v2 as 100 % (not a traffic switch)
aether deploy complete <id>          # finalize, keeping v2
aether deploy rollback <id>          # restore v1 as the target
```

## Disruption Budget

During rolling deployments and node maintenance, CDM respects disruption budgets:

- Never reduce active instances below minimum
- Account for instances in transition (LOADING, ACTIVATING)
- Coordinate with RollingUpdateManager to avoid concurrent disruptions

## Route Management

### Self-Registration

Slices declare HTTP routes via `routes()` method. Routes are managed automatically:

- **On activation**: NDM registers routes in KV-Store. Idempotent - multiple instances share routes.
- **On deactivation**: NDM removes routes only if this is the **last active instance** of the artifact.
- **On node departure**: CDM cleans up stale routes for the removed node.

### Route Key Design

Each node writes its own `HttpNodeRouteKey(method, path, nodeId)` - no read-modify-write races. Consumers reconstruct the node set in-memory by scanning matching keys.

## Related Documents

- [01-consensus.md](01-consensus.md) - KV-Store that drives deployment
- [06-http-routing.md](06-http-routing.md) - HTTP route handling details
- [08-scaling.md](08-scaling.md) - Auto-scaling that triggers blueprint changes
- [11-slice-container.md](11-slice-container.md) - ClassLoader isolation and lifecycle hooks
