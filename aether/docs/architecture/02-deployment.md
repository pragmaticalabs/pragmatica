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
    participant CDM as ClusterDeploymentManager<br/>(Leader only)
    participant NDM as NodeDeploymentManager<br/>(Each node)
    participant SS as SliceStore

    Op->>API: blueprint apply commerce.toml
    API->>KV: Put AppBlueprintKey
    KV-->>CDM: Blueprint change notification

    CDM->>CDM: Compute allocation<br/>(round-robin across nodes)

    loop For each allocated (node, artifact)
        CDM->>KV: Put SliceNodeKey → LOAD
        KV-->>NDM: ValuePut LOAD

        NDM->>NDM: Transition to LOADING
        NDM->>SS: Load artifact
        SS-->>NDM: Loaded
        NDM->>KV: Put SliceNodeKey → LOADED

        NDM->>NDM: Transition to ACTIVATING
        NDM->>SS: Activate slice
        Note over SS: Materialize deps,<br/>call start(),<br/>register endpoints
        SS-->>NDM: Active
        NDM->>KV: Put SliceNodeKey → ACTIVE
        NDM->>KV: Put EndpointKeys
        NDM->>KV: Put HttpNodeRouteKeys
    end

    CDM-->>Op: Deployment complete
```

## ClusterDeploymentManager (CDM)

Runs on every node but only **activates on the leader**. Responsibilities:

### Allocation

When a blueprint changes, CDM computes instance-to-node allocation:

```mermaid
graph TB
    BP["Blueprint:<br/>order-processor × 3"] --> Alloc["Allocation Engine<br/>(round-robin)"]
    Alloc --> N1["Node 1: order-processor"]
    Alloc --> N2["Node 2: order-processor"]
    Alloc --> N3["Node 3: order-processor"]
```

- **Round-robin** distribution across available nodes
- **ALL_OR_NOTHING** atomicity - if allocation cannot be satisfied, no partial deployment
- Writes `SliceNodeKey` entries with `LOAD` state directly to KV-Store

### Three-Phase Allocation

```mermaid
graph LR
    P1["Phase 1: Truly empty nodes<br/>(no slices at all)"] --> P2["Phase 2: Nodes without<br/>this artifact<br/>(may have other slices)"]
    P2 --> P3["Phase 3: Round-robin<br/>for remaining"]
```

This progressive strategy prefers spreading slices across empty nodes first, then nodes that don't already host this artifact, and finally falls back to round-robin.

### Deployment Atomicity

| Mode | Behavior |
|------|----------|
| **ALL_OR_NOTHING** (default) | All slices in a blueprint must succeed; any failure rolls back entire blueprint |
| **BEST_EFFORT** | Each slice deploys independently; failures don't affect siblings |

`InFlightBlueprint` tracks progress per blueprint: `pendingSlices`, `activeSlices`, and `previousBlueprint` for rollback.

### Reconciliation

On leader activation (including failover), CDM performs full reconciliation:

1. Scan all `SliceTargetKey` entries (desired state)
2. Scan all `SliceNodeKey` entries (actual state)
3. Identify drift: missing instances, orphaned instances, stale state
4. Issue corrective commands to bring actual state in line with desired

### Auto-Healing

When a node departs the cluster:

1. CDM detects node removal via topology change
2. Cleans up `SliceNodeKey` entries for the departed node
3. Cleans up `HttpNodeRouteKey` entries for the departed node
4. Reallocates orphaned slice instances to surviving nodes
5. Normal deployment flow follows for reallocated instances

## NodeDeploymentManager (NDM)

Runs on every node. Watches KV-Store for `SliceNodeKey` changes specific to this node and executes the lifecycle locally.

### State Machine

```mermaid
stateDiagram-v2
    [*] --> LOAD: CDM writes SliceNodeKey

    LOAD --> LOADING: NDM starts download
    LOADING --> LOADED: Artifact ready
    LOADING --> FAILED: Download error

    LOADED --> ACTIVATE: CDM requests activation
    ACTIVATE --> ACTIVATING: NDM starts slice
    ACTIVATING --> ACTIVE: Slice running,<br/>endpoints registered
    ACTIVATING --> FAILED: Startup error

    ACTIVE --> DEACTIVATE: Scale down / Update
    DEACTIVATE --> DEACTIVATING: NDM stops slice
    DEACTIVATING --> LOADED: Slice stopped,<br/>endpoints removed

    LOADED --> UNLOAD: Cleanup
    FAILED --> UNLOAD: Cleanup
    UNLOAD --> UNLOADING: NDM removes
    UNLOADING --> [*]: Key deleted

    note right of ACTIVE
        Endpoints registered
        Routes published
        Processing requests
    end note

    note right of FAILED
        Error logged
        Awaits operator action
        or auto-retry
    end note
```

### Transitional State Timeouts

| State | Timeout | Description |
|-------|---------|-------------|
| `LOADING` | 2 minutes | Download and setup |
| `ACTIVATING` | 1 minute | Startup, dependency materialization |
| `DEACTIVATING` | 30 seconds | Graceful shutdown |
| `UNLOADING` | 2 minutes | Cleanup and removal |

CDM detects stuck transitional states and may force-transition or escalate.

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

During **DRAINING**, CDM performs sequential eviction: one slice at a time, deploying a replacement on another node before unloading from the draining node.

### Activation Sequence

```mermaid
sequenceDiagram
    participant NDM as NodeDeploymentManager
    participant SS as SliceStore
    participant Slice
    participant KV as KV-Store

    NDM->>KV: SliceNodeKey → ACTIVATING
    NDM->>SS: Activate slice

    SS->>SS: Materialize dependency handles
    Note over SS: Verify each dependency<br/>exists in EndpointRegistry

    alt Any dependency unavailable
        SS-->>NDM: Activation failed
        NDM->>KV: SliceNodeKey → FAILED
    else All dependencies available
        SS->>Slice: start() with timeout
        Slice-->>SS: Started

        NDM->>KV: Put EndpointKeys (batch)
        NDM->>KV: Put HttpNodeRouteKeys
        NDM->>KV: SliceNodeKey → ACTIVE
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
