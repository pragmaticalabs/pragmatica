# HTTP Request Routing

**Status:** Current

This document describes how HTTP requests are routed to slices, including cross-node forwarding and retry logic.

## Request Flow

```mermaid
sequenceDiagram
    participant Client
    participant AHS as AppHttpServer<br/>(Any Node)
    participant HRP as HttpRoutePublisher
    participant HRR as HttpRouteRegistry
    participant Local as Local SliceRouter
    participant MR as MessageRouter
    participant Remote as Remote Node

    Client->>AHS: HTTP Request<br/>POST /api/orders

    AHS->>HRP: findLocalRouter(POST, /api/orders)

    alt Local slice available
        HRP-->>AHS: SliceRouter
        AHS->>Local: Handle locally
        Local-->>AHS: Response
    else No local slice
        AHS->>HRR: findRoute(POST, /api/orders)
        HRR-->>AHS: RouteInfo(nodes=[B, C])
        AHS->>AHS: filterConnectedNodes([B, C])
        AHS->>AHS: selectNodeRoundRobin([B, C])
        AHS->>MR: HttpForwardRequest → Node B
        MR->>Remote: TCP transport
        Remote-->>MR: HttpForwardResponse
        MR-->>AHS: Response data
    end

    AHS-->>Client: HTTP Response
```

## Key Components

### AppHttpServer

Main HTTP server on port `:8081`. Handles both local and forwarded requests.

### HttpRoutePublisher

Manages route publication for locally deployed slices:
- **On activation**: Writes `HttpNodeRouteKey(method, path, selfNodeId)` to KV-Store
- **On deactivation**: Deletes own route key (only if last instance)
- Each node writes only its own keys - no read-modify-write races

### HttpRouteRegistry

Local cache of all HTTP routes, kept in sync via KV-Store notifications:

```mermaid
graph LR
    KV["KV-Store"] -->|"ValuePut<br/>HttpNodeRouteKey"| HRR["HttpRouteRegistry"]
    KV -->|"ValueRemove<br/>HttpNodeRouteKey"| HRR

    HRR --> Cache["Route Cache<br/>method:path → Set<NodeId>"]
```

Consumers reconstruct the node set in-memory by scanning all `HttpNodeRouteKey` entries with the same method and path prefix.

### Stale route handling

`HttpRouteRegistry` applies no generation, epoch or staleness check to a route publication: `NodeRoutesValue.observedCoreEpoch` is carried on the wire (layout unchanged) but never read. Four mechanisms keep stale routes out, all live in production:

| # | Mechanism | Enforcer | Stale-route input it handles |
|---|---|---|---|
| i | Rabia total order per `NodeRoutesKey(node, artifact)` plus #1314 replace-contribution | `HttpRouteRegistry.java` (`onNodeRoutesPut`, `replaceContribution`) | an older route set from the same live node: the next committed put REPLACES that (node, artifact)'s entries; a put from a node with a lagging mirror still carries its current routes |
| ii | the publisher's own unpublish `Remove` | `HttpRoutePublisher.java` -> `HttpRouteRegistry.onNodeRoutesRemove` | routes of an artifact the node no longer serves |
| iii | departure cleanup removes every `NodeRoutesKey` of a departed node | `fsm2/DepartureFlow.java` | routes of a departed node, and of a previous life (a restart is a new NodeId) |
| iv | departure backstop: the leader records a departure whose input was lost, so iii runs for it | `fsm2/Backstop.java` | routes left by a node whose departure input was lost |

There is no TTL on route entries.

### HttpNodeRouteKey Design

```
Key:   http-routes/{METHOD}:{PATH}:{NODE_ID}
Value: {artifactCoord, sliceMethod, state, weight, registeredAt}
```

**Why flat keys (one per node) instead of Set\<NodeId\>?**

The previous design stored a single key per route with a set-valued payload. This required read-modify-write on every publish/unpublish, creating races when multiple nodes deployed the same slice concurrently. The flat design eliminates these races entirely.

## Forwarding Protocol

### HttpForwardMessage

```mermaid
graph LR
    subgraph Request["HttpForwardRequest"]
        R1["sender: NodeId"]
        R2["correlationId: String"]
        R3["requestId: String"]
        R4["requestData: byte[]<br/>(serialized HttpRequestContext)"]
    end

    subgraph Response["HttpForwardResponse"]
        S1["sender: NodeId"]
        S2["correlationId: String"]
        S3["requestId: String"]
        S4["success: boolean"]
        S5["payload: byte[]<br/>(serialized response or error)"]
    end

    Request -->|"TCP via MessageRouter"| Response
```

## Retry with Failover

```mermaid
sequenceDiagram
    participant AHS as AppHttpServer<br/>(Node A)
    participant B as Node B
    participant C as Node C
    participant D as Node D

    Note over AHS: Route nodes: [B, C, D]<br/>Retries = connectedNodes - 1

    AHS->>B: HttpForwardRequest
    Note over B: Left the cluster
    B--xAHS: No response

    AHS->>C: HttpForwardRequest (retry 1)
    Note over C: Left the cluster
    C--xAHS: No response

    AHS->>D: HttpForwardRequest (retry 2)
    D-->>AHS: HttpForwardResponse (success)

    AHS-->>AHS: Return response to client
```

### Retry Rules

| Rule | Description |
|------|-------------|
| Retry count | `connectedNodes.size() - 1` (try every node exactly once) |
| Node selection | Round-robin, excluding already-tried nodes |
| Timeout per attempt | `[timeouts.forwarding] app_timeout` (default: 60s), capped by the remaining `request_budget`. An application attempt that times out is not followed by another, whatever the method. At the defaults, for an HTTP/1.1 client, the HTTP server's own 60 s response timeout ends first: normally 504, connection closed |
| Unsent application attempt | A frame still unsent for its node's link after 5 s is taken back and counts as not delivered: any method goes to another node, and the old frame is never sent |
| Re-send of POST/PATCH/CONNECT | Only when provably not applied (refused before write, target not connected, or `HttpForwardNotApplied`) |
| Re-send of a management PUT/DELETE | The same rule as POST (#4353): the management forwarder re-sends only GET, HEAD, OPTIONS and TRACE after a possible delivery. Application PUT/DELETE are re-sent as idempotent methods |
| All retries exhausted | 503: "outcome unknown, may have been applied; retry only an idempotent operation", or "nothing was applied; safe to retry" (know 14a3606152) |

## Connectivity Filtering

Routes in KV-Store may reference disconnected nodes. Filtering happens at request time:

```mermaid
graph TB
    HRR["HttpRouteRegistry<br/>nodes=[A, B, C, D]"] --> Filter["filterConnectedNodes()"]
    CN["ClusterNetwork<br/>connectedPeers=[A, B, D]"] --> Filter
    Filter --> Result["Available nodes=[A, B, D]<br/>(C filtered out)"]
```

If no connected nodes remain: 503 Service Unavailable.

## Route Cleanup

Dead nodes cannot unpublish their routes. Cleanup happens in two places:

### On Node Removal

CDM (leader) scans and deletes all `HttpNodeRouteKey` entries where `key.nodeId() == removedNode`.

### On Leader Activation

New leader scans for stale routes during reconciliation - any `HttpNodeRouteKey` where `key.nodeId()` is not in the current topology is deleted.

## Error Responses

| Scenario | HTTP Status |
|----------|-------------|
| No route found, and no declared route that is still loading matches | 404 |
| No route found, but a declared route that matches is still loading | 503 with `Retry-After: 2` |
| No connected nodes for route | 503 |
| All retry attempts exhausted | 503 (detail says whether anything may have been applied) |
| Request too large to forward | 413 |
| Response too large to forward | 502 |
| Serialization error | 500 |
| Remote processing error | Forwarded status |

## Declared Routes: 503 While a Route Is Loading

A request no route resolves for is answered from the declared-route table (`DeclaredRouteKey` rows the leader writes from the
blueprint, #3389), not by guessing from the local router. Each node, workers included, keeps a read-only view of the table and
reads it in one exhaustive switch over `RouteState` once the two route-not-ready checks have passed:

| Row state | Answer |
|-----------|--------|
| `Declared` (a blueprint declares it, no node published it) | 503, `Retry-After: 2` |
| `Published` with no node serving it yet | 503, `Retry-After: 2` (the deploy is not terminal) |
| `Failed` (the deploy failed terminally) | 404 |
| no row, or no row matching the method and path | 404 |

A row matches a request by the registry's own rules: the method (case-insensitive), the template's prefix at a segment boundary, and
the template's shape (parameter count and literal segments) under `RouteShapeSelector`. A template with no parameter matches its own
path only. A blueprint removed while its routes are `Declared`, or a republish that drops a route, removes the rows, so the answer
returns to 404.

**LEGACY engine:** the table is written by the FSM2 deployment engine only. Under LEGACY it stays empty, the view finds no row and
every request answers exactly as before (404).

## Related Documents

- [03-invocation.md](03-invocation.md) - Slice invocation (separate from HTTP routing)
- [02-deployment.md](02-deployment.md) - Route self-registration during deployment
- [04-networking.md](04-networking.md) - MessageRouter transport
