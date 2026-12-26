# Aether Management API Reference

This document describes the HTTP Management API for Aether cluster management.

**Base URL**: `http://<node-address>:<management-port>` (default port: 8080)

**Content-Type**: All requests and responses use `application/json` unless noted otherwise.

## Authentication

When API keys are configured, all management endpoints require authentication via the `X-API-Key` header:

```
X-API-Key: your-api-key
```

**Exceptions (always public, no auth required):**
- `GET /health/live` — Liveness probe
- `GET /health/ready` — Readiness probe

**Error responses:**
- `401 Unauthorized` — Missing `X-API-Key` header. Response includes `WWW-Authenticate: ApiKey realm="Aether"`.
- `401 Unauthorized` — Invalid API key provided (#2926). Response includes `WWW-Authenticate: ApiKey realm="Aether", error="invalid_token"`; the body never says why the key was refused.
- `403 Forbidden` — Authenticated, but the key's role lacks permission. No challenge is sent.
- `503 Service Unavailable` — JWT mode only: the JWKS key set could not be fetched (a server-side failure, not a bad credential). No `WWW-Authenticate` is sent; retry later.

With no key configured, `security_mode = "api-key"` (the default) is fail-closed: every non-public route is refused until a credential exists, and the cluster bootstrap admin key is the only one accepted (see [SECURITY.md](../../../SECURITY.md#default-security-posture-management-api)). Only an explicit `security_mode = "none"` serves the management plane without authentication, and then it is **fully open**: no validator is consulted on any path (local, forwarded, websocket feeds, artifact push), so any caller that can reach the port can run every operation. Use `none` only on an isolated listener.

### Management security mode and the shared keys

The Management API has an optional security setting of its own, `[management] security_mode`, taking `"api-key"` or `"none"`. When it is **absent** the management plane inherits `[app-http] security_mode`, so a configuration written before the key existed behaves as it did, with one exception: an unrecognised `[app-http] security_mode` (a typo, which used to read as the default `api-key`) is now refused at load and the node exits 65. When it is **set** it is independent of the application plane: `"api-key"` protects the management plane while the application plane is `none`, and `"none"` opens the management plane while the application plane authenticates. A value the plane cannot honour is **refused at load**, never rewritten: `jwt` (the management plane has no JWT mode) and any unrecognised value fail the config with a message naming the key, the value and the allowed values (`none`, `api-key`); an unrecognised `[app-http] security_mode` is refused the same way (`none`, `api-key`, `jwt`). The `[app-http.api-keys.*]` tables, and the cluster bootstrap admin key, are shared by both planes whichever mode each runs: a node whose application plane runs `security_mode = "jwt"` still authenticates this plane with API keys.

The two planes then authorize on **different axes** of the same key:

| Plane | What is checked | Key field |
|-------|-----------------|-----------|
| Application HTTP (slice routes) | the route's `role:<name>` policy against the key's role set | `roles` |
| Management API | the endpoint's minimum role against the key's hierarchical role | `authorization_role` (`ADMIN` > `OPERATOR` > `VIEWER`) |

A key can pass on one plane and fail on the other. Example: a key with `roles = ["admin"]` and no `authorization_role` satisfies a slice route declared `role:admin`, but its `authorization_role` is `VIEWER`, so `PUT /repository/...` on the management plane is refused with `403` (it requires `OPERATOR`).

A refusal names the plane and, for an authorization refusal, the axis, for example `Management API authorization refused (authorization_role axis: ...): Access denied: role VIEWER cannot access OPERATOR endpoint`.

## Authorization (RBAC)

Aether supports role-based access control (RBAC) with three hierarchical authorization roles. Each API key can be assigned a role that determines which endpoints it can access.

### Roles

| Role | Level | Description |
|------|-------|-------------|
| **ADMIN** | Full access | Deploy blueprints, shutdown nodes, manage logging, configure observability, RBAC management |
| **OPERATOR** | Operational access | Drain/activate nodes, scaling, schema operations, deployments (canary/blue-green/rolling), backup, alerts, config overrides, scheduled tasks |
| **VIEWER** | Read-only access | Cluster status, metrics, logs, traces, events, health checks |

Roles are hierarchical: ADMIN has all OPERATOR permissions, and OPERATOR has all VIEWER permissions.

### Permission Mapping

**Read requests** (GET, HEAD, OPTIONS) are accessible to all authenticated roles (VIEWER and above).

**Mutation requests** (POST, PUT, DELETE) follow this mapping:

| Endpoint Category | Minimum Role | Examples |
|-------------------|-------------|----------|
| Blueprint management | ADMIN | `POST /api/v1/blueprints`, `DELETE /api/v1/blueprints/{id}` |
| Node shutdown | ADMIN | `POST /api/v1/nodes/shutdown/{id}` |
| Log level changes | ADMIN | `POST /api/v1/logging/levels` |
| Observability depth | ADMIN | `POST /api/v1/observability/depth` |
| Observability config (write) | ADMIN | `POST`/`DELETE /api/v1/observability/config` |
| Blueprint deploy (from artifact) | OPERATOR | `POST /api/v1/blueprints/deploy` |
| Blueprint abort | OPERATOR | `POST /api/v1/blueprints/abort/{id}` |
| Blueprint validate | ADMIN | `POST /api/v1/blueprints/validate` |
| Node drain | OPERATOR | `POST /api/v1/nodes/drain/{id}` |
| Node replacement | OPERATOR | `POST /api/v1/nodes/replace/{id}`, `POST /api/v1/nodes/replacements/settle/{id}` |
| Rolling upgrade run (pause/resume/abort) | OPERATOR | `POST /api/v1/upgrade/pause`, `POST /api/v1/upgrade/resume`, `POST /api/v1/upgrade/abort` |
| Unconfirmed-termination clear | OPERATOR | `POST /api/v1/nodes/unconfirmed/clear/{id}` |
| Drain attestation | OPERATOR | `POST /api/v1/nodes/drain-attest/{id}` |
| Scaling | OPERATOR | `POST /api/v1/scale` |
| Schema operations | OPERATOR | `POST /api/v1/schema/*` |
| Deployment strategies | OPERATOR | `POST /api/v1/deploy`, `POST /api/v1/deploy/promote/*`, `POST /api/v1/deploy/rollback/*`, `POST /api/v1/deploy/complete/*` |
| Config overrides | OPERATOR | `PUT /api/v1/config/*` |
| Alert management | OPERATOR | `POST /api/v1/alerts/inject` |
| Scheduled tasks | OPERATOR | `POST /api/v1/scheduled-tasks/*` |
| Controller config | OPERATOR | `PUT /api/v1/controller/*` |
| Threshold config | OPERATOR | `PUT /api/v1/thresholds/*` |
| Artifact repository | OPERATOR | `POST /repository/*` |
| All other mutations | ADMIN | Default for unlisted mutation endpoints |

### TOML Configuration

Assign authorization roles to API keys using the `authorization_role` field:

```toml
[app-http]
enabled = true

# Rich format with authorization roles
[app-http.api-keys.my-admin-key-value]
name = "cluster-admin"
roles = ["admin"]
authorization_role = "ADMIN"

[app-http.api-keys.my-operator-key-value]
name = "deploy-bot"
roles = ["service"]
authorization_role = "OPERATOR"

[app-http.api-keys.my-viewer-key-value]
name = "monitoring"
roles = ["service"]
authorization_role = "VIEWER"
```

**Default behavior:** When `authorization_role` is omitted, the key defaults to `VIEWER` (`ApiKeyEntry.DEFAULT_ROLE`). Grant `OPERATOR` or `ADMIN` explicitly.

**Simple key format:** Keys defined using the simple string list (`api_keys = ["key1", "key2"]`) always receive ADMIN authorization.

### Authorization Failure Response

When an authenticated user lacks the required role for an endpoint, the server returns:

- **`403 Forbidden`** with a `application/problem+json` body whose `detail` names the plane and the axis:
```json
{
  "status": 403,
  "detail": "Management API authorization refused (authorization_role axis: ADMIN > OPERATOR > VIEWER, set per key as authorization_role; the roles that gate app-HTTP routes are a separate axis and do not apply here): Access denied: role VIEWER cannot access OPERATOR endpoint"
}
```

This is distinct from the authentication failure (an invalid API key answers 401 since #2926). The authorization 403 indicates the key is valid but the assigned role lacks permission.

---

## Request Routing

A management request may land on any core node, but where it is ultimately served depends on the route:

- **Control-plane read/write routes forward to the leader** (the control plane is leader-only). This covers cluster/node/slice status, topology, lifecycle, scheduled-task control-plane reads, config, controller, thresholds, observability depth, routes, and workers. A request received by a follower is transparently forwarded to the current leader.
- **Per-node diagnostic routes are served node-locally** (metrics, traces, alerts, logs, storage, DHT replication map, certificates). These report the receiving node's own view and are not forwarded.
- **Per-node addressed routes** (those with an `{id}` node parameter) are forwarded to the named node.

A request runs an operation only when its path matches that operation's route segment for segment; a path with extra segments never runs the parent route. A path that matches no route answers `404 Not Found` (`405 Method Not Allowed` with `Allow` when the path exists for other methods) to a caller who passes authentication and the role check, and `401`/`403` otherwise. A trailing slash is ignored. Paths under `/repository` are served by the artifact repository protocol. Two kinds of request are answered before authentication and route matching, so the rules above do not cover them: the probes at exactly `/health/live` and `/health/ready` (any method; with a trailing slash the path is authenticated like any other), and HTTP/1.1 WebSocket upgrades, which `/ws/status` and `/ws/events` accept and every other path answers with `404`.

The per-node addressed forms of the status, slice and in-flight reads are:

| Request | Same answer as | Role |
|---------|----------------|------|
| `GET /api/v1/nodes/status/{id}` | [`GET /api/v1/nodes/status`](#get-apiv1nodesstatus), from node `{id}` | VIEWER |
| `GET /api/v1/nodes/slices/{id}` | [`GET /api/v1/nodes/slices`](#get-apiv1nodesslices), from node `{id}` | VIEWER |
| `GET /api/v1/nodes/inflight/{id}` | [`GET /api/v1/nodes/inflight`](#get-apiv1nodesinflight), from node `{id}` | VIEWER |

## Request Bodies

An endpoint that reads a JSON body accepts only the members it declares, at the top level and in nested objects. Any other member is answered `400 Bad Request` with `Unknown field '<path>'` (for example `canary.stages[1].observeMinutes`), and nothing is applied: remove or correct the named member and send the request again. An endpoint that reads no body ignores what is sent. A member that is not text (a number, a boolean, a time) refuses `""`, a blank and `"null"` with `400 Bad Request` naming the member, whether the member is required or optional; a text member keeps them as its value. Application (slice) routes follow their own JSON options.

---

## Cluster Status

### Schema stability contract

A small set of response fields are consumed by automated tooling (the integration-test harness
parses them with field-path extraction and grep). These fields are **frozen**: they MUST NOT be
renamed or have their JSON type changed without a major version bump and a corresponding update to
every consumer. Adding new fields alongside them is always allowed. The contract test
`aether/tests/integration/lib/contract-test.sh` (driven by `lib/schema-contract.toml`) enforces
this at push time: it fails if a harness lib references a status field outside the frozen list, or
if a frozen field disappears from this document.

| Endpoint | Frozen fields |
|----------|--------------|
| `GET /api/v1/cluster/status` | `leaderId`, `coreCount`, `clusterPhase` |
| `GET /api/v1/nodes/status` | `nodeId`, `lifecycleState`, `isLeader` |
| `GET /api/v1/nodes/lifecycle` | array element `nodeId`, `derivedStatus` |
| `GET /api/v1/nodes/live` | `nodeId`, `swimAlive`, `reportedState` |

The historical `id` vs `nodeId` rename — which silently broke harness field extraction until a
cloud run failed — is the regression this contract exists to prevent.

### GET /api/v1/nodes/status

Get overall cluster status including uptime, cluster info, slice count, and metrics summary.

**Response:**
```json
{
  "uptimeSeconds": 123456,
  "cluster": {
    "nodeCount": 3,
    "leaderId": "node-1",
    "nodes": [
      {"id": "node-1", "isLeader": true, "kvState": "READY", "derivedStatus": "READY"},
      {"id": "node-2", "isLeader": false, "kvState": "READY", "derivedStatus": "READY"}
    ]
  },
  "sliceCount": 5,
  "metrics": {
    "requestsPerSecond": 1500.0,
    "successRate": 99.5,
    "avgLatencyMs": 12.3
  },
  "nodeId": "node-1",
  "status": "running",
  "runtimeState": "ACTIVE",
  "lifecycleState": "READY",
  "clusterPhase": "NORMAL",
  "isLeader": true,
  "leader": "node-1"
}
```

`runtimeState` carries the JVM/process state machine (`NodeState`: `STARTING` / `JOINING` / `ACTIVE` / `DRAINING` / `STOPPED`) — "is the process up and serving".

`lifecycleState` carries the node's heartbeat-reported readiness (`SYNCING` / `READY` / `DRAINING`) as cached by the leader from the leader↔node heartbeat. This state is node-authoritative and is **never** stored in or committed to the KV-Store. Empty string when the leader has not yet received a heartbeat from the node (cold-start transient). See `aether/docs/specs/membership-architecture-v2-spec.md`.

### GET /api/v1/nodes/endpoint/{id}

Resolve a single node to its cluster-transport `host:port` and a best-effort reachability flag.
The request lands on any node and is forwarded to the node identified by `{id}` (via the standard
`nodeIdParam(0)` forwarding pattern shared with `/api/v1/nodes/status/{id}`, `/health/live/{id}`,
etc.), so the address returned is the target node's own view of its transport endpoint.

**Response:**
```json
{
  "nodeId": "node-1",
  "address": "10.0.0.7:7100",
  "reachable": true
}
```

- `address`: the node's cluster-transport `host:port` (no scheme). Falls back to the node's own
  advertised address during the cold-start window before it registers itself in its topology view.
- `reachable`: result of a best-effort TCP connect probe (2 s timeout) against `address`. A connect
  failure yields `false` without failing the request — the address is always reported so the caller
  learns where to dial. Equivalent to the harness `_resolve_live_endpoint` connect check.

### GET /api/v1/nodes/live

Unified live-node document served from **any** core node. Joins three sources into one view:
consensus topology (`address` + `role`), the SWIM-derived membership view (`swimAlive`), and the
node-reported work-state map (`reportedState`). The node universe is the union of topology and
reported-state keys. A **zombie** — a node still present in the reported-state map but absent from
both the topology and the SWIM membership view — surfaces with `swimAlive=false` and
`address=null`, and is counted in `zombieCount`.

**Response:**
```json
{
  "nodes": [
    {"nodeId": "node-1", "address": "10.0.0.7:7100", "role": "CORE", "swimAlive": true, "reportedState": "READY"},
    {"nodeId": "node-2", "address": "10.0.0.8:7100", "role": "CORE", "swimAlive": true, "reportedState": "READY"},
    {"nodeId": "node-3", "address": null, "role": "CORE", "swimAlive": false, "reportedState": "READY"}
  ],
  "liveCount": 2,
  "zombieCount": 1
}
```

- `swimAlive`: SWIM membership presence — the single source of truth for "is this node alive".
- `address`: `null` for a node not present in the consensus topology (e.g. a zombie known only via a
  stale reported-state entry).
- `role`: `"CORE"` / `"WORKER"` / `"SPOT"` from the node's `role` label, defaulting to `"CORE"`.
- `reportedState`: node-reported work-state (`SYNCING` / `READY` / `DRAINING`) from the metrics pong;
  empty string when no pong has been observed.
- `liveCount`: number of entries with `swimAlive=true`. `zombieCount`: the remainder.

### GET /api/v1/health

Get node health status including readiness and quorum.

**Response:**
```json
{
  "status": "healthy",
  "ready": true,
  "quorum": true,
  "nodeCount": 3,
  "connectedPeers": 2,
  "metricsNodeCount": 3,
  "sliceCount": 5,
  "buildTimestamp": "2026-11-11T10:00:00Z",
  "components": [
    {"name": "storage-maintenance", "status": "UP", "detail": "Storage maintenance ticks complete"}
  ]
}
```

- `components` (#800): one entry, `storage-maintenance`, which reports the leader's maintenance (`/health` is forwarded to the leader, where the passes run; a follower's own failures surface in its per-node metrics and operator warnings). Its `status` is `DEGRADED` while the latest maintenance ticks in a
  row had a failed pass, while no maintenance tick completed within three maintenance intervals (counted from node assembly
  before the first tick), or while one promotion cycle has been running that long; `detail` names which. Otherwise `UP`.
  It is informational: neither `status` nor `ready` here reads it, and `/health/ready` does not carry it, so a maintenance
  fault never takes a serving node out of rotation.

### GET /health/live

Liveness probe for container orchestrators. Always returns 200 if the process is running.
No authentication required.

**Response (200 OK):**
```json
{
  "status": "UP",
  "nodeId": "node-1"
}
```

### GET /health/live/{id}

Per-node variant of `/health/live`. The request lands on any node and is forwarded to the
node identified by `{id}` (via the standard `nodeIdParam(0)` forwarding pattern shared with
`/api/v1/nodes/status/{id}`, `/api/v1/nodes/inflight/{id}`, `/api/v1/nodes/slices/{id}`, etc.). Response
shape matches `GET /health/live`, but authentication does **not**: `ManagementServer.handleProbeRequest`
exact-matches only the bare `/health/live` path before the security gate runs, so the `{id}` form falls
through to `validateManagementSecurity` and requires authentication (VIEWER) like any other route when
`security_mode` is not `none`.

### GET /health/ready

Readiness probe for container orchestrators. Returns 200 when the node is ready to receive traffic, 503 when not ready.
No authentication required.

**Response (200 OK or 503 Service Unavailable):**
```json
{
  "status": "UP",
  "nodeId": "node-1",
  "components": [
    {"name": "consensus", "status": "UP", "detail": "Cluster active"},
    {"name": "routes", "status": "UP", "detail": "Route sync received"},
    {"name": "quorum", "status": "UP", "detail": "Reachable core members: 3 / required: 2"},
    {"name": "dht-admission", "status": "UP", "detail": "No DHT-backed storage instance awaiting its encryption-marker check"},
    {"name": "resources", "status": "DEGRADED", "detail": "database.audit (SqlConnector, warn): UNHEALTHY since 2026-12-25T09:14:07Z"}
  ]
}
```

Components checked:
- **consensus** — Is the node participating in consensus? DOWN during initial cluster formation.
- **routes** — Has the node received its initial route synchronization from the KV-Store?
- **quorum** — Does the node hold quorum? True iff its counted strict core-member set meets the
  consensus simple-majority threshold (`coreCount / 2 + 1`), sourced from the same per-node
  quorum-loss signal the minority self-drain uses. A minority partition (e.g. 2 of 5) reports DOWN.
- **dht-admission** — Has every DHT-backed storage instance passed its post-formation
  encryption-marker check? DOWN names the instances still pending (`#1052`). The check retries while
  the DHT cannot answer, for example while the ring is still converging after a join. The node stays
  `JOINING` until it completes, so the overall status is DOWN (503) for as long as this is DOWN.
- **resources** — Do the resources that slices on this node have open still answer (`#3943`)? The detail lists each one:
  section, type, `required` or `warn`, state (`PENDING`, `NOT_CHECKED`, `HEALTHY`, `UNHEALTHY`) and since when. A resource is
  UNHEALTHY after three failed checks in a row, 10 s apart, and HEALTHY again after one good answer.
  A pool that several sections share is listed once, and keeps the section it was first seen with, here and in the warning.
  - `UP` — no resource is unhealthy.
  - `DEGRADED` — only resources marked `warn` (the default) are unhealthy. The overall status stays UP and the answer stays 200.
  - `DOWN` — a resource whose section says `health = "required"` is unhealthy. The overall status is DOWN (503) until it is
    healthy again or no slice uses it any more.

  The component changes this answer only: the node's cluster state, placement and `/health/live` do not depend on it. The
  cause of a failure is not shown here, because the probe needs no authentication and a cause can name hosts and users; the
  node's log has it in full, and the `resource-unhealthy` event its client text (for a PostgreSQL server refusal the severity and SQLSTATE with the async driver and `Database connection failed` with a JDBC connector, for any other exception a fixed text). How to set the key, and why `required` is not the default:
  [Health Check](../slice-developers/resource-reference.md#health-check-health).

### GET /health/ready/{id}

Per-node variant of `/health/ready`. Forwarded to the node identified by `{id}` via the standard
`nodeIdParam(0)` forwarding pattern. Response shape matches `GET /health/ready`, but authentication
does **not**: `ManagementServer.handleProbeRequest` exact-matches only the bare `/health/ready` path
before the security gate runs, so the `{id}` form falls through to `validateManagementSecurity` and
requires authentication (VIEWER) like any other route when `security_mode` is not `none`.

### GET /api/v1/nodes

List all known cluster nodes with role and leader status.

**Response:**
```json
{
  "nodes": [
    {"nodeId": "node-1", "role": "CORE", "isLeader": true},
    {"nodeId": "node-2", "role": "CORE", "isLeader": false},
    {"nodeId": "node-3", "role": "WORKER", "isLeader": false}
  ]
}
```

- `role`: `"CORE"` (consensus participant) or `"WORKER"` (passive compute). Defaults to `"CORE"` if no `ActivationDirective` exists.

### GET /api/v1/whoami

Returns the principal, authorization role, and roles attached to the request's authentication context. Useful for integration-test identity assertions and operator triage — confirms which API key (or anonymous viewer fallback) the management plane resolved for the caller.

**Response (authenticated admin API key):**
```json
{
  "principal": "api-key:ops-admin",
  "authorizationRole": "ADMIN",
  "roles": ["admin", "service"],
  "authenticated": true
}
```

**Response (no API key supplied; anonymous viewer):**
```json
{
  "principal": "anonymous",
  "authorizationRole": "VIEWER",
  "roles": [],
  "authenticated": false
}
```

- `principal` — `api-key:<keyName>` / `user:<subject>` / `service:<name>` / `anonymous`. Identifies the entity the cluster authenticated.
- `authorizationRole` — coarse RBAC tier: `ADMIN`, `OPERATOR`, or `VIEWER`. See [Authorization (RBAC)](#authorization-rbac).
- `roles` — sorted, lower-case role values granted to the principal (e.g. `admin`, `service`, `user`).
- `authenticated` — `false` for the anonymous viewer fallback, `true` for any non-anonymous principal.

Route is `LOCAL` (no forwarding) — the answer is per-request, not per-cluster.

### GET /api/v1/warnings

The open FSM warnings of ONE committed state, read on the answering core node and labelled by that core's committed revision. Core nodes only; the route is not forwarded, so point the client at a core.

```bash
curl http://localhost:8080/api/v1/warnings
```

```json
{
  "revision": 1842,
  "warnings": [
    {"code": "STRAY", "subject": "node-4", "members": {"node-4": "..."}, "message": "..."}
  ]
}
```

- `warnings` are sorted by `code`, then `subject`. `members` are the parts of a subject that covers several instances (empty for a single-instance subject). `message` is the row's latest message, as the writing leader committed it. A closed row (a recovered warning: `open` false, no members) is not listed.
- **Refusals (503, typed, each with its own detail):** (1) the node is a worker (its replica holds no warning rows); (2) the core does not hold quorum (the same signal `/api/status`, `/api/health` and `/health/ready` report); (3) the core has committed no state yet (revision 0, genesis or a reset store); (4) the core's revision label is not exact (a snapshot restore moved the label without the content). Recovery: query another core, or retry; the not-exact refusal clears at the core's next snapshot install.
- **Staleness of a served answer:** the answering core's apply lag, which is not bounded. The quorum check is an observation read just before the store read, not a safety guard. `[mechanism: one KVStore monitor hold reads revision, exact flag and rows together]`
- **Guarantee:** the answer is one committed state of ONE core, read under one store monitor hold. It is not linearizable: two cores, or two requests to one core, may answer from different states. `revision` is the only ordering signal, and it is not monotone across cores, a reset, a snapshot install or a restart (a reset or restart returns it to a lower value). A served answer can trail the cluster by the core's apply lag. Do not use it as an automation gate (for example "no warnings, so proceed"): an empty list says only that this core's state at `revision` holds none.

CLI: `aether warnings`.

### GET /api/v1/events

Get cluster events from the event aggregator. Returns structured events including topology changes, leader elections, deployments, slice failures, and network events.

**Routing:** ANY — served from any core node, not leader-bound (#267). cluster-events is a replicated single-partition stream; a node that is not a cluster-events replica read-forwards to a CAUGHT_UP replica, so the endpoint stays available during leader churn/election (it previously returned 503 when no leader was present — exactly when operators most need events).

**Staleness:** a read served from a replica reflects that replica's CAUGHT_UP watermark, which may trail the owner by the in-flight replication window (typically sub-second under steady load). This is acceptable for observability and is preferable to a 503 during re-election. Reads are not linearizable across the partition.

**Query Parameters:**
- `since` (optional) -- an ISO-8601 instant with a zone, `2024-01-15T10:30:00Z` or `2024-01-15T12:30:00+02:00`: keep only the events **strictly after** it. An event exactly at the instant is not returned. Events are compared at millisecond precision, the precision of an event's `at`. Percent-encode the value in the URL: a bare `+` in a query string reads as a space. A value that does not parse (empty, a date alone, a time without a zone, epoch milliseconds) is refused with `400` and no events are read. An instant later than every event answers `200` with an empty list.

`since` selects by event time; it is not a delivery cursor. An event that reaches the log late can carry an `at` earlier than one a client has already read. A polling client should therefore ask for a window that overlaps its previous one and drop the events it already holds, by `details.eventId` (by `at` for an event without one).

- `code` (optional) -- keep only the events whose `details.code` equals this value. The match is exact and case-sensitive: a code is the stable kebab-case identifier of an operator warning (for example `swim-kill-gate-held`, see `OPERATOR_WARNING` under Event Types below), and `OPERATOR_WARNING` events are the ones that carry one. A code no event carries answers `200` with an empty list, not an error.
- `severity` (optional) -- a minimum level: keep the events at this severity or above, in the order `INFO` < `WARNING` < `CRITICAL`. `severity=WARNING` keeps `WARNING` and `CRITICAL` events. The value is case-insensitive; anything other than `INFO`, `WARNING` or `CRITICAL` (including `UNKNOWN`, which only marks a level the answering node cannot name) is refused with `400` and no events are read. An event whose own severity is `UNKNOWN` passes every `severity` filter, because the node cannot rank it below the minimum.

`code` and `severity` combine with AND, and apply to the events `since` selected. They filter the answering node's view of the feed; the staleness and de-duplication rules below are unchanged.

**Examples:**
```bash
# All events
curl http://localhost:8080/api/v1/events

# Events strictly after an instant
curl "http://localhost:8080/api/v1/events?since=2024-01-15T10:30:00Z"

# The same instant written with an offset: '+' is sent as %2B
curl "http://localhost:8080/api/v1/events?since=2024-01-15T12:30:00%2B02:00"

# One warning class
curl "http://localhost:8080/api/v1/events?code=swim-kill-gate-held"

# WARNING and CRITICAL events only
curl "http://localhost:8080/api/v1/events?severity=warning"

# Both: that warning class, only when it is CRITICAL
curl "http://localhost:8080/api/v1/events?code=core-absence-fence&severity=CRITICAL"

# 400: not a severity
curl "http://localhost:8080/api/v1/events?severity=loud"

# 400: not an instant
curl "http://localhost:8080/api/v1/events?since=yesterday"
```

CLI: `aether events [--since <instant>] [--code <code>] [--severity <level>]`.

**Response:**
```json
[
  {
    "at": {"packed": 111759497625600000, "nodeId": {"id": "node-1"}},
    "type": "NODE_JOINED",
    "severity": "INFO",
    "summary": "Node node-2 joined cluster (now 3 nodes)",
    "details": {
      "nodeId": "node-2",
      "clusterSize": "3"
    }
  },
  {
    "at": {"packed": 111759497691136000, "nodeId": {"id": "node-1"}},
    "type": "LEADER_ELECTED",
    "severity": "INFO",
    "summary": "Node node-1 elected as leader",
    "details": {
      "leaderId": "node-1"
    }
  }
]
```

`at` is the event's hybrid logical clock stamp: `at.packed / 65536`, rounded down, is its time in epoch milliseconds (the two events above are `2024-01-15T10:30:00Z` and `2024-01-15T10:30:01Z`), and `at.nodeId` is the node that stamped it.

**Event Types** (the 36 closed-set `ClusterEvent` variants; the `type` discriminator is the SCREAMING_SNAKE_CASE of the record name):

- `NODE_JOINED` -- a node joined the cluster (sourced from the transport `PeerJoined` handshake; leader-gated). Severity INFO.
- `NODE_LEFT` -- a node gracefully departed (consensus-committed decommission/drain decision; leader-gated). Severity WARNING.
- `NODE_FAILED` -- a node departure was confirmed via the FSM DEAD edge (the signal that also drives auto-heal; leader-gated). Severity CRITICAL.
- `LEADER_ELECTED` -- a node was elected cluster leader (leader-gated). Severity INFO.
- `LEADER_LOST` -- leadership was lost and an election is in progress (leader-gated). Severity WARNING.
- `QUORUM_ESTABLISHED` -- cluster quorum was (re-)established (leader-gated). Severity INFO.
- `QUORUM_LOST` -- cluster quorum was lost, as seen by a VOTER (not leader-gated: each node reports its own). A node outside the installed voter roster (an observer) never raises it; it raises the WARNING `OPERATOR_WARNING` `observer-consensus-lagging` instead. Severity CRITICAL.
- `DEPLOYMENT_STARTED` -- an artifact began deploying to a node. Severity INFO.
- `DEPLOYMENT_COMPLETED` -- an artifact finished deploying on a node (`details` may carry `durationMs`). Severity INFO.
- `DEPLOYMENT_FAILED` -- an artifact deployment failed on a node (`details` carries `reason`). Severity WARNING.
- `SCALE_UP` -- an artifact was scaled up to more instances. Severity INFO.
- `SCALE_DOWN` -- an artifact was scaled down to fewer instances. Severity INFO.
- `SLICE_FAILURE` -- every live instance of a slice version reported only bridge-level defects within the detection window (leader-detected, #1573). Severity CRITICAL.
- `AUTO_ROLLBACK` -- the leader committed an automatic rollback. `details`: `artifact`, `from`, `to`, `rollbackNumber`, `windowMs`, `requestId`, and `defects.<nodeId>` per hosting node. Severity CRITICAL.
- `CONNECTION_ESTABLISHED` -- a transport connection to a peer was established. Severity INFO.
- `CONNECTION_FAILED` -- a transport connection to a peer failed. Severity WARNING.
- `COMMUNITY_SCALE_REQUEST` -- **not currently produced** (#927): no code emits it; the type stays wire-pinned (tag 263) and never appears.
- `COMMUNITY_METRICS_SNAPSHOT` -- a community-tier metrics snapshot was recorded. Severity INFO.
- `ACCESS_DENIED` -- an operation was denied by RBAC (`details` carries `principal`, `method`, `path`, `requiredRole`, `actualRole`). Severity WARNING.
- `NODE_LIFECYCLE_CHANGED` -- a node lifecycle transition was requested/applied (leader-gated). Severity INFO.
- `CONFIG_CHANGED` -- dynamic config was added, updated, or removed. Severity INFO.
- `BACKUP_CREATED` / `BACKUP_RESTORED` -- no producer since the backup API was removed (#676); the types stay wire-pinned (tags 258/259) and never appear.
- `BLUEPRINT_DEPLOYED` -- a blueprint was deployed. Severity INFO.
- `BLUEPRINT_DELETED` -- a blueprint was deleted. Severity INFO.
- `STREAM_REGISTERED` / `STREAM_DELETED` -- **not currently produced** (#927): the stream-lifecycle emission points were never wired, so neither appears; the types (carrying the stream `ResourceAddress`) stay wire-pinned (tags 288/286).
- `ALERT_INJECTED` -- an operator-injected synthetic alert, replicated cluster-wide so every node serves it on `/api/v1/alerts`. Severity per inject.
- `TRACE_INJECTED` -- an operator-injected synthetic invocation trace, replicated cluster-wide so every node serves it on `/api/v1/traces`.
- `SELF_DRAIN_INITIATED` -- the draining node reports its own drain start (per-node fact, NOT leader-gated; see below). Severity WARNING.
- `STREAM_MEMORY_EXCEEDED` -- a node's off-heap stream budget was exhausted at stream create or growth (per-node fact, NOT leader-gated; throttled per `(stream, phase)`). Severity WARNING.
- `DEPARTURE_PUSH_INCOMPLETE` -- a gracefully-departing node could not confirm, within the drain grace window, that every locally-held DHT chunk reached a surviving replica (per-node fact, NOT leader-gated; see below). Severity WARNING.
- `SCALE_CAPPED` -- the leader autoscaler's requested instance count for an artifact was reduced by a cap before being applied (leader-side; emitted only on a real reduction). Severity WARNING.
- `THRESHOLD_BREACHED` -- a metric crossed an alert threshold (owner-gated; `details` carries `metric`, `nodeId`, `value`, `threshold`, `alertSeverity`). The durable alert HISTORY, not the source of truth for what is firing now. Severity follows the alert (WARNING or CRITICAL).
- `THRESHOLD_CLEARED` -- a breached metric fell below its hysteresis-adjusted clear point (owner-gated; `details` carries `metric`, `nodeId`, `value`, `clearedFrom`, `clearPoint`). Also written when a breached metric's threshold is removed (`reason: threshold_removed`) or the breaching node is declared dead (`reason: node_departed`): `details` then has `reason` and no `clearPoint`, and `value` is the value at the raise. Severity INFO.
- `COMMUNITY_MINTED` -- the leader minted a worker community: its committed `CommunityValue` appeared (`details`: `communityId`, `state`, `targetSize`, `role`). Severity INFO.
- `COMMUNITY_STATE_CHANGED` -- a community's committed lifecycle state changed; one event per edge (`details`: `communityId`, `from`, `to`, `targetSize`). `FORMING -> ACTIVE` is "formed", `ACTIVE -> DEGRADED` (severity WARNING, the only non-INFO edge) is live membership falling below the viability floor, `DEGRADED -> ACTIVE` is recovery, `-> DISSOLVED` is retirement by placement policy. Severity INFO otherwise.
- `COMMUNITY_MEMBER_JOINED` / `COMMUNITY_MEMBER_LEFT` -- a node was added to / removed from a community's committed roster (`details`: `communityId`, `nodeId`, `governorId`, `memberCount`). The roster is assignment, not liveness: a member that stops answering stays on it and shows up as the `ACTIVE -> DEGRADED` edge instead. Severity INFO. A force-killed worker is declared DEAD by the core once a death signal (SWIM-FAULTY or a transport disconnect) has held for `splitTimeout` (15 s by default) with no positive evidence NEWER than the signal. The governor keeps reporting a dead worker alive for up to `communityAbsence` after its last pong; such a stale report is ignored, a fresh pong, an admission or a SWIM-healthy edge vetoes, and a re-established link vetoes the transport signal. The DEAD edge raises the worker leave, which removes the activation directive; the governor's next authority write then commits the smaller roster and `COMMUNITY_MEMBER_LEFT` follows, and a replacement worker brings the community back to ACTIVE (`COMMUNITY_STATE_CHANGED` DEGRADED -> ACTIVE, `COMMUNITY_MEMBER_JOINED`). A worker evicted while merely partitioned is refused when it heals (DEAD is terminal for a NodeId) and must rejoin under a new id. [verified: `aether/forge/forge-tests/src/test/java/org/pragmatica/aether/forge/CommunityObservabilityForgeTest.java`, 2/2 green on bigboy at 5f2c189ff] [verified: `aether/aether-deployment/src/test/java/org/pragmatica/aether/deployment/membership/fsm/MembershipWorkerDeathTest.java`]
- `DHT_REPLICATION_UNSETTLED` / `DHT_REPLICATION_SETTLED` -- a live change of the DHT's `[replication]` factors has stayed unsettled for longer than 5 minutes, so every node still reads and writes at the stricter transitional quorums; and its complement, when it settles or a newer change replaces it (#1777). `details`: `changeVersion`, `replicationFactor`, `confirmationFactor`, `since`, `reason`, and `stage` on the first. Severity WARNING / INFO. Both events come from the committed change record and go through the cluster-events owner gate, so each is published at most once per transition: it is missed if the owner cannot publish at that moment. The usual cause is a member the leader's membership view still counts that is not reporting, or a core whose catch-up cannot complete. [unverified: the 5-minute edge is pinned at unit level only; no live run has held a change unsettled that long]
- `DHT_WRITER_STALE` / `DHT_WRITER_STALE_RESOLVED` -- this node's DHT writes have been refused for over 5 minutes by the replication-change fence, because they are stamped under an older `[replication]` change than the replicas have applied, and the node has not adopted the newer change; and its complement, once it has (#1777). Typically a live writer that the settle roster dropped: the leader's membership view held it `Dead`, or never tracked it. Raised by the refused node itself, which is the only emitter. It is a per-node fact, so it bypasses the owner gate. Published at most once per episode: it is missed if the node cannot publish at that moment. `details`: `nodeId`, `fence` (the change version its writes carry), `since`. Severity WARNING / INFO. Recovery: the node adopts the change when it next receives the committed record (a core through consensus, a worker through its projection); restarting it forces that.
- `STREAM_FAILOVER_REFUSED` / `STREAM_FAILOVER_RESOLVED` -- a stream partition's owner is dead and no in-sync replica is live, so failover elected nobody (CRITICAL); then an owner was elected or the owner returned (INFO). `details`: `stream`, `partition`, `owner`, `isr`, `live`, `reason`. Raised once per committed transition, never per reconcile: the leader commits the refusal into the partition's ownership record with a guarded write, every node derives the event from that committed change, and only the cluster-events partition owner publishes it; see the failure almanac. At most once if no node owns the cluster-events partition at that moment (bootstrap, quorum loss): every node then drops it with a WARN and a counter, and the committed `failoverRefused` flag and the `NoInSyncReplica` partition status remain the record. The event carries a deterministic `details.eventId` (partition, ownership epoch and term, ISR version, refusal count) so two copies published by two nodes during a membership change read as one; the id includes the refusal count committed with the flag, so a recurring refusal is a new event.
- `STREAM_CONFIG_CHANGE_NOT_APPLIED` -- node backstop. The commit refuses a change of a fixed setting first, so this event is no longer raised for a refused change: a declared create fails naming the setting, and the management and publish paths log a WARN on the writing node only, and only when their own proposal is refused (a raced create). It reports a committed config for a running stream that does not take effect over what the node enforces (WARNING): it has other `confirmation_factor` or `replication_factor` values, higher or lower (the factors of an existing stream cannot change), or it has a different partition count (never re-shaped onto the existing rings). `details`: `stream`, `requestedConfirmationFactor`, `effectiveConfirmationFactor`, `reason` (the actual cause), `eventId`. Raised once per such committed config, compared with the enforced one, never for an adopted change, a new life or a replayed Put; a point event, a later change does not resolve it. A slice's publisher or consumer binding that declares another partition count, with every other fixed setting equal, does not fail: it routes by the committed count and logs a WARN.
- `STREAM_ISR_BELOW_MINIMUM` / `STREAM_ISR_RESTORED` -- a stream partition's committed in-sync set fell below its `confirmation_factor`, so acknowledged publishes to it are refused with `NOT_ENOUGH_REPLICAS` (WARNING); then it reached the factor again (INFO). `details`: `stream`, `partition`, `owner`, `isr`, `fenced`, `confirmationFactor`. Raised once per transition across the factor, never per ISR change (a committed config change that moves the enforced factor across the ISR size raises it too, with no ISR commit): every node derives it from the committed ownership record and only the cluster-events partition owner publishes it; `details.eventId` is derived from the committed record, so two copies published by two nodes during a membership change read as one. See the failure almanac.
- `STREAM_LINEAGE_RESTARTED` -- a stream partition's owner began a new epoch WITHOUT a change of owner: its ring was rebuilt (a restart without a WAL, a lazy re-materialize, a re-created stream), so consumers that read the old epoch past `details.startOffset` re-read from it. Severity INFO: the commit proves a ring restarted, not that records were lost (activation may have pulled every record back from replicas); the loss witness is the per-node `OPERATOR_WARNING` `stream-consumer-rewound`. `details`: `stream`, `partition`, `owner`, `oldEpoch`, `newEpoch`, `startOffset`. Derived on every node from the committed ownership record and published once by the cluster-events owner; an owner change is `STREAM_FAILOVER_*`, not this event.
- `ROUTE_PREFIX_COLLISION` / `ROUTE_PREFIX_COLLISION_CLEARED` -- two slices of different artifacts are serving the same HTTP route in the committed route table, so one of them serves nothing (the lexically smaller coordinate wins) (WARNING; `details`: `method`, `prefix`, `artifacts` (the claiming artifact bases, comma separated), `eventId`); then only one artifact claims it (INFO). Blueprint publish REFUSES an identical-route collision it can see, naming both slices and the route: a collision between two slices of the blueprint being published is a 400, one with an already-stored blueprint is a 409 naming that blueprint and slice, so this event is for what admission cannot see: a slice jar unavailable at admission, racing publishes, a slice deployed another way. Derived on every node from the committed route table and published once by the cluster-events owner; `eventId` is the route, the claimants and the newest `registeredAt`.
- `SCHEDULED_TASK_FIRE_HELD` / `SCHEDULED_TASK_FIRE_RELEASED` -- a scheduled task's previous fire is still in flight when its next tick arrives, so the task is not firing (up to the completion bound) (WARNING; `details`: `task`, `node`, `fireAt` (when that fire started), `inFlightMs` (at the first skipped tick), `eventId`); then that fire resolved (INFO; `outcome` is `executed`, `failed`, `unknown` (the bound passed with no response) or `completed` (a manual trigger's claim), `inFlightMs` in all). Raised ONCE per in-flight fire (the per-tick log line is DEBUG), by the node whose scheduler holds the fire and published from there (a per-node fact, not owner-gated); throttled per task and node to one event per 60 s, a hold the window held back is announced after it only if the fire is still in flight, and a release is never announced without its hold.
- `SCHEDULED_TASK_OUTCOME_UNKNOWN` / `SCHEDULED_TASK_OUTCOME_RESTORED` -- a scheduled task's newest fire has an unknown outcome (WARNING; `details`: `task` as `section/artifact/method`, `node` for an ALL-mode task, `fireAt` (when the newest fire started), `eventId`); then it does not (INFO): `reason` is `later-fire` (a later fire completed), `late-answer` (the newest fire's late response arrived; `late` is `true`) `task-removed` (the task was removed while unknown) or `node-departed` (the node that fired a per-node row left the cluster for good while it was unknown; the leader closes the row, whose `lastOutcome` then reads `NODE_DEPARTED`); `outcome` is `executed`, `failed` or `unknown` (task-removed, node-departed), and `fireAt` is that of the UNKNOWN it closes. Derived on every node from the committed task state, published once by the cluster-events owner, and throttled to one event per task per 60 s: an UNKNOWN held back by the window is announced after it only if the task is still unknown, and a RESTORED is never announced without its UNKNOWN. A fire whose response never arrives cannot hold the condition: the next fire that completes ends it. A task that stops firing while unknown stays unknown.
- `OPERATOR_WARNING` -- a condition an operator needs to see, raised by the node that observed it (per-node fact, NOT leader-gated; see below). Severity WARNING or CRITICAL, fixed per code.

The four community events are derived from committed records, so every node observes them and only the cluster-events owner publishes
them, not every node. Delivery is the owner-gated contract of `guarantees.md` row 14b: at-least-once across an ownership handover (a raise
on both sides appears twice, with distinct `eventId`s), and dropped and counted while ownership is unresolvable. They record what the core
can see. A worker that loses the core fences itself locally and writes nothing, so no `-> DISSOLVED` event exists for
that case; see [`GET /api/v1/cluster/communities`](#get-apiv1clustercommunities) for how that boundary looks.

`GENERATION_CHANGED` no longer exists (#722). It was documented and consumer-wired but never produced: the
v1 spec's leader-resident reconciler that would have emitted it was never built, and the epoch the cluster
actually keeps is `(leaderTerm, tenure-tick)` — the tick advances once per ping interval of leadership, so an
event per advance would be a 1 Hz stream with no information beyond "the leader is still the leader". Leader
changes surface as `LEADER_ELECTED`/`LEADER_LOST`; the current epoch is read on demand from
`GET /api/v1/cluster/generation`.

**Delivery when a publish fails (#1640).** A node whose event publish does not land keeps the event and re-sends it. The common case is a forward to a cluster-events owner that has just died, which reports "Publish outcome unknown". The node re-sends once a second with backoff up to 8 s, and immediately when the partition gets a new owner, for up to 5 minutes. It holds at most 1,024 such events and drops the oldest beyond that. Every dropped event is counted, and one WARN line names the dropped event types on the next publish that lands (during a long outage, the counters are the only live signal); the first expiry is also logged once at ERROR. Each event carries `details.eventId` (`<node-process incarnation>:<sequence>`), and a re-sent event keeps it, so an event that did land before its outcome was known is not listed twice: `GET /api/v1/events` de-duplicates every read by `eventId` (events without one by `at`) and lists events in `at` order. The live feed follows an offset cursor and sends events in the order they land, so a late event is still sent, possibly after events with a later `at`. It sends each event once for as long as its first copy is retained: it remembers every `eventId` it sent until retention trims that event, so a re-sent copy is not sent again, and a copy landing after its first copy was trimmed is sent a second time. After an owner failover, the new owner can reuse offsets the feed already read; the feed then re-reads the log from its oldest retained offset (on the node applying the ownership change, or when the log moves back below its cursor) and sends only what it has not sent. A worker learns of the ownership change from its metadata projection (polled once a second), so on a worker these events can arrive a little later, but they are not lost while retained. `eventId` collapses the copies of ONE raise: an owner-gated fact raised on both sides of a cluster-events ownership handover appears twice, with distinct `eventId`s (at-least-once across a handover; see guarantees.md row 14b). **The raw stream read (`GET /api/v1/streams/system/cluster-events/1.0.0/read/{partition}`) does not de-duplicate or sort:** it returns the log as stored, so it can show a re-sent event twice and out of `at` order; de-duplicate by `details.eventId`. The limit: redelivery needs a writable owner. On a cluster where the dead owner is not re-placed, or a partition flagged for an operator, the held events expire after 5 minutes, counted, and the logs are the only record.

`SELF_DRAIN_INITIATED` (severity `WARNING`) is emitted by the draining node itself when its `SelfDrainCoordinator` flips from `ACTIVE` to `DRAINING` (see `aether/docs/specs/membership-architecture-v2-spec.md`). Unlike most other events, this one is NOT leader-gated — a partition victim is the only authoritative source for "I'm self-draining" and may not be able to reach the leader at all. `details` carries `nodeId` (the draining node), `reason` (one of `sustained-below-quorum`, `quorum-disappeared`, `rabia-paused`), and `graceMs` (the configured in-flight grace before forced halt). Best-effort: if the publish does not reach a quorum before `Runtime.halt(2)` lands, the event is lost.

`DEPARTURE_PUSH_INCOMPLETE` (severity `WARNING`, issue #427) is emitted by a gracefully-departing node when its bounded departure-push (which forwards every locally-held DHT chunk to its new replicas before the node halts) could not confirm all chunks reached a surviving replica within the drain grace window. Like `SELF_DRAIN_INITIATED` it is NOT leader-gated — the leaving node is the only source of truth for its own unpushed chunks. `details` carries `nodeId`, `keysAtRisk` (count of unconfirmed chunks), and `sampleKeys` (a bounded, comma-joined hex sample of the at-risk keys, for operator follow-up). Best-effort: the keys are named rather than silently lost, but if the publish does not land before `Runtime.halt(2)`, the event is lost, and a push that a core absence cuts while it runs (#3374) emits none.

`OPERATOR_WARNING` (issue #1574) is one generic event for many conditions. Use `details.code` to identify the warning: it is a stable kebab-case identifier from the `OperatorWarningCode` catalogue, never renamed once shipped. Filter on it with `GET /api/v1/events?code=<code>` or `aether events --code <code>` (#1631), and select a minimum severity with `severity=` / `--severity`. `details` also carries `subsystem`, `subject` (the peer, `stream[partition]` or `core` the warning is about), `nodeId` (the reporting node) and `suppressedSince`. `summary` is the exact message the node logged, and the node's log line carries the same text prefixed with `[code]`. Emission is throttled to one event per `(code, subject)` per 60 s per node, except an INFO recovery code, which follows the warning it closes (see `stream-consumer-state-repaired`); `suppressedSince` counts the occurrences held back since the previous event for that key, and the log line is written for every occurrence. A full window is consumed only by an event that is published: after a failed publish (bootstrap, replay) the key waits a 5 s retry window, then the next occurrence goes through and counts the lost one. A key whose publishes keep failing is attempted at most once per 5 s; the first success restores the 60 s window. A key idle for 120 s is evicted; if it still held occurrences back, one aggregate WARN log line reports their total. The node hands each warning to a bounded queue (256), so raising one never waits for the event log; a burst beyond that drops events (never log lines) and the next accepted warning logs how many were dropped. Current codes:

- `swim-kill-gate-held` (WARNING — SWIM is holding the death of a long-healthy peer that only this node accused)
- `core-absence-fence` (CRITICAL — a worker lost the core and is dissolving locally)
- `own-directive-retired` (CRITICAL — a live worker's own activation directive was removed, or was delivered naming a community other than the one it was first directed to, so it halts with exit code 2 (a directive committed after the removal does not cancel the halt; a worker changes community only by retirement and a fresh join); subject is the worker's node id; no recovery code, the node returns only by joining again)
- `replica-fsync-failed` (WARNING — a replica withheld its ack because fsync failed; the owner does not count that copy)
- `node-never-joined` (WARNING — a configured core member died on this node's view without this node ever observing it reachable; it never joined, so no `NODE_FAILED` event or CRITICAL node-health alert is raised for it, issue #1835)
- `node-removed-by-majority` (WARNING — this node applied its own committed record saying it has departed: the majority removed it, and it exits with code 78; `subject` is the node; recovery: start it under a fresh NodeId, because a restart under the same one exits again)
- `swim-member-address-conflict` (WARNING — an ANNOUNCE for a member arrived from an address other than the one that member is pinned to and was refused, or gossip carried another address for a pinned member and its address was ignored; `subject` is the member, the message names both addresses; replace the member under a fresh NodeId or restore its address)
- `gossip-key-unknown-from-peer` (WARNING — a SWIM datagram arrived under a gossip key id this node does not hold, usually from a node that booted with only its `cluster_secret`-derived key after the cluster rotated its gossip key; it catches up once it joins consensus and replays the rotation record; once per sender address until it recovers, at most 16 new senders per minute; `subject` is the sender's address, never a key; a warning never followed by its recovery means the sender did not catch up, issue #1200)
- `gossip-key-peer-decrypted` (INFO — the recovery of `gossip-key-unknown-from-peer`: a datagram from that sender decrypted; same `subject`)
- `gossip-key-unknown-senders-suppressed` (INFO — more than 16 new sender addresses sent gossip under an unheld key id within a minute, almost certainly spoofed, and were not reported one by one; the message gives the count, a lower bound at 1024; `subject` is `unknown-gossip-key-senders`; a point event with no recovery, issue #1200)
- `swim-member-identity-conflict` (WARNING — an ANNOUNCE presented a process token that the member's live process did not answer with; ignored, nothing retired; `subject` is the member)
- `stream-owner-lease-lapsed` (WARNING — #2981: this node's ownership lease lapsed because a renewal round took more than `owner_lease - owner_lease_renewal`, so it stops completing CF >= 2 publishes "ok" until a renewal lands; once per lapse edge, `subject` is the node. Registered with the config step of #2981; nothing raises it yet)
- `stream-owner-lease-restored` (INFO — the recovery of `stream-owner-lease-lapsed`: a renewal landed, same `subject`)
- `node-clock-rate-divergence` (WARNING — #2981: this node's monotonic and wall clocks diverged by more than `clock_drift_bound` over a renewal interval, so the lease arithmetic no longer holds and an acknowledged write can be lost; weak detection that misses a daemon slewing both clocks, `subject` is the node. Registered with the config step of #2981; nothing raises it yet)
- `node-clock-rate-normal` (INFO — the recovery of `node-clock-rate-divergence`: the clock rates agree within the bound again, same `subject`)
- `stream-truncation-refused` (WARNING — #2981: a ring truncation was asked to cut below the partition's visible offset with CF >= 2 lineage and was refused; the owner's lineage rule makes this cut unreachable, so it is a defect and the partition's quarantine stands; the message names stream, partition, `keep` and `visible`; the metric `aether.stream.truncation.below_visible{outcome=refused}` counts it. Registered with the config step of #2981; nothing raises the event or the metric yet)
- `stream-truncation-quarantine-cleared` (INFO — the recovery of `stream-truncation-refused`: the partition's quarantine cleared, same `subject`; the raise point is owed by the quarantine-clearing steps of #2981)
- `stream-truncation-retracted` (INFO — #2981: a truncation below the visible offset proceeded as a counted retraction (CF = 1 or non-durable); a point event with no recovery; the metric `aether.stream.truncation.below_visible{outcome=retracted}` counts it. Registered with the config step; nothing raises it yet)
- `stream-event-exceeds-read-cap` (CRITICAL — a partition's owner promotion is refused because a peer answered its watermark probe with a page cut before its first event, which alone exceeds that peer's `maxReadResponseBytes`; raise the cap on that peer; `subject` is `stream[partition]`, issue #1431)
- `stream-consumer-state-diverged` (WARNING — a declarative stream consumer this node held as attached had no subscription in its consumer runtime, so that partition was not consumed while reported attached; a reconcile pass forgets and re-attaches it, issue #752; `subject` is `group:stream[partition]`)
- `stream-consumer-detach-found-nothing` (WARNING — a detach or abandon found no subscription in the consumer runtime: delivery had already stopped and no final cursor flush was made; a point event, state already reconciled, with no recovery event, and independent of `stream-consumer-state-diverged` for throttling; same `subject`, issue #752)
- `stream-consumer-state-repaired` (INFO — the recovery of a `stream-consumer-state-diverged` that a reconcile pass found, same `subject`: the consumer is attached again and resumes from the group's last committed cursor, or the pass no longer wants it on this node; raised by the pass that finds it repaired, normally the same pass. A detach-found divergence is the separate point-event code above and has no recovery event. A recovery is published only for a subject whose `diverged` event is in the event log and not yet closed, once per such event, and is not throttled on its own: so you do not see a `repaired` without its `diverged` except in one case: if the `diverged` publish reported an unknown outcome (it may have landed) and redelivery then gave up, the held `repaired` is released, because an alarm left open forever is worse than a `repaired` whose `diverged` may be missing, and a `diverged` you saw is not left open by a throttled `repaired`. If the `diverged` event is still being redelivered when the recovery is raised, the recovery waits for it and is dropped if redelivery gives up on it. Publishing a recovery also ends the `diverged` throttle window for that subject, so a divergence that recurs right after a repair is shown again: a subject that flaps produces one `diverged`/`repaired` pair per flap, at most one per reconcile pass. The pairing state is in memory: after a node restart, a `diverged` published before it has no matching `repaired` (the open condition is re-evaluated on the next pass, but only a new `diverged`/`repaired` cycle closes it in the feed), so treat a `diverged` older than the node's last start as unconfirmed. The log line is always written, at INFO)
- `stream-consumer-not-registered` (CRITICAL — a slice's declared stream consumer could not be registered at activation; the slice activated but that consumer receives nothing until the cause, usually the stream section, is fixed and the slice re-activated; `subject` is `<slice>.<method>[<section>]`, issue #1935)
- `stream-consumer-registered-again` (INFO — the resolved counterpart: a consumer raised as `stream-consumer-not-registered` now registers; raised only for that same `subject`, never for a consumer that always registered, and not when the slice is removed in between. Like `stream-consumer-state-repaired` it is published only after a published `stream-consumer-not-registered` event for the same subject, once per such event, and is not throttled on its own)
- `stream-consumer-drain-failing` (WARNING — a stream consumer's delivery pass has thrown on 5 consecutive attempts, so the consumer delivers nothing; subject `stream[partition]/group`, the message names what was thrown and its top frames; the consumer keeps retrying with a backoff that doubles from 50 ms to 10 s, issue #1934)
- `stream-consumer-drain-restored` (INFO — the end of a `stream-consumer-drain-failing` run: a pass read the partition again, or the consumer was cancelled while the alert stood (message says which); published only after a published `stream-consumer-drain-failing` for the same subject, once per such event, like `stream-consumer-state-repaired`)
- `stream-consumer-behind-ring` (WARNING — a declarative consumer's cursor is below its partition's ring tail, so its reads are served from the sealed tier; once per episode, at the first read that needs the tier; subject `stream[partition]/group`; a new `earliest` group on a stream with sealed history raises one episode by design, issue #2201)
- `stream-consumer-back-in-ring` (INFO — its recovery, same subject: a read was served from the ring again, or the consumer was cancelled while behind it)
- `stream-consumer-cursor-expired` (CRITICAL — the records at the group's cursor are no longer held by the partition's owner (reclaimed by retention) and the group had not read them, so the cursor moved forward to the earliest offset the owner holds and the range is never delivered; the one case in which a declarative consumer skips records; subject `stream[partition]/group@<earliest>`, the message names the skipped range and its count; raised once per expiry, issue #2201)
- `stream-consumer-cursor-resumed` (INFO — its recovery, same subject: the cursor is re-established, because a read from the offset it moved to succeeded, the cursor moved again first (a later expiry or a rewind), or the consumer was cancelled (the message says which); it closes the alert, not the loss: the skipped range stays undelivered)
- `stream-consumer-sealed-range-missing` (WARNING — the group waits at an offset that no sealed segment holds while a later one is sealed, a hole above what retention reclaimed; the cursor does not move; subject `stream[partition]/group@<offset>`, the message names the range, issue #2201)
- `stream-consumer-sealed-range-restored` (INFO — its recovery, same subject: a read from that offset succeeded, the cursor moved off it, or the consumer was cancelled)
- `stream-consumer-detach-wait-exceeded` (WARNING — a consumer re-subscribed on this node started without the previous consumer's detach flush, which did not settle within the 30s detach-wait bound (#1960): its cursor-store commit is wedged. The successor starts from the cursor the store holds; a held commit that lands later with a lower cursor is refused by the cluster checkpoint (#1961), while the node-local cursor can still be lowered and a resume ranks both by (epoch, offset). Once per held flush; subject `stream[partition]/group`. Recovery: none needed for delivery; investigate the cursor store if it recurs)
- `stream-consumer-detach-wait-settled` (INFO — its recovery, same subject: the held detach flush has settled)
- `stream-consumer-cursor-unreadable` (WARNING — a consumer's cursor fetch failed, so it has not started and retries the fetch with backoff (#3283); it never starts at the group's reset point instead. On a worker the committed cursor is read from a core node through consensus, and a read that gets no answer is not "no cursor". Once per run of failed fetches; subject `stream[partition]/group`. Recovery: restore a reachable core quorum (a worker) or the node's cursor store; the consumer starts by itself on the next successful fetch)
- `stream-consumer-cursor-readable` (INFO — its recovery, same subject: a fetch read the cursor and the consumer started from it, or the consumer was cancelled while its fetch was failing)
- `entity-ownership-unsettled-mint` (WARNING — the leader minted a durable-entity keyspace's first ownership records over a hosting set that kept changing for the first-mint ceiling (6 tick intervals of time, 30 s); `subject` is the keyspace, the message gives the number of set changes seen. Owners may move once the set settles, each move opening a transient not-held window for that arc; nothing to clear, the state ends when the set has been quiet for 2 tick intervals (10 s), issue #1734)
- `slice-start-awaiting-target` (WARNING — a LOAD, ACTIVATE or ACTIVE claim this node refused for want of a committed `SliceTarget` has stayed parked for 2 minutes on the node's clock; the park is untouched and is re-driven when the target arrives, issue #1109; `subject` is `<artifact>@<node>`)
- `slice-start-deferral-ended` (INFO — the recovery: the target arrived, or the parked entry was superseded, removed or dropped as stale; raised only for a subject whose `slice-start-awaiting-target` was raised)
- `apply-deadline-exceeded` (WARNING — an FSM2 blueprint apply (LEGACY ignores the deadline) did not resolve (every declared slice ACTIVE) within `[timeouts.deployment] apply_deadline` and was closed by the deadline: ROLLED_BACK under ALL_OR_NOTHING, FAILED under BEST_EFFORT, cause `apply-deadline-exceeded`, issue #970; `subject` is the blueprint; recovery: republish or delete the blueprint; leader churn shorter than the deadline can postpone it, see #3120)
- `apply-deadline-cleared` (INFO — the recovery: the blueprint's outcome was replaced by a republish or removed; raised only for a subject whose `apply-deadline-exceeded` was raised)
- `rollout-dropped-target` (INFO — the start of a rolling update dropped the version of an earlier publish that had not taken the slice yet, because the rolling update decides which version the slice runs; `subject` is the slice, and the message names the dropped version, its instance count, the application and version that published it and both versions of the rolling update, and says to publish that version again after the rolling update if it is still wanted; the leader also logs the message at WARN; not raised when the earlier publish was of the version being rolled out, because that version is deployed; a point event with no recovery)
- `placement-audience-empty` (WARNING — a committed target is not placed because its placement audience is empty (#3815): under `WORKERS_ONLY`, no worker sits in an ACTIVE community, which on a small cluster means every community has fewer live members than `[community_policy] viability_floor` (default 3, the DHT replication factor); under the other policies, no core is ready; raised once per episode; `subject` is the target (the artifact without its version), the message names the policy, each community with its state and live members, and the floor. Add workers, or lower `viability_floor` and set `allow_below_rf = true`)
- `placement-audience-available` (INFO — the recovery, same subject: the audience is no longer empty, the placement no longer parses, or the target was removed; published only after a published `placement-audience-empty` for the same `subject`)
- `deployment-engine-mismatch` (WARNING — this node's deployment engine disagrees with the engine the cluster committed, or the cluster has an incarnation and no engine marker (formed by rc4 or earlier); the node refuses itself and exits when its window ends; `subject` is the node; recovery: a production node has no engine setting, so an rc4 cluster cannot be upgraded in place and its backups do not restore into rc5 (#3310): form a new cluster on this build started with `restore = "fresh"`; a wrong committed marker needs re-genesis; closed by `deployment-engine-matched`)
- `route-unpublish-await-expired` (WARNING — a `PUBLISH_ROUTES` went ahead after waiting its whole 100 s bound for the same artifact's earlier `SUSPEND` route removal, which had not settled, so that removal may still delete the fresh routes; raised once per unsettled removal; subject: node and artifact)
- `route-unpublish-await-settled` (INFO — the recovery, same subject: the removal that outlived the bound has settled)
- `consensus-restore-refused` (CRITICAL — a node failed to restore responder consensus snapshots in three consecutive rounds, whatever the responder, phase or digest; raised once per run of failures; a snapshot is refused as a whole and never partially decoded; a snapshot that failed three times is no longer selected, and no snapshot below its phase is adopted; with no other candidate the node stays out of service in sync with no automatic exit; `subject` is the refusing node, the message names the latest responder, phase, digest and cause; repair or replace the responder's state, or replace the node, issue #2316)
- `consensus-restore-recovered` (INFO — the recovery: the node restored a readable snapshot; published only after a published `consensus-restore-refused` for the same `subject`)
- `consensus-quorum-incomplete` (WARNING — a node waits to start consensus because fewer core peers than a quorum have completed their handshake with it; it casts no ballot until a quorum has handshaken and agrees on every label the cluster requires to agree, and waits without a deadline; raised once per wait episode, after the join wait bound; `subject` is the waiting node, the message names the core peers not yet handshaken; issue #3525)
- `consensus-quorum-complete` (INFO — the recovery, same subject: the wait ended because a quorum of the core has handshaken and agrees on every required label; published only after a published `consensus-quorum-incomplete` for the same `subject`)
- `resource-unhealthy` (WARNING — a resource that slices on this node have open, for example a database, failed three checks in a row; the message names its type, its section, the slices that use it and the cause's client text (for a PostgreSQL server refusal the severity and SQLSTATE with the async driver and `Database connection failed` with a JDBC connector, for any other exception a fixed text; the node's log has the full cause); `subject` is the node and the section, `<node>/<section>`; `/health/ready` answers 503 only if the section says `health = "required"`)
- `resource-healthy` (INFO — the recovery, same subject: no resource of the section is unhealthy on this node any more; the last one answered a check or was released by the slices that used it, and the message says which)
- `observer-consensus-lagging` (WARNING — an observer, a node outside the voter roster such as an auto-heal replacement still joining, stopped applying consensus decisions while it catches up or after it lost sight of the quorum; it is not a voter, so this is not a quorum loss and no `QUORUM_LOST` is raised; routing on that node is quiesced until it observes again; `subject` is the node, issue #2306)
- `observer-consensus-resumed` (INFO — the recovery: the observer applies committed decisions again, or left the lagging state by being promoted to a voter, removed from the cluster or shut down (the message says which); published only after a published `observer-consensus-lagging` for the same `subject`, so an observer that never lagged shows none)
- `core-voter-syncing-stuck` (WARNING — raised by the leader, once per episode: a core voter stayed in one SYNCING episode for the stuck bound (5 minutes, a guess, not measured) while this leader led without interruption, its own consensus was active and the voter's reports kept arriving; it now counts as failed for the core voter reconciler: at most one such voter at a time, only while no voter has other failure evidence, replaced only by an admitted READY candidate, one seat per settled roster change; with no candidate nothing is removed; `subject` is the voter, the message names the elapsed time; recovery action: none when a candidate exists, otherwise restart or replace the voter or add core capacity; issue #2136)
- `core-voter-syncing-ended` (INFO — the recovery: the voter's SYNCING episode ended (a READY, missing or stale report, the raising node lost leadership (raised by that node on the loss itself) or its own consensus went inactive, the voter left the roster, for example by being healed, or the raising node did not evaluate for more than 5 seconds, for example during a reconfiguration: then the voter may still be stuck and a new episode starts from zero); exactly one per `core-voter-syncing-stuck`, from the node that raised it; published only after a published `core-voter-syncing-stuck` for the same `subject`)
- `genesis-seat-unreachable` (WARNING — genesis formed with a seat of the agreed roster that was not a connected peer when the roster was installed and was still not connected when checked once, 5 seconds after the install (a seat that is connected at that check is never named; the check needs no activation, so a node that installed genesis and never activates names its dead seat too): the seat reported the view earlier and is probably gone; formation is not blocked and auto-heal is expected to replace the seat; `subject` is the seat's node id. The seat that is named stays open until the node sees it connected or out of the roster on a consensus tick, which an activated node runs. Membership genesis raises the same code under two subjects of its own, from the committed leader only, while no node record is committed, once per entry into the condition: `membership-genesis-epoch` when the installed Rabia configuration is past epoch 0, so genesis refuses (a later epoch is never a genesis roster), and `membership-genesis-tokens` when the leader has waited longer than 3 genesis rounds (a provisional bound) for the live boot token of an epoch-0 roster member, the message naming those members. Neither is closed by `genesis-seat-reachable`: the exit is genesis committing or the genesis reset (stop every core and every connected worker or governor, then start the cores; see `operators/durable-control-recovery.md`))
- `genesis-seat-reachable` (INFO — the recovery: the seat is a connected peer again, or it left the voter roster (replaced); the message says which; published only after a published `genesis-seat-unreachable` for the same `subject`)
- `topic-tier-mismatch` (WARNING — an ephemeral-tier publisher delivered to a subscriber whose handler takes the delivery context (a durable-topic handler, which needs an envelope an ephemeral delivery does not carry); the delivery was refused and that event was NOT delivered to the subscriber, while the publish itself still succeeds (the ephemeral tier is at-most-once). Raised once per subscriber until a delivery to it succeeds; every refusal is counted on `aether.topic.delivery.undelivered` (tags `topic`, `address`, `slice`, `reason=tier-mismatch`). `subject` is `<topic address>/<subscriber artifact>:<method>`; declare the topic `durable` in the publisher slice's `resources.toml`, or drop the `MessageContext` parameter from the subscriber, issue #1337)
- `topic-tier-mismatch-resolved` (INFO — the recovery: a later delivery from the same publisher reached the same subscriber; published only after a published `topic-tier-mismatch` for the same `subject`)
- `worker-assignment-overdue` (WARNING — a worker still has no committed activation directive after the community-absence window (20 s by default), so its SWIM ANNOUNCE is held and the cluster's SWIM scope does not include it; typically the leader has not admitted it (capacity reservation or admission authorisation) or the directive was refused; `subject` is the node; replace the node under a fresh NodeId if it does not clear, issue #1840)
- `worker-assigned` (INFO — the recovery: the directive committed and the held ANNOUNCE was released; raised only after a `worker-assignment-overdue` for the same `subject`)
- `community-growth-blocked` (WARNING — a worker joined a source whose derived communities cannot take it: every community of the source is at the 200 ceiling and the source is at `community_policy.max_communities`; the worker has no community; `subject` is the source, the message names the worker and the bounds. Raise `max_communities` or `max_size` in the cluster config, or add worker capacity under another source; the worker takes a community when it is admitted again, issue #241)
- `community-growth-resumed` (INFO — the recovery: a worker of that source was admitted to a community again; published only after a published `community-growth-blocked` for the same `subject`)
- `community-assignment-unplaced` (WARNING — the leader's commit of a worker's community assignment was refused 3 times in a row because the community changed between decision and commit, so the worker has no community; `subject` is the worker; it takes one when it is admitted again, restart it if it does not, issue #241)
- `community-assignment-placed` (INFO — the recovery: the worker was assigned a community; published only after a published unplaced event for the same `subject`)
- `community-placement-parked` (WARNING — a community placement operation is parked in `DRAIN_UNCERTAIN` or `BLOCKED` and needs an operator unless it resumes by itself; `subject` is the community, the message names the operation, phase, both nodes and the command to clear it, issue #241)
- `community-placement-resumed` (INFO — the recovery: the operation left the parked phase by itself, a late drain acknowledgement or its target observed; may be published by a node other than the one that raised the warning)
- `community-placement-cleared` (INFO — the other recovery: an operator cleared the operation; names the operator, the reason, the phase and both nodes, which the clear left as they were; also closes the warning cluster-wide)
- `json-config-rejected` (CRITICAL — a committed `[json]` change was refused for a slice and its HTTP routes keep the JSON codec selection they had; `subject` is `<slice artifact>/json`, the message names each refused key, its value and why, and the selection kept; raised once per node on the transition into refusal; the same configuration fails the slice's next provisioning, issue #2378)
- `json-config-applied` (INFO — the recovery: a valid `[json]` configuration was adopted after a refusal; published only after a published `json-config-rejected` for the same `subject`)
- `instance-reap-held` (WARNING — auto-heal is disabled, so the cluster did not delete the instance of a node it would otherwise have reaped: a departed node, an orphan the sweep found, a surplus trim, the reap of a never-joined zombie, or the retry or re-check of any of them; `subject` is the node, the message names which. The instance is kept for diagnosis and keeps billing. Raised once per node by the leader that held the reap; enable auto-heal to have it reaped, or terminate it at the provider yourself)
- `auto-heal-scaling-held` (WARNING — auto-heal is disabled, so the cluster did not provision or terminate workers, begin a community placement operation, or drain a surplus core member on its own initiative; `subject` is `worker <source>/<role>`, `community <id>` or `core` (#3324); raised once per subject for the run of holds. A count or `target_size` changed while disabled, and an operator-directed retirement, are not held; a `worker` subject closes with `auto-heal-scaling-resumed` when its deficit or surplus is gone, and `core` when no surplus core member is left to drain (both the leader's surplus drain and the voter-excluded core retirement must have nothing pending), even while auto-heal stays disabled (#3358); a `community` hold closes only by the exits above, and a subject whose source, role or community was removed from the committed configuration, or whose count or `target_size` was changed, is released at the next core ask, i.e. the next quorum-safe pass of the leader)
- `auto-heal-scaling-resumed` (INFO — the recovery: auto-heal is enabled again and the paths act on their own again, or nothing is left to change for the subject (#3358); published only after a published `auto-heal-scaling-held` for the same `subject`)
- `worker-never-joined` (WARNING — a worker of an implicit worker topology (a topology entry placed without `[communities]`) did not join within the `replacement_ceiling` of its source (ten minutes where none is set), or disappeared before it joined, and the one worker created to replace it did not join either (#2360); `subject` is the replacement and the message names both. The leader holds the slot and its worker pass creates no further worker for it. A termination of an expired worker that gets no answer is asked for again on a pass after the same `replacement_ceiling`. The pass does not terminate a replacement that still exists; it is kept for inspection, and the slot opens when it joins, when its instance is removed, or when it is cleared with `POST /api/v1/nodes/unconfirmed/clear/{id}` (with force while the instance still runs). One that disappeared holds the slot until it is cleared or other workers fill the count. A change of the topology entry, the worker count included, or of the configuration of the source opens either; a kept replacement that still has not joined is then past its limit, so it is terminated, and replaced once if the count still needs it. The record is leader memory, not committed state: a new leader gives every unjoined worker, a kept one included, the full limit again, then terminates it if it still has not joined, and may replace once more. Raised once per replacement and leader)
- `worker-never-joined-resolved` (INFO — the recovery: the replacement no longer holds a slot (#2360); published only by the leader that raised the warning, from its pass over that topology entry: removing the entry, or declaring `[communities]` for a `worker` entry, publishes none)
- `instance-reap-released` (INFO — the recovery: auto-heal is enabled again and the reap is no longer held (it is then subject to the usual liveness and refusal checks), or the instance was deleted by a directed retirement after the reap was held, or the node joined the cluster again; published only after a published `instance-reap-held` for the same `subject`. Raised by the leader that held the reap, so a leader change in between leaves the held event open)
- `upload-node-cap-saturated` (WARNING — an upload was refused `429` because the node holds `[app-http.upload] max_concurrent` uploads; `subject` is the node; raised once per episode on the first refusal, not once per refused request; a per-principal refusal raises nothing; issue #2410)
- `upload-node-cap-restored` (INFO — the recovery: an upload finished and the node accepts uploads again; published only after a published `upload-node-cap-saturated` for the same `subject`)
- `upload-byte-budget-exhausted` (WARNING — an upload was refused `503` because the declared bytes of the uploads in flight reached `[app-http.upload] max_in_flight_size`; `subject` is the node; raised once per episode on the first refusal, not once per refused request; issue #2410)
- `upload-byte-budget-restored` (INFO — the recovery: releases left at most half of the budget reserved; published only after a published `upload-byte-budget-exhausted` for the same `subject`)
- `storage-disk-tier-unavailable` (CRITICAL — a storage instance's disk tier could not be opened and the instance runs on memory plus the shared tier, so its writes are acknowledged without a durable local copy; raised for the instances the node placed itself (the synthesized `artifacts` and `content`, a derived path) and for `streams` on a directly built node, while an operator-written `disk_path` that does not exist or cannot open refuses the boot; `subject` is the instance, gauge `aether.storage.disk.degraded{instance}` is 1; fixed by repairing the path and restarting, so it has no recovery event)
- `storage-memory-tier-clamped` (WARNING — an instance's configured `memory_max_bytes` was cut because the memory tiers of all instances exceeded 25% of the maximum heap; `subject` is the instance, the message names the configured and effective bytes and the heap; boot-time, so it has no recovery event)
- `storage-demotion-refused` (WARNING — a durable tier is above its high watermark and holds the only durable copy of its blocks, so nothing is demoted; writes that need it fail with `TierFull` once it is full; `subject` is the instance; raised once per episode)
- `storage-demotion-resumed` (INFO — the recovery: the tier is back under its high watermark; raised only after `storage-demotion-refused` was offered to the event feed for the same `subject`)
- `storage-snapshot-write-failed` (WARNING — the instance's metadata snapshot cannot be written, so the references it holds are unprotected across a restart; `subject` is the instance; raised once, not on every 10 s tick)
- `storage-snapshot-write-recovered` (INFO — the recovery: a snapshot was written; raised only after `storage-snapshot-write-failed` was offered to the event feed for the same `subject`)
- `storage-snapshot-fell-back` (WARNING — the newest snapshot was unreadable and an older retained one was restored, so metadata recorded only in the unreadable file is lost unless a WAL replays it; `subject` is the instance; a restore happens once at boot, so there is no recovery event)
- `storage-tier-full` (WARNING — a write was refused because a durable local-disk tier is full; `subject` is the instance; raised once per episode, on the first refused write; the episode ends when a write at least as large as the smallest one refused in it fits, so a full tier alternating large and small writes raises once)
- `storage-tier-writable` (INFO — the recovery: a write at least as large as the smallest refused one fit on the tier; raised only after `storage-tier-full` was offered to the event feed for the same `subject`)
- `storage-dht-marker-unverified` (WARNING — the post-formation check of the instance's DHT encryption marker cannot complete, so its DHT tier stays gated and the node stays not-ready; `subject` is the instance; raised once, the check keeps retrying; a refusal aborts the boot instead)
- `storage-dht-marker-verified` (INFO — the recovery: the check completed and the DHT tier was admitted; raised only after `storage-dht-marker-unverified` was offered to the event feed for the same `subject`)
- `storage-maintenance-not-started` (WARNING — demotion, promotion or garbage collection could not be started when the node reported ready; `subject` is the instance, or `leader-maintenance` for the leader-pinned group)
- `storage-maintenance-started` (INFO — the recovery: the managers were activated; raised only after `storage-maintenance-not-started` was offered to the event feed for the same `subject`)
- `storage-maintenance-not-stopped` (WARNING — the leader-pinned storage maintenance group (demotion, garbage collection) could not be stopped when this node stopped leading, so it keeps running on a non-leader; `subject` is `leader-maintenance`; retried on each maintenance tick, up to 3 times)
- `storage-maintenance-stopped` (INFO — the recovery: the group was stopped, or this node leads again; raised only after `storage-maintenance-not-stopped` was offered to the event feed for the same `subject`)
- `storage-maintenance-pass-failed` (WARNING — one maintenance pass threw instead of completing, so that part of maintenance did nothing this tick; `subject` is `storage-maintenance/<part>` with part `demotion`, `garbage-collection` or `promotion`; raised once per part, the message carries the cause)
- `storage-maintenance-pass-recovered` (INFO — the recovery: the next pass of that part completed; raised only after `storage-maintenance-pass-failed` was offered to the event feed for the same `subject`)
- `storage-maintenance-pass-overdue` (WARNING — a maintenance pass has not completed within three maintenance intervals: `subject` `storage-maintenance/tick` when no tick completed in that time (a pass is blocked, or the ticks are not running), `storage-maintenance/promotion` when one promotion cycle has been running that long; raised once per `subject` by a watchdog on its own timer)
- `storage-maintenance-pass-completed` (INFO — the recovery: the next tick or promotion cycle completed; raised only after `storage-maintenance-pass-overdue` was offered to the event feed for the same `subject`)
- `storage-wal-tail-cut` (WARNING — a stream append log cut a torn tail while opening, bytes that were never acknowledged; `subject` is the instance; a cut happens once at open, so there is no recovery event)
- `storage-volume-guard-inactive` (WARNING — the unmounted-volume guard of the instance is off: its sentinel is on the same filesystem as the guarded volume and is lost with it, so the node would boot empty on an unmounted volume instead of refusing; `subject` is the instance; decided once at boot, no recovery event)
- `storage-wal-fail-stopped` (CRITICAL — an append log fail-stopped after a failed fsync, frame write or reopen and refuses every append; for a stream partition's WAL the `subject` is `stream[partition]` and the warning is raised once per partition log (#2201 D-01), every later publish to that partition is refused with `PartitionFailStopped` before it takes an offset, and gauge `aether.streams.wal.failstopped` counts the node's fail-stopped partitions; for any other log the `subject` is the instance, the message names the log, and it is raised once per instance; recovery for a stream partition: replace the node, see `wal.failStopped` (a node id never returns, so the replacement does not reopen the log); closed by `storage-wal-writable` when a whole-cluster restart reopens the same WAL under the same node id and it accepts a durable write, by `storage-wal-retired` when the node that raised it is removed or decommissioned (as when it is replaced), and superseded by that node's `NODE_FAILED` when it crashes; the instance subject has no recovery event. Named limit: the subject is the partition, not the node, so when two nodes fail-stop the same partition one node's close also closes the other's warning)
- `storage-wal-retired` (INFO — the recovery of `storage-wal-fail-stopped` for a stream partition, same `subject` `stream[partition]`, raised by the node that fail-stopped when its own removal or decommission commits, as when it is replaced; the message names the node and the departure. The log is not reopened. A shutdown is not a departure)
- `storage-wal-writable` (INFO — the recovery of `storage-wal-fail-stopped` for a stream partition, same `subject` `stream[partition]`: after a whole-cluster restart that keeps node ids, the partition's reopened WAL accepted its first durable write (a replaced node never reopens it). The fail-stop leaves a mark file `<partition>.failstopped` beside the WAL, written best-effort (a volume that refused the fsync may refuse the mark, and then no recovery is raised); the reopen that finds it raises this once and deletes the mark)
- `storage-prefetch-not-started` (WARNING — the instance's prefetch manager could not be activated when the node reported ready; `subject` is the instance)
- `storage-prefetch-started` (INFO — the recovery: the prefetch manager was activated; raised only after `storage-prefetch-not-started` was offered to the event feed for the same `subject`)
- `storage-stream-disk-cap-over-space` (WARNING — `[streaming] segment_disk_max_bytes` is larger than the space usable where stream segments are kept, so stream seals fail with `TierFull` before the cap is reached; `subject` is `streams`; decided at boot, no recovery event)
- `storage-stream-disk-space-unreadable` (WARNING — the space usable where stream segments are kept could not be read, so the streams disk cap fell back to its floor; `subject` is `streams`; decided at boot, no recovery event)
- `storage-integrity-failed` (CRITICAL — a block read from a tier did not hash to its id and the read failed; `subject` is the instance, the message names the tier and the block; raised once per instance, later failures are in the node log only; no recovery event, because nothing observable proves a repair)
- `storage-anchor-corrupt` (CRITICAL — the newest version of a durable anchor on one tier cannot be read back as written, or two durable tiers hold different values for it; the anchor is not read, and no older version is read in its place, until an operator accepts a version; `subject` is `<instance>/<anchor>@<tier position>:<tier level>`, or `<instance>/<anchor>@diverged` when two tiers disagree, so each tier and anchor is throttled and closed on its own; raised once per subject)
- `storage-anchor-readable` (INFO — the recovery: the newest version of that anchor on that tier reads back as written again, because a newer version was written or an operator accepted one; raised only after `storage-anchor-corrupt` was offered to the event feed for the same `subject`)
- `storage-write-behind-flush-failed` (WARNING — a write-behind flush to a slower tier failed, so an acknowledged block is not yet on that tier; `subject` is the instance; raised once per episode)
- `storage-write-behind-flushed` (INFO — the recovery: a later flush succeeded; raised only after `storage-write-behind-flush-failed` was offered to the event feed for the same `subject`)
- `storage-stream-wal-orphaned` (WARNING — at startup a stream has a life (WAL directory `<stream>@<incarnation>` and/or sealed segments) of an incarnation the committed config does not name, typically because the restored KV backup predates the stream's config; the stream runs under another incarnation and the life's acknowledged records are not read; `subject` is `<stream>@<incarnation>`, the message names the stream, the orphaned incarnation, the adopted one and the life's sealed-segment count; the WAL directory and the sealed segments are never deleted by adoption (the cluster state records no retirement of a life), and no CLI or API verb releases them; keeping the life is the safe default, deleting `<walPath of the streams storage instance>/<stream>@<orphan incarnation>` permanently destroys its unsealed acknowledged records (never the committed incarnation's directory), the sealed segments stay, and the warning repeats on every boot while they exist, until #1569, raised once per life per process, closed by `storage-stream-wal-released`; see the [backup-recovery runbook](../operators/runbooks/backup-recovery.md))
- `storage-stream-wal-released` (INFO — the recovery: a later adoption of the same stream in this process found the orphaned life gone from the node (an operator removed it) or adopted as the committed life (#1569); same `subject`; published only after `storage-stream-wal-orphaned`; a life released while the process was down is announced afresh, or not at all, by the next boot)
- `stream-retention-withheld` (WARNING — a node's stream retention has withheld a stream's sealed history for two consecutive passes: the node has no retention policy it can read for the stream (its committed config is not applied there yet, or its retention mode is unknown to the build), and a rule it cannot read is not authority to delete; nothing of the stream is reclaimed on that node meanwhile, so its disk use grows. Subject `node <nodeId> stream <name>` (#2201 3.2 item 2))
- `stream-retention-resumed` (INFO — the recovery, same subject: a pass judged the stream again, or the node no longer holds its sealed segments; the message says which)
- `stream-segment-unreadable` (WARNING — the block of a sealed stream segment cannot be read for its age for a reason no retry changes: a missing or wrong encryption key, a damaged or missing block; it is not read again until the node restarts, and retention judges it by the age of the next newer segment. Subject `node <nodeId> stream <name>[<partition>] <start>-<end>` (#2201 3.2 item 8))
- `stream-segment-unreadable-reclaimed` (INFO — the recovery, same subject: retention reclaimed the segment)
- `stream-segment-delete-failing` (WARNING — a node's collection of released stream segments from the cluster-shared tier has failed for three consecutive runs: the DHT write quorum is unreachable or its removes fail. The released segments are already out of the node's index, but their blocks stay on disk and in the DHT, so usage does not fall while this lasts. Subject `node <nodeId> storage streams` (#2258))
- `stream-segment-delete-recovered` (INFO — the recovery, same subject: a run completed with no failed delete)
- `stream-data-abandoned` (WARNING — at boot the data root holds stream or WAL directories of an earlier NodeId, which this node does not read: stream records and durable-entity state held only there are unavailable to this node although the disks survived; after a whole-cluster restart that is all of them. The message names each directory and its size; nothing is deleted or moved. Recover by republishing from the source, then remove the directories by hand. Subject: `<nodeId>@<data root>`; if the marker file that lets a later boot clear it could not be written, the message says so and the warning will not clear automatically (#2825; real fix #1569))
- `stream-data-abandoned-cleared` (INFO — the recovery, same subject as the warning it closes (the node id read from the marker): a later boot found no directory of another NodeId under the data root; raised only when the marker file `.stream-data-abandoned` beside the data root, left by the warning, exists, and the marker is deleted after the raise; closes across nodes, so a new process closes it)
- `stream-segment-dht-near-full` (WARNING — a node's DHT engine holds 85% or more of `[streaming] dht_segment_max_bytes` as live plus tombstone bytes of `stream-segments`; tombstones are not capped but count here as heap. Subject `node <nodeId> dht prefix stream-segments` (#2258))
- `stream-segment-dht-near-full-cleared` (INFO — the recovery, same subject: live plus tombstone bytes fell below 80% of the cap)
- `stream-segment-dht-full` (CRITICAL — a node's DHT engine refused a client put for the cap on `stream-segments`; raised once per episode, at the first refusal, naming the cap, the usage and the refused size. Seals that need this replica fail. Subject `node <nodeId> dht prefix stream-segments` (#2258))
- `stream-segment-dht-full-cleared` (INFO — the recovery, same subject: live bytes fell below 85% of the cap)
- `stream-segment-disk-pressure` (WARNING — the durable local-disk tier of the streams instance is at or above its warning ratio on this node; once per episode. Subject `node <nodeId> storage streams` (#2258, #1574))
- `stream-segment-disk-pressure-relieved` (INFO — the recovery, same subject: the tier fell below the warning ratio)
- `stream-seal-stop-incomplete` (WARNING — a graceful stop did not seal everything the node's segment sealer held within 5 s; names each partition, its unsealed range and whether a WAL holds it. Raised once, while the node stops. Subject `node <nodeId> stream sealer` (know 73fd8d9759))
- `backup-stop-flush-failed` (WARNING — the final KV-backup flush of a graceful stop failed or overran its deadline, so changes inside the backup's debounce window are not in the backup; `subject` is `kv-backup`; the stop itself proceeds; closed by `backup-stop-flush-recovered`)
- `backup-stop-flush-recovered` (INFO — the recovery: a later flush of this node's backup succeeded after its stop-time flush had failed, in this or a later process; a marker file `<backup path>/kv-backup.stop-flush-failed` carries the open state across the restart, and is removed when this is raised; if that node never leads again the marker stays and no recovery is raised)
- `rollback-record-reconcile-exhausted` (CRITICAL — the leader could not bring an artifact's rollback record up to its SliceTarget: its guarded write was refused three times in a row because the target or the record kept changing. The record still names an older version until a later SliceTarget update or the next leader activation re-derives it; subject is the artifact base)
- `schema-migration-fence-held` (WARNING — a schema migration was fenced in the database for the 3rd consecutive time or more: another database session holds the migration fence. The attempt is not consumed; the schema stays PENDING and retries every 45 s at most. The message names the holder; subject is the datasource)
- `schema-migration-unfenced` (WARNING — a schema operation runs without a database fence: the datasource is configured as PostgreSQL but the server is CockroachDB, which has no tier-1 fence until FDB-2b; subject is the datasource)
- `schema-migration-fence-released` (INFO — the recovery, same subject: a later migration attempt on the datasource acquired the fence and completed; published only after a published `schema-migration-fence-held` for the datasource, once per such warning. It is tracked in the memory of the node that raised the warning, so a leadership change leaves the warning open. After a leader change the `schema-migration-fence-held` warning can stay open although the migration went on: check `aether schema status <datasource>`, where `COMPLETED` means the migration finished and the open warning needs no action)
- `schema-migration-fenced` (INFO — the recovery, same subject: a later schema operation on the datasource ran fenced after a published `schema-migration-unfenced`; published once per such warning, tracked in the raising node's memory. After a leader change the `schema-migration-unfenced` warning can stay open although later schema operations ran fenced: check `aether schema status <datasource>` and the current leader's log, where a schema operation on the datasource that logs no missing-fence warning ran fenced)
- `schema-migration-stalled` (WARNING — a schema record has been PENDING or MIGRATING with no live migration lock and no write or leader dispatch for longer than the orchestrator's longest retry backoff (45 s) plus two reconcile ticks (105 s with the default 30 s tick), so nothing re-dispatches it in this term (a failed migration-lock write abandons the attempt without a retry). The message names the status, the slices the record holds and the lever: `aether schema retry <datasource>` for PENDING; for MIGRATING the retry route refuses, and the message names the current leader and tells the operator to stop or restart that node's process at the host or container level (no CLI command: `aether nodes drain` and `aether nodes shutdown` both deliver a DRAIN on the leader's broadcast, which skips the leader): the next leader's rebuild resets the record to PENDING and re-runs it. That re-run is unfenced for a datasource reported `schema-migration-unfenced`, where a migration still running can run twice. Raised by the cluster FSM's leader, once per episode; subject is the datasource. A write that dispatches nothing and takes no lock (`POST /schema/migrate` on MIGRATING) does not close an open report)
- `schema-migration-progressed` (INFO — the recovery, same subject: the record has a live lock, was dispatched or reset by the leader, left PENDING or MIGRATING, or was removed. The open set is committed (`FsmWarningKey`), so a successor leader inherits the warning, does not raise it again and closes it when the condition ends; its own rebuild dispatches or resets the record, which closes an inherited report, and a record that is still stuck 105 s later is reported again as a new episode)
- `rollback-record-reconciled` (INFO — the recovery, same subject: the rollback record names its SliceTarget version again)
- `kv-dispatch-lagging` (WARNING — the node's KV store delivers its notifications more slowly than it commits them: the subject series, `kv.dispatch.lag.batches` or `kv.dispatch.queue.bytes`, rose over a whole 30 s sampling window without falling once. A sustained slope, not a threshold: a high but steady lag raises nothing. The undelivered queue is retained heap; the `aether.kv.dispatch.*` gauges show it)
- `kv-dispatch-caught-up` (INFO — its recovery, same subject: the series is back to zero, the queue drained)
- `kv-dispatch-slow-handler` (WARNING — one KV notification handler on the node has run longer than the slow-handler threshold (5 ms) and holds the store's notification delivery; subject is the notification type, e.g. `ValuePut SliceTargetKey`; the node log carries the dispatcher's stack. At most once per type per 10 minutes)
- `kv-dispatch-slow-handler-returned` (INFO — its recovery, same subject: that handler returned, delivery moves again)
- `kv-dispatch-read-ahead` (INFO — a KV notification handler read a key a later batch had already written, so it saw state ahead of its notification; the first per key type per process, subject the key type; `aether.kv.dispatch.readahead.reads` counts every one)
- `kv-dispatcher-failed` (CRITICAL — the node's KV notification dispatcher failed: the store is closed, waiting writes fail as outcome-unknown and the node stops; a production node halts with exit code 70. Subject is the store (the node id). No recovery code: restart the node; the node log carries the failure, the batch and a thread dump. Best-effort: the halt can overtake the publish)
- `dht-departure-sole-copy-at-risk` (CRITICAL — a draining node holds DHT keys whose only copy it may be, and no target has acknowledged them yet. Subject `<nodeId>@<drainStartMillis>`, one drain episode; `details` count and the first 16 keys are in the message, the full list in the node's WARN log. Raised once per drain. If the node halts with keys still unacknowledged the drain reports "completed with data at risk" and the event stays open (no operator closer yet): restore or re-put the named keys from their source of truth. Count 0 means the inventory was not enumerated before the drain deadline: the at-risk set is unknown. A push that a core absence cuts while it runs (#3374) may halt the node without raising this. A drain that a core absence ends while it still waits for a community movement completion does not report "completed with data at risk"; what the push had raised itself stays (#3374))
- `dht-departure-sole-copy-delivered` (INFO — recovery of `dht-departure-sole-copy-at-risk`, same subject: every sole-copy key was acknowledged, before the draining node halted, by a node that is not leaving and that then answered a probe)
- `dht-departure-hold-ended` (INFO — the other recovery of `dht-departure-sole-copy-at-risk`, same subject: a held drain ended without every sole-copy key acknowledged, because an operator accepted the loss or because the node was declared dead while held. The message names the keys owed as of the last report and their digest; they may be lost: restore them from their source of truth. Raised by the leader, which opens the at-risk warning on its own event layer first when it has not seen it, so the log may show that warning twice for one episode. Not raised yet: the drain hold that raises it is later work of #3345)
- `dht-departure-loss-accepted` (INFO — standalone, closes nothing: an operator accepted the loss of a held drain's unacknowledged DHT keys. Subject is the drain episode; the event carries the key count, the digest the operator confirmed, a sample of the keys and the time of the report they were read from. The at-risk warning stays open until `dht-departure-hold-ended`. Not raised yet: the drain hold that raises it is later work of #3345)
- `backup-restore-orphan-cursor-dropped` (INFO — standalone, closes nothing: a whole-cluster restore withheld a stream cursor whose consumer group the backup does not hold, because no group can admit it; the restore completes and that consumer position is lost. One event per cursor; subject `kv-backup`, the message names the cursor key)
- `stream-catalog-entry-refused` (WARNING — a committed stream configuration gets no stream catalog entry: its name is no stream address (a bare alias must be a resource name, `[a-z][a-z0-9-]{0,63}`), it carries no incarnation, its partition count or a factor is not positive, another configuration of the same address has the entry, or a newer version wrote the stored definition. Raised by the leader, once per leadership and reason; subject is the stored configuration name, the message names the reason)
- `stream-catalog-entry-accepted` (INFO — the recovery of `stream-catalog-entry-refused`, same subject: nothing refuses the configuration any more, because it was changed or is gone. Raised by the leader that raised the warning, in the same leadership: a cause that ends during a leader change gets no recovery event)
- `stream-settings-change-refused` (WARNING — the committed configuration of a stream lowers its replication or confirmation factor, or changes a setting that is fixed for the life of a stream; the stream catalog keeps the earlier settings. Raised by the leader, once per leadership while the difference lasts; subject is the stored configuration name)
- `stream-settings-change-settled` (INFO — the recovery of `stream-settings-change-refused`, same subject: the committed configuration asks for no refused change any more, or is gone. Raised by the leader that raised the warning, in the same leadership: a cause that ends during a leader change gets no recovery event)
- `stream-definition-retired` (INFO — standalone, closes nothing: the leader retired the catalog entry of a stream whose committed configuration is gone; a stream created again under the name is a new stream. Not raised when the retirement was committed but its answer was lost, for example to an apply timeout, or when the stream was created again before the leader had seen it gone. The ended definition row is kept and nothing removes it yet, so every delete leaves one row in the cluster store and its backups. Subject is the stream address)
- `stream-catalog-write-stalled` (WARNING — the leader's writes to the stream catalog do not go through: it retries without an attempt limit, after 500 ms doubling to 30 s, and warns once when the wait has reached 30 s. Until a write goes through the catalog can lag behind stream creates, deletes and changes. A pass that finds the stream rows changed under it repeats at once and restarts the wait, so writes that fail while those rows keep changing raise no warning. Subject is the leader node)
- `stream-catalog-write-resumed` (INFO — the recovery of `stream-catalog-write-stalled`, same subject: the catalog is up to date again. Raised by the leader that raised the warning, in the same leadership: a stall that ends during a leader change gets no recovery event)

Best-effort like every per-node event: during a partition or bootstrap the publish can be dropped, and the log line is then the only record.

Storage recoveries follow their warnings in order: a storage condition is offered to the event feed exactly once (when raised, or when the feed binds if it was raised before), and its recovery only after that. A condition raised and recovered before the feed binds is logged both times and published neither. Warning codes with no recovery (`storage-disk-tier-unavailable`, `storage-memory-tier-clamped`, `storage-snapshot-fell-back`, `storage-wal-tail-cut`, `storage-volume-guard-inactive`, `storage-wal-fail-stopped` for the instance subject, `storage-stream-disk-cap-over-space`, `storage-stream-disk-space-unreadable`, `storage-integrity-failed`) stay open for the life of the node and are never raised twice.

`DEPLOYMENT_FAILED` is emitted **once per (artifact, node) pair** whose deployment attempt failed — `ClusterEventAggregator.handleDeploymentFailed` fires on each node-artifact KV transition to `FAILED`, so a blueprint spread across N nodes that fails deterministically on all of them produces N separate events, each with its own `nodeId` in `details.nodeId` and the failure text in `details.reason`. Because `cluster-events` is a single replicated stream, all N events are visible from `GET /api/v1/events` on **any** node, not only the one that failed.

This matters because most deploy-facing surfaces don't show it immediately: `POST /api/v1/blueprints` only reports `"status": "applied"` on **acceptance**, before deployment is attempted, and is never updated with the outcome. Under the default `ALL_OR_NOTHING` mode (see [02-deployment.md](../architecture/02-deployment.md#deployment-atomicity)), a deterministic slice-load failure rolls back the entire blueprint and removes the blueprint's key from the KV store outright (`ClusterDeploymentState.unloadBlueprintSlices`) — so `GET /api/v1/slices/status` shows nothing for the artifact, but the terminal `FAILED`/`ROLLED_BACK` outcome recorded at the same time survives that removal (#759 Phase 2 — see `SliceRoutes.handleGetBlueprintStatus`): `GET /api/v1/blueprints/status/{id}` answers `200` with `overallStatus` `FAILED` or `ROLLED_BACK`, `cause`, and `failingSlices`, not `404`. `404 BLUEPRINT_NOT_FOUND` now means only that neither a terminal outcome nor a live KV entry exists for that id. **`GET /api/v1/events` remains the per-node timeline of why a blueprint failed** — its `since` query parameter selects by event time, not by artifact, so "filtering for `DEPLOYMENT_FAILED`" means fetching the feed and matching `details.artifact` yourself; the aggregator retains at most 10,000 events cluster-wide (`ClusterEventAggregator.MAX_RETAINED_EVENTS`), not per-artifact, so an individual event can roll off under high event volume before an operator looks — the durable outcome summary at `statusUrl` does not expire the same way. See the [Failure Almanac](failure-almanac.md#per-node-deployment-failure-under-all_or_nothing-rollback) for the worked example and operator playbook.

**Severity Levels:** `INFO`, `WARNING`, `CRITICAL`

---

### GET /api/v1/certificates

Return the node's certificate status and runtime TLS posture. Used by operators
and the CLI (`aether certs status`) to verify TLS is active and to inspect the
active certificate's expiry and most recent renewal.

**Response:**
```json
{
  "tlsEnabled": true,
  "expiresAt": "2026-06-20T12:00:00Z",
  "secondsUntilExpiry": 2591999,
  "lastRenewalAt": "2026-05-21T12:00:00Z",
  "renewalStatus": "HEALTHY"
}
```

**Fields:**
- `tlsEnabled` -- `true` when the app-HTTP server is bound with TLS at this node
  (i.e. `[cluster] tls = true` was honoured at startup and a `CertificateProvider`
  resolved). This is the authoritative active-TLS signal — integration tooling
  should assert on this field rather than inferring from `renewalStatus`.
- `expiresAt` -- ISO-8601 `notAfter` of the currently-served certificate, or
  `"N/A"` when no renewal scheduler is wired.
- `secondsUntilExpiry` -- Seconds remaining until `expiresAt`. `0` when not
  configured.
- `lastRenewalAt` -- ISO-8601 timestamp of the most recent successful renewal,
  or `"N/A"` when no renewal scheduler is wired.
- `renewalStatus` -- `RenewalStatus` enum from `CertificateRenewalScheduler`:
  `INITIALIZING`, `HEALTHY`, `RENEWING`, `FAILED`, `STOPPED`, or
  `NOT_CONFIGURED` (placeholder when no scheduler is wired).

When `tlsEnabled` is `false`, the remaining fields are set to placeholders
(`"N/A"` / `0` / `"NOT_CONFIGURED"`) — operators consuming this endpoint should
gate on `tlsEnabled` before reading the cert metadata.

### POST /api/v1/certificates/configure-short-validity

**Dev-mode only.** Reconfigures the `CertificateRenewalScheduler` so the active certificate appears to expire in `validitySeconds` from now, causing the renewal timer to reschedule at the recomputed 40%-of-remaining mark (24s for `validitySeconds=60`). Used by `Strengthen-cert-rotation-trigger` integration tests (see `aether/docs/.internal/production-readiness-followup-2026-05-21.md` P-NEW-I) to observe automatic cert rotation in seconds rather than waiting hours.

Gated by the `AETHER_INSECURE_DEV_MODE=true` environment variable on the node. When the gate is closed the endpoint returns a failure response and the scheduler is untouched. Precondition: a node with operator-provided TLS certificates refuses to start in dev-mode, so this route is never reachable on a node configured with real TLS.

**RBAC:** OPERATOR · **Routing:** LOCAL (operates on the node receiving the request)

**Request:**
```json
{
  "validitySeconds": 60
}
```

`validitySeconds` must be in the range `1..86400` (24h ceiling — defensive against absurd inputs). The endpoint fails with a validation error outside that range.

**Response:**
```json
{
  "status": "short_validity_configured",
  "validitySeconds": 60,
  "newExpiresAt": "2026-05-21T12:01:00Z",
  "secondsUntilExpiry": 60
}
```

The endpoint also fails when no `CertificateRenewalScheduler` is configured (TLS disabled at startup).

---

## Slice Management

> **Blueprint-only deployment model:** Slices are deployed and undeployed exclusively through blueprints.
> Individual deploy/undeploy endpoints have been removed to enforce dependency validation.
> Use `POST /api/v1/blueprints` to deploy slices and `DELETE /api/v1/blueprints/{id}` to undeploy them.

### GET /api/v1/slices

Returns cluster-wide slice data including per-node instances, target counts, and version information.

**Query parameters:**

| Name | Type | Required | Description |
|------|------|----------|-------------|
| `state` | string | no | Case-insensitive slice instance state (e.g. `ACTIVE`, `LOADED`), or a `+`-separated union of states (e.g. `LOADED+ACTIVE`). When present, the response filters `instances[]` per slice to only those whose `state` is a member of the set (uppercase normalisation + split-on-`+` server-side). Slices with no matching instances are dropped from the response. Omit for unfiltered output. An empty filter (`+` alone) matches no instance. |

**Examples:**
- `GET /api/v1/slices?state=ACTIVE` — only slices that have at least one `ACTIVE` instance; each slice's `instances[]` restricted to `ACTIVE` entries.
- `GET /api/v1/slices?state=LOADED+ACTIVE` — only slices that have at least one `LOADED` or `ACTIVE` instance; each slice's `instances[]` restricted to those two states.

**Response:**
```json
{
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "targetInstances": 3,
      "minInstances": 1,
      "version": "1.0.0",
      "instances": [
        {"nodeId": "node-1", "state": "ACTIVE", "failureReason": ""},
        {"nodeId": "node-2", "state": "ACTIVE", "failureReason": ""},
        {"nodeId": "node-3", "state": "ACTIVE", "failureReason": ""}
      ]
    }
  ]
}
```

### GET /api/v1/nodes/slices

Returns a flat list of slice artifact identifiers loaded on the connected node (the previous behavior of `GET /api/v1/slices`).

**Response:**
```json
{
  "slices": [
    "org.example:my-slice:1.0.0",
    "org.example:other-slice:2.0.0"
  ]
}
```

### GET /api/v1/slices/status

Get detailed slice status including per-node state and health.

**Response:**
```json
{
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "state": "ACTIVE",
      "instances": [
        {"nodeId": "node-1", "state": "ACTIVE", "health": "HEALTHY"},
        {"nodeId": "node-2", "state": "ACTIVE", "health": "HEALTHY"}
      ]
    }
  ]
}
```

### GET /api/v1/slices/config/{id}

Return the effective configuration view for a loaded slice with per-key attribution of which layer of the slice-composite (`slice.toml ⊕ KV-overlay ⊕ node.toml`) produced the resolved value.

`id` is the slice's full artifact coordinates (`group:artifact:version`).

Each entry's `source` is one of:
- `"slice.toml"` — value comes from the slice's intrinsic `META-INF/resources.toml`
- `"KV"` — value comes from the operator-supplied KV overlay (via `POST /api/v1/config`)
- `"node.toml"` — value comes from the node's static `node.toml` file

Entries are sorted alphabetically by `key`. Returns a failure when the slice is not loaded or the node has per-slice config disabled.

**Response:**
```json
{
  "sliceId": "org.example:my-slice:1.0.0",
  "entries": [
    {"key": "topic.orders", "value": "orders.v1", "source": "slice.toml"},
    {"key": "schedule.interval", "value": "30s", "source": "KV"},
    {"key": "datasource.url", "value": "jdbc:postgresql://...", "source": "node.toml"}
  ]
}
```

### GET /api/v1/nodes/routes

List HTTP routes registered on the connected node.

**Response:**
```json
{
  "routes": [
    {
      "method": "GET",
      "path": "/orders",
      "nodes": ["node-1", "node-2"],
      "security": "none"
    }
  ]
}
```

### GET /api/v1/nodes/routes/{id}

Per-node variant of `/api/v1/nodes/routes`. The request lands on any node and is forwarded to the
node identified by `{id}` (via the standard `nodeIdParam(0)` forwarding pattern shared with
`/api/v1/nodes/status/{id}`, `/api/v1/nodes/endpoint/{id}`, etc.). Response shape matches `GET
/api/v1/nodes/routes`.

### GET /api/v1/routes

List HTTP routes across the cluster.

**Response:**
```json
{
  "routes": [
    {
      "method": "GET",
      "path": "/orders",
      "nodes": ["node-1", "node-2"],
      "security": "none"
    }
  ]
}
```

### GET /api/v1/versions

List the versioned slices deployed on this node and their API version registries (#198 §11.3).
Route target is `LOCAL` — the response reflects the versioned slices the queried node hosts, read
from its in-memory route publisher. A node hosting no versioned slice returns `{"slices":[]}`.

Per slice the response carries the version-agnostic `apiPrefix`, the header-mode detection knobs
(`requireVersionHeader`, and `defaultVersion` — the version served when the version header is
absent; omitted when no version declares `defaultIfMissing`), and per-version lifecycle metadata:
`version`, `deprecated`, `sunset` (RFC 3339 date; omitted when none), and `defaultIfMissing` (`true`
for the version equal to `defaultVersion`).

These are the same lifecycle facts surfaced as response headers on a served request — see the
`Deprecation`, `Sunset`, and `Link: …; rel="successor-version"` headers (#198 §8.2).

**Response:**
```json
{
  "slices": [
    {
      "slice": "org.example:orders:1.0.0",
      "apiPrefix": "/api/orders",
      "requireVersionHeader": false,
      "defaultVersion": 2,
      "versions": [
        { "version": 1, "deprecated": true, "sunset": "2026-12-31", "defaultIfMissing": false },
        { "version": 2, "deprecated": false, "defaultIfMissing": true }
      ]
    }
  ]
}
```

### POST /api/v1/scale

Scale a blueprint-deployed slice to a new instance count. The slice must be part of an active blueprint.

**Request:**
```json
{
  "artifact": "org.example:my-slice:1.0.0",
  "instances": 5,
  "placement": "WORKER_PREFERRED"
}
```

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `artifact` | string | Yes | Full artifact coordinates (group:artifact:version) |
| `instances` | integer | Yes | Target number of instances. At least 3 (#1495: the floor holds at runtime, not only when a blueprint is declared), and at least the slice's `minAvailable`; fewer answers `400` |
| `placement` | string | No | Placement strategy: `CORE_ONLY` (default), `WORKER_PREFERRED`, `WORKER_ONLY`. When omitted, preserves the existing placement. |

**Response:**
```json
{
  "status": "scaled",
  "artifact": "org.example:my-slice:1.0.0",
  "instances": 5
}
```

**Error (slice not in any blueprint):**
```json
{
  "error": "Slice is not part of any active blueprint. Deploy via blueprint."
}
```

**Error `409` (slice not deployed):** a scale changes the count of a deployed slice and never deploys one. A registered blueprint
(`POST /api/v1/blueprints/publish`) deploys nothing until it is deployed with `POST /api/v1/blueprints/deploy`.
```json
{
  "status": 409,
  "detail": "Slice org.example:my-slice is not deployed, so it has no target; nothing was written. Deploy the blueprint that declares the slice, then retry."
}
```

**Error `400` (below the instance floor, checked before anything else):**
```json
{
  "status": 400,
  "detail": "Requested 2 instances; a slice must run at least 3 instances"
}
```

**Error `400` (below the slice's `minAvailable`):** `Requested 3 instances but the slice's minAvailable is 4`.

---

## Blueprint Management

### POST /api/v1/blueprints

Publish (apply) a blueprint definition. The request body is the raw blueprint **TOML** document
(`BlueprintParser.parse` hands it to `TomlParser`); a JSON body is rejected with
`500 TOML parse error`. The blueprint `id` must be a full artifact coordinate
(`group:artifact:version`) — a bare name is rejected with `500 Invalid blueprint ID format`.

**Request:** Raw blueprint content as request body (string).

**Response:**
```json
{
  "status": "applied",
  "blueprint": "my-blueprint",
  "targetInstances": 3,
  "activeInstances": 0,
  "failedInstances": 0,
  "statusUrl": "/api/v1/blueprints/status/my-blueprint"
}
```

`rejectedStreamBindings` (#1336) appears only when the publish accepted the blueprint WITHOUT binding one
or more `[streams.*]` declarations — it is **omitted when empty**, so read it as absent-or-list. Shape and
rules: see [`POST /api/v1/blueprints/deploy`](#post-apiv1blueprintsdeploy). `warnings` (#1564) follows
the same absent-or-list rule; see the same section.

> **`"applied"` means accepted, not deployed.** This response is written before allocation runs, and it is never updated with the outcome. `targetInstances`/`activeInstances`/`failedInstances` are a live snapshot of the deployment map taken at response time — typically all-zero for a fresh publish, since nothing has had time to activate yet. `statusUrl` points directly at [`GET /api/v1/blueprints/status/{id}`](#get-apiv1blueprintsstatusid); poll it for progress. If a blueprint stays `PENDING` past its expected time, fetch [`GET /api/v1/events`](#get-apiv1events) and match `details.artifact` yourself for `DEPLOYMENT_FAILED` to see the per-node failure reason (`details.reason`) and when it happened — under the default `ALL_OR_NOTHING` mode a failure rolls the whole deployment back (see [What a rollback restores](#what-a-rollback-restores)); when there is nothing to restore, the blueprint is removed from the KV store. In both cases `statusUrl` answers with the durable terminal outcome (`cause`, `failingSlices`) rather than `404` (#759 Phase 2); the event feed is still the timeline of what happened on which node, not a replacement for that summary.

**Known limit:** Wait until a publish has finished deploying, or has been rolled back, before you start a rolling update of the same application. Otherwise a slice both contain can go to the rolling update while the publish is rolled back, or can end up stopped; complete or roll back the rolling update, then publish again to repair it.

**Known limit:** A slice target that was still being written when its publish was refused can be missing after a leader change. Publish the wanted version again.

**Known limit:** After a publish that moves a slice to another version and is then refused by the cluster, a rolling update of that slice and its rollback do not declare the running version's route again (the running instances still answer it). Wait until one publish has finished deploying, or has been rolled back, before you publish the next; publish the wanted version again to declare the route.

### GET /api/v1/blueprints

List all published blueprints.

**Response:**
```json
{
  "blueprints": [
    {"id": "my-blueprint", "sliceCount": 3},
    {"id": "other-blueprint", "sliceCount": 2}
  ]
}
```

### GET /api/v1/blueprints/{id}

Get blueprint details including slices and dependencies.

**Response:**
```json
{
  "id": "my-blueprint",
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "instances": 3,
      "isDependency": false,
      "dependencies": ["org.example:shared-lib:1.0.0"]
    }
  ],
  "dependencies": ["org.example:shared-lib:1.0.0"]
}
```

### GET /api/v1/blueprints/status/{id}

Get deployment status of a blueprint and each of its slices. `{id}` is the
blueprint id, which is artifact-shaped (`group:artifact:version`), so its
colons are percent-encoded in the path segment.

This is the surface `aether blueprints deploy --wait` polls. `activeInstances`
is counted from the same replicated deployment map that backs
`GET /api/v1/slices/status`, so the two endpoints cannot disagree about whether a
deployment finished.

**Response — deployed (happy path):**
```json
{
  "id": "my-blueprint",
  "overallStatus": "DEPLOYED",
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "targetInstances": 3,
      "activeInstances": 3,
      "failedInstances": 0,
      "status": "DEPLOYED"
    }
  ],
  "cause": "",
  "failingSlices": [],
  "timestampMs": 0,
  "openAttempt": null
}
```

`openAttempt` is the attempt id of the open deployment of exactly this blueprint id, and `null` when this id has none. A deployment is open from the accepted publish until it succeeds, fails or is rolled back. Pass the value to [`POST /api/v1/blueprints/abort/{id}`](#post-apiv1blueprintsabortid). While another version of the application is open, this field is `null` here: the refusal of a publish names the open version and its attempt. [mechanism: the status route reads the application's open-deployment record and returns its attempt when the record names this id]

`cause`, `failingSlices`, and `timestampMs` are present on every response, not only a failing one
`[mechanism: BlueprintStatusResponse is a record — Java records serialize every component, so
these three fields can never be omitted; the happy-path construction site supplies the degenerate
defaults shown above rather than leaving them out]`. Treat a present-but-empty `cause`/
`failingSlices` and a `timestampMs` of `0` as "no terminal failure recorded," not as missing data.

**Response — terminal failure (blueprint removed from the KV store):**
```json
{
  "id": "org.example:my-app:1.0.0",
  "overallStatus": "FAILED",
  "slices": [],
  "cause": "instance allocation failed: insufficient capacity for org.example:my-slice:1.0.0",
  "failingSlices": ["org.example:my-slice:1.0.0"],
  "timestampMs": 1735689600000
}
```

Once a blueprint's key leaves the KV store entirely — a rollback that does not bring this same id back (an `ALL_OR_NOTHING` failure, a publish the cluster refused after accepting it, or an operator abort) — the deployment
map has nothing left to report per-slice, so `slices` is empty. This is the durable terminal outcome
instead: `overallStatus` is `FAILED` or `ROLLED_BACK`, `cause` is the human-readable failure reason,
`failingSlices` lists the full artifact coordinates (`group:artifact:version`, never a bare slice id)
of every slice that failed, and `timestampMs` is the epoch-millis time the outcome was recorded. Before
this outcome key existed, the same request answered `404` with no way to learn what happened
`[mechanism: exercised by `BlueprintDeployStatusTest` and `BlueprintStatusAggregationTest`
against the real route handler; no live multi-node failure-injection run — #759]`.

**Response — terminal failure, blueprint still live (`BEST_EFFORT`, or a restored blueprint with a
lingering outcome):**
```json
{
  "id": "org.example:my-app:1.0.0",
  "overallStatus": "PARTIAL",
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "targetInstances": 2,
      "activeInstances": 1,
      "failedInstances": 1,
      "status": "FAILED"
    },
    {
      "artifact": "org.example:other-slice:1.0.0",
      "targetInstances": 3,
      "activeInstances": 3,
      "failedInstances": 0,
      "status": "DEPLOYED"
    }
  ],
  "cause": "instance allocation failed: insufficient capacity for org.example:my-slice:1.0.0",
  "failingSlices": ["org.example:my-slice:1.0.0"],
  "timestampMs": 1735689600000
}
```
`BEST_EFFORT` records a terminal outcome for the failed slice without removing the blueprint's KV
entry, so siblings keep serving; a restored blueprint can likewise stay fully healthy while an outcome
from the original failed deploy lingers, because nothing later clears a terminal record for a
blueprint id that stays live. Either way `slices` is NOT empty here — it carries the same live
per-slice detail as the happy path, alongside the outcome's `cause`/`failingSlices`/`timestampMs`.
`overallStatus` is always `PARTIAL` in this shape, even on the rare case where every instance is
currently `ACTIVE`, so a caller always knows to check `cause` rather than assume a bare `DEPLOYED`
`[mechanism: `SliceRoutes.resolveTerminalOutcomeStatus` consults the live blueprint before choosing
between this shape and the empty-`slices` shape above; pinned by `BlueprintStatusAggregationTest`
(`statusRoute_blueprintLiveAndHealthyWithLingeringRolledBackOutcome_reportsPartialWithLiveSliceCounts`,
`statusRoute_blueprintLiveWithTerminalFailure_bestEffort_reportsPartialWithSliceCounts`) — unit-level,
no live multi-node failure-injection run — #759]`. Recovery: a `BEST_EFFORT` `PARTIAL` clears by
publishing the blueprint again; a lingering restore-time outcome clears the next time that blueprint id
is published again or deleted. A `BEST_EFFORT` deployment ends as `FAILED` as soon as one of its slices is judged
permanently failed: `openAttempt` is then `null`, the healthy slices keep running, the blueprint can be published again
at once, and an abort is refused with 409 because nothing is open. While a failed slice is still being retried the
deployment stays open and a publish is refused with 409; [abort the deployment](#post-apiv1blueprintsabortid) to roll
back all of it, healthy slices included.

Only an outcome that closes the LIVE blueprint's own publish attempt is reported in this shape. Every
publish names its attempt, and every terminal outcome names the attempt it closes. A terminal left
behind by an earlier publish of the same id is therefore not reported against the republished
blueprint, and the response falls back to the live shape. This can happen when that terminal won the
race against the republish's own start record. `[mechanism: `BlueprintService.attributedOutcome`,
pinned by `BlueprintServiceTest$RedeployAfterPriorFailureTests.statusRoute_aTerminalForAnEarlierAttempt_isNotReportedAgainstTheLiveBlueprint`
— unit-level, no live multi-node run — #972]`.

Per-slice status values: `PENDING`, `DEPLOYING`, `DEPLOYED`, `SCALING_DOWN`, `FAILED`. Overall: `DEPLOYED`, `PENDING`, `IN_PROGRESS`, `PARTIAL`, `FAILED`, `ROLLED_BACK`.

`failedInstances` counts `SliceState.FAILED` entries still present in the deployment map for that
slice's artifact (e.g. a `BEST_EFFORT` deploy, or a query landing before `ALL_OR_NOTHING` rollback
cleanup removes the entry). Whenever it is non-zero the slice's `status` is `FAILED` regardless of
`activeInstances`. `overallStatus` is `FAILED` only when **every** slice is `FAILED` (or the
blueprint itself is gone entirely with a terminal `FAILED` outcome — see above); a mix of `FAILED`
and non-`FAILED` slices reports `PARTIAL` instead — under `ALL_OR_NOTHING` that mix is transient
(rollback moves it on to `ROLLED_BACK`), under `BEST_EFFORT` it can be the durable state siblings
keep serving through. Recovery is the same as for the `PARTIAL` shape above. `[mechanism: `SliceRoutes.computeOverallStatus`; pinned through the real route by
`BlueprintStatusAggregationTest#statusRoute_reportsPartial_whenOneSliceFailedAndSiblingFullyDeployed`
(mix → `PARTIAL`) and `#statusRoute_reportsFailed_whenEverySliceHasFailed` (every slice failed →
`FAILED`) — #759 review round 4]`.

### DELETE /api/v1/blueprints/{id}

Delete a published blueprint. Refused with **409 Conflict** while any version of the blueprint is being rolled out, because the rollout
and its rollback run from these versions: complete the rollout or roll it back, then retry. Refused with **503** while no core
leader is committed. A refused delete deletes nothing.

**Response:**
```json
{
  "status": "deleted",
  "id": "my-blueprint"
}
```

### POST /api/v1/blueprints/abort/{id}

End the open deployment of a blueprint and roll it back. `{id}` is the blueprint id (`group:artifact:version`, percent-encoded). The request
names the attempt to end, so it cannot end a later deployment than the one you looked at. Read the attempt from `openAttempt` in
[blueprint status](#get-apiv1blueprintsstatusid), or from the 409 that refused a publish. The rollback is the one a failed deployment gets, and
it applies under both `ALL_OR_NOTHING` and `BEST_EFFORT`. CLI: `aether blueprints abort <blueprintId> --attempt <id>`.

**Role:** OPERATOR or ADMIN. [mechanism: the route is in the operator permission table]

**Request:**
```json
{
  "attempt": "<attempt id>"
}
```

**Response (200, rolled back):**
```json
{
  "status": "aborted",
  "id": "org.example:my-app:2.0.0",
  "attempt": "<attempt id>",
  "restored": "org.example:my-app:1.0.0",
  "waitingOn": null
}
```

**Response (202, abort recorded, rollback not finished):**
```json
{
  "status": "abort_pending",
  "id": "org.example:my-app:2.0.0",
  "attempt": "<attempt id>",
  "restored": null,
  "waitingOn": "the rolling updates of org.example:my-slice to end"
}
```

| Status | `status` / error | Meaning | What to do |
|--------|------------------|---------|------------|
| 200 | `aborted` | The rollback is committed. `restored` is the blueprint that came back; `null` when there was none to bring back, and then the aborted blueprint is removed | Check [blueprint status](#get-apiv1blueprintsstatusid) |
| 200 | `already_aborted` | This attempt was already aborted and rolled back; nothing changed | Nothing |
| 202 | `abort_pending` | The abort is recorded and the rollback is not committed yet. `waitingOn` names what it waits for: rolling updates of the named slices to end (answered at once), or the leader to commit the rollback (answered after 5 s) | End the named rolling updates with `aether deploy complete <deploymentId>` or `aether deploy rollback <deploymentId>`. Repeat the request until it answers 200; repeating is safe |
| 400 | invalid request | `attempt` is missing or blank, or `{id}` is not a blueprint id | Correct the request |
| 403 | forbidden | The caller's role is below OPERATOR | Use an OPERATOR or ADMIN key |
| 404 | `Blueprint not found` | No blueprint and no recorded outcome under this id | Check the id |
| 409 | conflict | The attempt is not the open deployment. Nothing changed; the `detail` names the open blueprint, its attempt and the command that ends it | Run that command, if that deployment is the one to end |
| 409 | conflict | No deployment of this blueprint is open. Nothing changed; the `detail` says how the attempt ended, or that it has no known outcome | Nothing to abort |
| 409 | conflict | Concurrent changes outlasted the retries; nothing was recorded | Repeat the request |
| 503 | `NoCommittedLeader` | No core leader is committed; nothing was recorded | Retry shortly |
| 500 | server error | Any other failure. It does not prove that nothing changed: the write may still commit | Read blueprint status before you repeat the request |

An accepted abort (200 `aborted` or 202) writes a `BLUEPRINT_ABORTED` audit record and raises a `BlueprintAborted` operational event. The
rolled-back deployment's outcome has the cause `aborted by operator` and no failing slices.

[mechanism: the abort is one leader transaction that marks the open-deployment record of that attempt; the leader rolls a marked deployment back.
Exercised at service and engine level with consensus and nodes faked, and at the route against a fake service; no multi-node run]

#### What a rollback restores

A rollback runs when a deployment fails under `ALL_OR_NOTHING` (the apply deadline included), when the cluster refuses a publish after accepting
it, and on operator abort. It commits the following in one transaction:

- **The blueprint.** The publish records one previous version: the one named by the targets of the slices it declares (the one published last, if
  they name several), and that version comes back. When those targets name none, the same id comes back if it was registered only or still ran;
  otherwise the blueprint is removed.
- **Slice targets.** The publish records, for every slice declared by the published version or by the recorded previous one, what its target named
  at that moment. Each of those slices goes back to that version and owner, with the instance limits that owner declares for it (the recorded
  limits where it does not declare that version). A slice that had no target then, or whose owner is gone, loses its target. A slice that another application has taken since stays with it.
- **Instance count and placement** are not restored. A count that the failed version's limits narrowed stays narrowed until load or
  `aether scale` raises it; the old limits apply at once.
- **Failure marks** of the slices given back are removed.
- **Database migrations are not undone.** Schema changes already applied stay (not covered by a test); use
  `aether schema undo <datasource> -v <version>` if the restored version needs it.

While a slice of the failed blueprint is in a rolling update, the rollback waits for that update to end.

[mechanism: one leader transaction over the targets recorded at publish time, with the records it read as witnesses; no multi-node run]

#### Known limits of deployment and rollback

| Limit | What to do |
|-------|------------|
| A publish records one previous version. A slice that the new version no longer declares keeps running, and internal calls go only to the exact version the caller names | Keep such a slice in the new version if callers have to move with it |
| If 2.0.0 replaced only some slices of 1.0.0, and 1.0.0 is then published again and fails, 2.0.0 comes back and the slices that only 1.0.0 declares are removed | Publish a working version that declares those slices |
| A rollback goes back to what the slice targets named when the failed version was published: a predecessor deleted while the deployment was open comes back | Delete it again after the rollback |
| Under `BEST_EFFORT` a version that failed can stay recorded, and a later rollback can restore it | Publish a version that works |
| A backup taken while a deployment is open can restore it half-way (#4626) | Take backups when no deployment is open. After restoring such a backup, abort what status shows as open, then publish the wanted version again (design intent, unverified) |
| A slice target that was still being written when its publish was refused can be missing after a leader change | Publish the wanted version again |
| A new leader that takes over while a refused publish is stored has no earlier content to keep: slices that only the earlier content declares may stay unclaimed until the rollback commits (not covered by a test) | Wait for the rollback to commit; if a slice is still missing, publish the wanted version again |
| While a rollback is in flight, a lost instance is not replaced, and a slice that fails is unloaded and reported but not marked as failed | Wait for the rollback to commit; the instance is replaced then. If it does not commit, check that a core leader is committed and that no rolling update is holding it |
| After a rollback to the same id, the stored blueprint and the route row carry the refused attempt id, so blueprint status reports `PARTIAL` with that attempt's cause even when every instance is `ACTIVE` | Nothing is stuck; the next publish of that id replaces both |
| The stored deployment record has a new field | Recreate a cluster that was created before this change |

### POST /api/v1/blueprints/deploy

Deploy a blueprint from an artifact in the cluster's artifact repository.

**Request Body:**
```json
{
  "artifact": "org.example:my-app:1.0.0"
}
```

`force` (boolean, optional, absent means `false`) accepts a publish that would re-apply schema versions an
operator undid or baselined; see [Republish over an undo or baseline](#republish-over-an-undo-or-baseline-409-conflict).

**Response:**
```json
{
  "status": "pending",
  "blueprint": "org.example:my-app:1.0.0",
  "targetInstances": 5,
  "activeInstances": 0,
  "failedInstances": 0,
  "statusUrl": "/api/v1/blueprints/status/org.example%3Amy-app%3A1.0.0",
  "rejectedStreamBindings": [
    {
      "field": "[streams.audit-events]",
      "rule": "version-and-source-mutually-exclusive",
      "message": "Stream resource 'audit-events' must not set both 'source' and 'version'"
    }
  ],
  "warnings": [
    {
      "field": "[streams.orders]",
      "rule": "replication-factor-below-three",
      "message": "stream 'orders' (replication_factor=2, confirmation_factor=2): replication_factor is below 3"
    }
  ]
}
```

**Known limit:** Wait until a publish has finished deploying, or has been rolled back, before you start a rolling update of the same application. Otherwise a slice both contain can go to the rolling update while the publish is rolled back, or can end up stopped; complete or roll back the rolling update, then publish again to repair it.

#1564 — **`warnings` lists every deploy-time warning**, each by its TOML `field`, the `rule` (the warning's
code) and the `message`; like `rejectedStreamBindings` it is omitted when empty. A warning never blocks
the publish. Besides the stream validator's own warnings it carries the replication-policy warnings of every
stream, durable topic and durable entity declaration (`guarantees.md` §4a):
`replication-factor-below-three` (an explicitly declared `replication_factor` below 3 — LOUD: under
terminal removal it loses the partition when that many nodes die), `confirmation-equals-replication-factor`
(losing any one replica refuses writes) and `confirmation-factor-owner-only` (`confirmation_factor = 1`: the
owner's death loses records it acknowledged but had not replicated). Each is also logged at WARN on the
node that handled the publish. The cluster event for the LOUD warnings is not emitted yet (it is wired by
#1617). The same key is returned by [`POST /api/v1/blueprints`](#post-apiv1blueprints) and
`POST /api/v1/blueprints/publish`.

#1336 — **`rejectedStreamBindings` lists every `[streams.*]` declaration the publish accepted the
blueprint WITHOUT binding**, each by its TOML `field` (the section the parser refused, `[streams.<alias>]`),
the `rule` it failed and the diagnostic. **Omitted when every declaration bound** — the key is absent, not
`[]`. The other declarations are bound as usual; a slice that uses a
rejected alias fails to load naming that alias (`UnboundStreamAlias`), and this list is where the
operator learns why, at the point where it is actionable. The same shape is returned by
[`POST /api/v1/blueprints`](#post-apiv1blueprints) and `POST /api/v1/blueprints/publish`. Rules
whose violation leaves nothing to bind refuse the publish outright with **`422`**; the error body is the
usual problem document, whose `detail` is the text `Stream resource validation failed (N errors):` followed
by one `[rule] field — message` line per failure (not the structured triples above): a `resources.toml` that does not parse
(`resources-toml-parse`), a blueprint whose own namespace cannot be derived
(`blueprint-namespace-invalid`, `namespace-reserved`) while it declares at least one stream, an
`External` source naming a runtime-provisioned stream kind (`source-reserved-kind`, #1282 — refused here
exactly as the management API refuses it on every mint path), and #576's inert keys (`inert-stream-config-key`,
`inert-consumer-config-key`; #3269, owner ruling 2026-11-14, amending #1336 — a key leaves the refused set when it is wired). Every other rule costs only its own alias:
the parser's per-section rules — `version-and-source-mutually-exclusive`, `producer-version-must-be-exact`,
`partitions-over-ceiling`, `replication-policy-invalid` (#1564: `1 <= confirmation_factor <= replication_factor` does not hold, or a `replication_factor` below 3 came from the cluster default rather than the declaration), `replication-exceeds-core-count` (#1564: `replication_factor` above the cluster's desired core count), `unknown-stream-key` (a key under `[streams.X]` the stream parser does not read, #1549; the removed #1564 keys `replicas`, `min-sync-replicas` and `min_sync_replicas` land here, naming `replication_factor` / `confirmation_factor`), `stream-key-invalid` (a malformed, overflowing, non-integer or below-minimum value), `source-address-invalid`, `namespace-invalid`,
`stream-name-invalid`, `version-format-invalid`, and `stream-resource-invalid` for a parser refusal no rule
names yet. The rule is
derived from the parser's typed cause, never from message text. Before #1336 any one failing rule silently emptied the whole bindings entry, valid
declarations included.

#759 — `status` is earned off the deployment map at response time, not assumed from a successful
publish; deployment is asynchronous, so **`pending` is the normal, expected response for a
first-time deploy** — no node has had a chance to activate a slice yet. Three honest outcomes,
checked in this priority order:

- **`degraded`** — at least one target instance is already `FAILED` in the deployment map.
  Reachable on `BEST_EFFORT` deploys, or a redeploy onto an artifact with a lingering failure that
  raced `ClusterDeploymentState`'s `ALL_OR_NOTHING` rollback cleanup.
- **`deployed`** — every declared target instance is already observed `ACTIVE`. Only realistic for
  an idempotent redeploy of an already fully-healthy artifact set.
- **`pending`** — the default: at least one target instance has not yet activated, which is every
  first-time deploy of a fresh artifact.

`targetInstances`/`activeInstances`/`failedInstances` are the same live snapshot used to derive
`status`. `statusUrl` (`{id}` percent-encoded, since blueprint ids are artifact-shaped) always
points at [`GET /api/v1/blueprints/status/{id}`](#get-apiv1blueprintsstatusid) — this is the endpoint
the CLI's `aether blueprints deploy --wait` polls (`DeploymentWait`) until it reports `DEPLOYED`.
Under the default `ALL_OR_NOTHING` mode a deterministic failure rolls the whole deployment back (see
[What a rollback restores](#what-a-rollback-restores)) and removes the blueprint's KV entry when there is nothing to restore, so the `deployed`/`degraded`/`pending` status this call derived from
the deployment map disappears along with it — but the terminal `FAILED`/`ROLLED_BACK` outcome
recorded at the same time survives that removal, and `statusUrl` now answers `200` with that
outcome (`overallStatus`, `cause`, `failingSlices`) instead of `404` (#759 Phase 2). `--wait` itself
still only treats `DEPLOYED` as complete — a rolled-back deployment exits with `TIMEOUT` by design
(see `DeploymentWait`'s own header), not by reading the failure — so a caller that needs the reason
either polls `statusUrl` directly after `--wait` gives up, or watches
[`GET /api/v1/events`](#get-apiv1events) for `DEPLOYMENT_FAILED`, matched against `details.artifact`
yourself (see the `DEPLOYMENT_FAILED` discussion above), which gives the per-node timeline that
`statusUrl`'s summary does not.

#### Single-migrator gate (409 Conflict)

Both artifact-based entry points (`/deploy` and `/publish`) refuse a request with **409 Conflict**
when the artifact declares migrations for a datasource that a **different** blueprint already
migrates. The refusal happens before any KV command is applied, so a refused publish writes
nothing.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Blueprint 'org.example:other-app:1.0.0' rejected — datasource 'database' is already migrated by blueprint 'org.example:my-app:1.0.0'. Declare the migrations in one blueprint only, or give this blueprint its own datasource section."
}
```

Rules:

- Ownership is compared on the artifact base (`group:artifact`, version stripped). The **same**
  blueprint republishing at a newer version is an owner advancing its own schema, not a conflict.
- A blueprint that declares **no** migrations passes the gate trivially. Sharing a datasource for
  reads and writes stays legal — only duplicate *migration ownership* is refused.
- The gate runs for `registerOnly` publishes too, so `POST /api/v1/blueprints/publish` is refused on
  the same terms as `/deploy`.
- `POST /api/v1/blueprints` (raw blueprint content) is **not** subject to the gate: migrations are
  read from the artifact jar's `schema/` directory, so a raw-DSL blueprint carries none.

**What this check does and does not promise.** Both routes are task-group targeted
(`DEPLOYMENT`), so a request arriving at any node is forwarded to the node that owns the deployment
task group; the ownership lookup therefore reads that owner's state rather than a possibly-stale
follower's. The check itself is a read of the existing schema record followed by a write of the
publish commands — not a compare-and-swap. Two publishes issued **concurrently** for the same
unclaimed datasource can therefore both observe it unclaimed and both proceed. Sequential
publishes — the realistic operator case — are reliably refused. This is the same deploy-time
read-then-write window every other validation on this path uses.

Why refuse rather than namespace: datasource names are cluster-global (the default
`schema/V001__*.sql` layout yields the name `database` for every blueprint, resolved against the
same node-global config section), so two blueprints migrating one physical database would
interleave unrelated version sequences.

#### Republish over an undo or baseline (409 Conflict)

The declared version wins on every publish, but an operator's `undo` or `baseline` deliberately leaves a datasource at a version
below what its blueprint declares. Publishing the unchanged blueprint would write the declared version over that record, and the
migration would then re-apply every version the undo removed (or the baseline skipped). Both artifact-based entry points
(`/deploy` and `/publish`) therefore refuse, with **409 Conflict**, a request that declares a version above a record an operator
left behind:

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Publish refused — datasource 'orders_db' was left at version 1 by an operator undo, and this blueprint declares versions [2] which would be applied again. Deploy a blueprint that declares version 1, or repeat the publish with force to accept the re-application."
}
```

Rules:

- Every schema record carries how its version was reached: a forward migration (or a publish), an `undo`, a `baseline`, or
  unknown. Only a record left by `undo` or `baseline` guards. A record reached by forward migration, an unknown reach, and a
  datasource with no record never refuse.
- The refusal names the datasource, the intervention (`undo` or `baseline`), the version the operator left, and the declared
  versions above it that would be applied again. Declaring only versions at or below the one the operator left is not refused.
- The check runs before any KV command is applied, so a refused publish writes nothing. It reports the first datasource that fails;
  an artifact that declares migrations for several datasources may need the operator's fix repeated.
- `force: true` (CLI `--force`) skips the check for the whole request. The publish then writes the declared version, the record is
  a forward migration from then on, and the removed versions are applied again. Unlike `baseline` with `force` (`SCHEMA_BASELINE_FORCED`), the override leaves no audit entry of its own. `POST /api/v1/blueprints/deploy` writes only the ordinary blueprint-deployed entry; `POST /api/v1/blueprints/publish` (register-only) writes none.
- A record written by a build older than #834 has no recorded reach and reads as a forward migration, so an undo or baseline made
  before the upgrade is not guarded.
- `POST /api/v1/blueprints` (raw blueprint content) carries no migrations and is not subject to the check.
- Like the single-migrator gate it is a read of the record followed by a write of the publish commands, not a compare-and-swap: an
  undo that commits between the two is not seen.

[verified: `aether/aether-deployment/src/test/java/org/pragmatica/aether/deployment/cluster/BlueprintPublishOwnershipTest.java` `UndoneRepublishGuard` (refusal for undo and baseline, forced acceptance, no refusal for a forward-migrated record or a declared version not above the record)]
[verified: `aether/node/src/test/java/org/pragmatica/aether/api/routes/BlueprintForceFieldTest.java` (the route body field reaches the service on both routes, absent reads false)]
[mechanism: `BlueprintService.ensureNoUndoneReapplied` short-circuits on `force`; `SchemaReach.guardsRepublish` is true for UNDONE and BASELINED only; `SchemaOrchestratorService` records the reach]

#### Slice owned by another blueprint (409 Conflict)

A slice is owned by at most one blueprint; versions of one blueprint are the same owner. The owner is the blueprint the slice's
committed target names. A publish (`POST /api/v1/blueprints`, `/api/v1/blueprints/deploy`, `/api/v1/blueprints/publish`) and the
start of a rollout of a blueprint that declares a slice another one owns are refused with **409 Conflict**; a refused publish
stores nothing. The `detail` names the refused blueprint, the slices and their owners. Deploy these slices from one blueprint, or
delete the blueprint that owns them.

The check is part of the transaction that stores the blueprint: if a target it read has changed, nothing is stored and the publish
is built again. A publish rewrites the targets its blueprint owns and creates none, so a publish of another blueprint that arrives before the
first one's slice targets are committed can also pass the check and be stored; the cluster then deploys only the first, raises
`blueprint-rejected` for the other and rolls it back.

[verified: `aether/node/src/test/java/org/pragmatica/aether/deployment/cluster/fsm2/CrossBlueprintDependencyTest.java`]

#### Publish during a rolling update (409 Conflict)

A publish (`POST /api/v1/blueprints`, `/api/v1/blueprints/deploy`, `/api/v1/blueprints/publish`) that would store something is refused
with **409 Conflict** (`BlueprintInRollout`) while a rolling update of the same blueprint is active; complete the rolling update or roll
it back, then publish again. While no core leader is committed it is refused with **503** (`NoCommittedLeader`); retry shortly. Both
store nothing.

[verified: `aether/node/src/test/java/org/pragmatica/aether/deployment/cluster/fsm2/CrossBlueprintDependencyTest.java`, for the
rolling update; mechanism: a publish is one leader transaction, which needs a committed leader]

#### Publish while a deployment is open (409 Conflict)

A blueprint has at most one open deployment, across all its versions. Until it ends, every other publish of that blueprint
(`POST /api/v1/blueprints`, `/api/v1/blueprints/deploy`, `/api/v1/blueprints/publish`), of the same or another version, deploying or
register-only, is refused with **409 Conflict** (`ApplicationDeploymentOpen`) and stores nothing. The open deployment keeps running. Of two
publishes sent at the same moment, one commits and the other is refused. The `detail` names the refused blueprint, the open one, its attempt,
when it opened and the command that ends it:

```
Blueprint 'org.example:my-app:2.0.1' was not published: the deployment of blueprint org.example:my-app:2.0.0 is open (attempt <attempt id>, opened at <instant>). Publish again once it has ended, or end it with: aether blueprints abort org.example:my-app:2.0.0 --attempt <attempt id>
```

Publish again once the deployment has ended, or [abort it](#post-apiv1blueprintsabortid).

[mechanism: a publish is one leader transaction that reads the application's open-deployment record and commits only if that record, present or
absent, is unchanged; no multi-node run]

### POST /api/v1/blueprints/publish

Publish a blueprint from an artifact already present in the cluster's artifact
repository. Orthogonal to `POST /api/v1/blueprints` (which takes raw blueprint
content in the body). Same body shape (including the optional `force`) as `POST /api/v1/blueprints/deploy`, and
subject to the same [single-migrator gate](#single-migrator-gate-409-conflict) and
[republish guard](#republish-over-an-undo-or-baseline-409-conflict).

**Request Body:**
```json
{
  "artifact": "org.example:my-app:1.0.0"
}
```

CLI: `aether blueprints publish <group:artifact:version>` appends the
`:blueprint` qualifier automatically when constructing the body.

**Response:**
```json
{
  "status": "published",
  "blueprint": "org.example:my-app:1.0.0",
  "targetInstances": 5,
  "activeInstances": 0,
  "failedInstances": 0,
  "statusUrl": "/api/v1/blueprints/status/org.example%3Amy-app%3A1.0.0"
}
```

`status` is always the fixed literal `published` — a register-only publish never activates the
blueprint, so `activeInstances`/`failedInstances` are typically all-zero until a later
`POST /api/v1/blueprints/deploy` actually targets this artifact.

It is refused with **409 Conflict** (`ApplicationDeploymentOpen`), and stores nothing, while a deployment of any version of the
blueprint is open; see [Publish while a deployment is open](#publish-while-a-deployment-is-open-409-conflict).

It is refused with **409 Conflict** (`BlueprintRegistrationWhileRunning`), and stores nothing, when this blueprint version owns a slice
target and the artifact has other content, because a register-only publish deploys nothing and the running slices belong to the stored
content; publish it with `POST /api/v1/blueprints/deploy` to deploy the new content. With the same content the request succeeds and
changes nothing.

[verified: `aether/node/src/test/java/org/pragmatica/aether/deployment/cluster/fsm2/RegisteredVersionRolloutTest.java`]

### POST /api/v1/blueprints/validate

Validate a blueprint without applying it.

**Request:** Raw blueprint content as request body (string).

**Response (valid):**
```json
{
  "valid": true,
  "id": "my-blueprint",
  "sliceCount": 3,
  "errors": []
}
```

**Response (invalid):**
```json
{
  "valid": false,
  "id": "",
  "sliceCount": 0,
  "errors": ["Unknown artifact: org.example:missing:1.0.0"]
}
```

### Security Overrides

Operators can override per-route security policies at deploy time via the `[security]` section in blueprint.toml. For a blueprint generated by `jbct:generate-blueprint`, write it in `src/main/blueprint/additions.toml`.

#### TOML Syntax

```toml
[security]
override_policy = "strengthen_only"    # strengthen_only | full | none

[security.overrides]
"GET /api/v1/urls/*" = "authenticated"     # Wildcard suffix match
"POST /api/v1/admin/reset" = "role:admin"  # Exact match
"* /api/v1/health" = "public"              # Any HTTP method
```

#### Override Policy

| Policy | Behavior |
|--------|----------|
| `strengthen_only` (default) | Operator can only make routes MORE restrictive (public->authenticated applies; authenticated->public is rejected). On a route that declared NO security stance, see "Undeclared routes" below. |
| `full` | Operator can change security in any direction |
| `none` | No overrides allowed -- slice developer's security is final |

#### Security Values

| Value | Meaning |
|-------|---------|
| `public` | No authentication required |
| `authenticated` | Any valid credential (API key or JWT based on server security mode) |
| `api_key` | A valid API key specifically. **Only usable when the node runs `security_mode = "api-key"`** -- see the warning below. |
| `bearer_token` | A valid bearer token specifically. **Only usable when the node runs `security_mode = "jwt"`** -- see the warning below. |
| `role:<name>` | Requires specific role in SecurityContext |

#### Pattern Matching

| Pattern | Matches |
|---------|---------|
| `"GET /api/v1/urls/"` | Exact method + path |
| `"GET /api/v1/urls/*"` | GET requests to any path starting with `/api/v1/urls/` |
| `"* /api/v1/urls/*"` | Any HTTP method to paths starting with `/api/v1/urls/` |

#### Strength Ordering

For `strengthen_only` policy, security levels are ordered by `SecurityPolicy.strength()`:

`public (0) < authenticated (10) < api_key (20) = bearer_token (20) < role:* (30)`

An override whose strength is greater than or equal to the route's declared strength is applied;
one that would lower it is refused and logged at WARN.

> **Do not use `api_key` or `bearer_token` to substitute for one another.** They carry equal
> strength (`20`), so the `strengthen_only` check accepts the swap -- but strength is not
> interchangeability. A node enforces exactly the credential type its `security_mode` serves: under
> `api-key` mode a `bearer_token` policy cannot be checked, and under `jwt` mode an `api_key` policy
> cannot be. Such a route now **fails closed** and answers `401`
> (`SecurityError.UNENFORCEABLE_POLICY`). Until #866 it did the opposite -- the request was served
> with no credential inspected at all, while `GET /api/v1/routes` reported the stricter-looking
> policy. Use `authenticated` when you mean "any valid credential this node accepts"; it resolves to
> whichever type the mode serves.

##### Undeclared routes

A route whose `routes.toml` has no `[security]` section carries no declared policy (reported as
`UNSPECIFIED` by `GET /api/v1/routes`), and its strength is not comparable: what it actually
enforces is the node's global `security_mode`, which the publish-time override path cannot see.
For such a route, `strengthen_only` judges only the DIRECTION of the change:

- an override to `public` is **refused** — it is the floor under every global mode, so it can only weaken;
- every other override (`authenticated`, `api_key`, `bearer_token`, `role:*`) is **applied**.

> **Scope limit — an accepted override does not govern every request.** "Applied" here means the
> override reaches the route's replicated entry, which is what `GET /api/v1/routes` reports and what
> **other** nodes resolve and enforce before forwarding. It does **not** reach the local
> authorization decision on the node that HOSTS the route: that decision reads the route's declared
> policy, taken before overrides are applied. So a request arriving directly at the hosting node is
> authorized by the route's **declared** policy (or, if it declared none, by the global
> `security_mode`), not by your override — while the routes listing shows the override as in effect.
> Aether nodes are individually addressable, so which behaviour you get depends on which node the
> client reaches. This is a pre-existing gap, tracked as #887; it is documented here rather than
> claimed fixed. **Until it is closed, do not rely on a security override as the only control on a
> sensitive route — declare the policy in the slice's `routes.toml` as well.**

**Known residuals.** Three, not one:

1. Under `security_mode = "api-key"` (the default), an override to `authenticated` (strength 10) on
   an undeclared route whose effective policy is `api_key` (strength 20) is a weakening this rule
   still permits.
2. The same holds under `security_mode = "jwt"`, where the effective policy is `bearer_token`, also
   strength 20. Between them these cover both enforcing modes; `none` is unaffected.
3. A credential-**type** mismatch is not a strength weakening at all, so the ordering above will not
   reveal it — see the `api_key`/`bearer_token` warning. Such routes fail closed with `401` rather
   than being weakened, but the override does not do what its name suggests.

Closing 1 and 2 requires the override path to know the global security mode. Declare `[security]`
explicitly on any route where the distinction matters.

---

## Metrics

### GET /api/v1/metrics

Get cluster-wide metrics including per-node load and deployment metrics.

**Scope: cluster-wide; routing: `AnyCoreNode`.** Core nodes answer from their replicated metrics
view, and workers forward this request to a core. A worker receiving an already-forwarded request
refuses the incomplete scope. Fetch this once and select nodes by id; polling every node does not
provide independent node-local measurements. Entries remain subject to metrics freshness and
coverage, so cluster-wide scope does not guarantee a fresh sample from every member.

**Response:**
```json
{
  "load": {
    "node-1": {"cpu.usage": 0.45, "heap.used": 268435456},
    "node-2": {"cpu.usage": 0.52, "heap.used": 234881024}
  },
  "deployments": {
    "org.example:my-slice:1.0.0": [
      {
        "nodeId": "node-1",
        "status": "ACTIVE",
        "fullDeploymentMs": 1234,
        "netDeploymentMs": 800,
        "transitions": {"DOWNLOADING": 200, "LOADING": 400, "STARTING": 200},
        "startTime": 1704067200000,
        "activeTime": 1704067201234
      }
    ]
  }
}
```

### GET /api/v1/metrics/comprehensive

Get comprehensive metrics. **Scope: node-local** — the answering node reports itself.

The response has two halves with different time semantics, deliberately:

- The top-level fields are **minute-aggregated** (the most recent completed minute bucket); they
  are zeros until the first bucket exists.
- The `consensus` block (#674) is **live** — cumulative monotonic totals read from the consensus
  collector at request time, present from the node's first request. Consumers measuring load
  difference the totals over their own window (the same contract as `/api/v1/metrics/transport`).
  `pendingBatches` is a level, not a total; `avgDecisionLatencyMs` is the mean over the SAMPLED
  decisions only (those this node held locally, which carry a measured duration), not over `decisionsCount`;
  `leaderId` is absent until a leader is known.

**Response:**
The `intervalMeanLatencyP*` fields summarize the distribution of interval means, not
individual request latencies. `errorRate` is the failed/completed invocation ratio;
`requestRate` and `gcRate` are events per second derived from cumulative-counter differences.

```json
{
  "minuteTimestamp": 1704067200000,
  "avgCpuUsage": 0.45,
  "avgHeapUsage": 0.60,
  "avgEventLoopLagMs": 1.2,
  "avgLatencyMs": 12.3,
  "totalInvocations": 15000,
  "totalGcPauseMs": 50,
  "intervalMeanLatencyP50": 8.0,
  "intervalMeanLatencyP95": 25.0,
  "intervalMeanLatencyP99": 80.0,
  "errorRate": 0.005,
  "eventCount": 120,
  "sampleCount": 60,
  "consensus": {
    "role": "LEADER",
    "leaderId": "node-1",
    "pendingBatches": 0,
    "decisionsCount": 1042,
    "proposalsCount": 998,
    "voteRound1Count": 2084,
    "voteRound2Count": 2011,
    "syncSuccessCount": 3,
    "syncFailureCount": 0,
    "avgDecisionLatencyMs": 4.7,
    "oldestPendingBatchAgeMs": 0,
    "applyTimeoutCount": 0,
    "consecutiveEmptySlotsWithPending": 0
  }
}
```

### GET /api/v1/metrics/derived

Get derived (computed) metrics including trends, saturation, and health score.

**Response:**
```json
{
  "requestRate": 250.0,
  "errorRate": 0.005,
  "gcRate": 0.8,
  "intervalMeanLatencyP50": 8.0,
  "intervalMeanLatencyP95": 25.0,
  "intervalMeanLatencyP99": 80.0,
  "eventLoopSaturation": 0.1,
  "heapSaturation": 0.6,
  "cpuTrend": 0.02,
  "latencyTrend": -0.01,
  "errorTrend": 0.0,
  "healthScore": 0.95,
  "stressed": false,
  "hasCapacity": true
}
```

### GET /api/v1/metrics/prometheus

Get Prometheus-format metrics for scraping.

**Content-Type**: `text/plain; version=0.0.4; charset=utf-8`

Includes the consensus-load gauges (#674): `consensus_decisions`, `consensus_proposals`,
`consensus_vote_round1`, `consensus_vote_round2`,
`consensus_sync_success`, `consensus_sync_failure`, `consensus_apply_timeouts` (monotonic
totals), `consensus_pending_batches` and `consensus_oldest_pending_batch_age_ms` (levels) — the same
values as the comprehensive response's `consensus` block (`oldestPendingBatchAgeMs`, `applyTimeoutCount`).
The age is 0 when no batch is pending (#1117): a value that keeps growing is a submission the cluster has not
decided, and `consensus_apply_timeouts` counts the applies that were never answered within the apply
timeout (30 s by default). The engine also logs `SLOW-APPLY-RUNNING` with the worker's stack once a consensus
task has run longer than one second.

Includes the streams gauges: `aether_streams_memory_used_bytes`, `aether_streams_memory_used_ratio`,
`aether_streams_seams_unbound_safety` (0 on a correctly wired node, #2201 A-14), and
`aether_streams_wal_failstopped` (#2201 D-01): the number of partitions materialized on this node whose WAL fail-stopped, 0 from
boot and at least 1 while a partition refuses every publish (`storage-wal-fail-stopped`, `wal.failStopped`). Each sample line ends in its
value; the registry writes no timestamp.

Includes the transport loss gauges (#3154), one series per lane (`CONSENSUS`, `KV`, `METRICS`, `INVOKE`, `FORWARD`, `DHT`,
`CONTROL`, `SYNC`), every series present from boot and 0 until its first event. Both are cumulative since the node started:
- `quic_refused_total` (tag `lane`): sends refused because the lane was not writable; the sender was told, nothing was written;
- `quic_dropped_after_sent_total` (tags `lane`, `site`): frames dropped on this node after the send was reported successful.
  `site` is one of `drain`, `pendingLaneWrite`, `retryGaveUp`, `writeFailed`, `offlineOldest`, `laneOpenOldest`,
  `replacedConnection`, `backstopEviction`, `removedAtRetry`.

Both are registered as gauges, and the Prometheus client drops the `_total` suffix from a gauge's name: the scrape shows
`quic_refused{lane="KV"}` and `quic_dropped_after_sent{lane="KV",site="drain"}`. `GET /api/v1/metrics/transport` carries the
same values under the full names.

Includes the storage maintenance gauges (#800): `aether_storage_maintenance_consecutive_failed_ticks` (maintenance ticks
in a row with a failed pass, 0 after a tick with none), `aether_storage_maintenance_seconds_since_last_pass` (seconds since
the latest tick completed, since node assembly before the first; it keeps growing while a tick is blocked) and
`aether_storage_maintenance_last_outcome` with an `outcome` tag (`NEVER_RUN`, `OK`, `FAILED`): 1 for the latest tick's
outcome, 0 for the others.
`consensus_consecutive_empty_slots_with_pending` (a level, #2045) counts the slots this node decided in a row
without applying a batch while it held pending batches; it returns to 0 once a slot applies a batch or the queue
empties. The comprehensive response carries it as `consecutiveEmptySlotsWithPending`, next to
`firstChoiceBatchId`: the id of the batch this node proposes first, absent (or `null`, depending on the server's
JSON null-inclusion setting) when nothing is pending, as in the example above. A counter that
keeps climbing on several cores while pending stays non-zero is the empty-slot livelock: compare
`firstChoiceBatchId` across the cores, and cores that disagree name the split. Each core answers for itself.

### GET /api/v1/metrics/transport

Get transport-layer metrics. **Scope: node-local** — a flat map of **node-level** QUIC counters
(the answering node's own totals; there is no per-peer attribution): `quic_messages_sent_total` /
`quic_messages_received_total` (protocol-message counts), `quic_bytes_sent_total` /
`quic_bytes_received_total` (#726), `quic_active_connections`, handshake totals/failures, dial
failures, backpressure and write-failure indicators, stream-zombie heal counters. All counters are
monotonic; consumers difference them over their own window.

**Also on Prometheus, without `_total`.** Every `quic_*` counter of this endpoint and `boot_token_refusals_total` is also in
the scrape of `GET /api/v1/metrics/prometheus`, as a gauge without the `_total` suffix: `quic_offline_expired`,
`quic_backpressure_queued`, `quic_backpressure_retries`, `quic_backpressure_queue_depth`, `quic_stream_zombie_lazy_opens`,
`quic_stream_zombie_evictions`, `quic_stream_zombie_lazy_open_coalesced`, `quic_stream_zombie_lazy_open_drops`,
`quic_drop_to_unknown_peer`, `quic_unknown_type_tag_drops`, `quic_boot_token_drops`, `quic_inbound_unbound_drops`,
`quic_inbound_policy_drops`, `quic_inbound_fault_filter_drops`, `quic_superseded_closes`,
`quic_superseded_lane_streams_at_risk`, `quic_loser_drains_flushed`, `quic_loser_drains_bound_hit`, `boot_token_refusals`,
and the message, byte, handshake, dial, write-failure and backpressure-drop counters named here.
`membership_process_evidence_refusals_total` is on this endpoint only.

**`quic_handshake_failures_total` / `quic_dial_failures_total` (#1489).** `quic_handshake_failures_total`
counts only outbound QUIC connects that failed in their TLS handshake. `quic_dial_failures_total` counts
every failed outbound dial, whatever the stage: unreachable, refused, timed out, identity or boot-token
rejection, TLS. A server that refuses **this node's** certificate closes the connection before answering
the Hello; that counts as a dial failure only, not a handshake failure. Before #1489,
`quic_handshake_failures_total` counted every failed dial, so a ratio built on it measured churn rather
than TLS health.

**`quic_bytes_sent_total` / `quic_bytes_received_total` (#726)** count PAYLOAD bytes at the lane
boundary — the serialized frame handed to the channel on send, and the frame decoded from the
buffer on receive — after the pipeline has already stripped QUIC framing, TLS encryption overhead,
and retransmits. This is **not a wire-byte or bandwidth figure**; do not treat it as one.

**Refusals and drops per lane (#3154).** `quic_refused_total.<lane>` and `quic_dropped_after_sent_total.<lane>.<site>`, for
example `quic_refused_total.FORWARD` and `quic_dropped_after_sent_total.KV.writeFailed`: the counters described under
`GET /api/v1/metrics/prometheus`, with the same lanes and sites. Every key is present, 0 until its first event.

**Boot-token refusals (#1528, terminal removal).** Non-zero means a process tried to use a NodeId
that belongs to a different (dead or retired) process:
- `boot_token_refusals_total` — admissions the node's shared boot-token registry refused (SWIM
  evidence and QUIC Hello together);
- `quic_boot_token_drops_total` — inbound messages dropped because their connection peer or protocol
  sender is a retired NodeId;
- `quic_inbound_unbound_drops_total`, `quic_inbound_policy_drops_total` and `quic_inbound_fault_filter_drops_total` —
  inbound messages refused after they were counted in `quic_messages_received_total`: the claimed origin is not
  the authenticated peer, the installed inbound message policy refused it, or the fault filter dropped it. The
  first two also log a WARN on the first and every power-of-two occurrence;
- `quic_superseded_closes_total` and `quic_superseded_lane_streams_at_risk_total` — connections closed at once
  because a fresh handshake superseded them, and the lane streams (writes not yet accepted by quiche, or
  written within the last 2 s) that close put at risk of discarding writes; unacked writes themselves are not
  observable. An INFO line names the peer and the shape (same-direction re-dial or dual-dial loser);
- `quic_loser_drains_flushed_total` and `quic_loser_drains_bound_hit_total` (#2030) — how the drain of a dual-dial
  loser ended: every lane stream closed within the 2 s bound, or the bound passed with lanes still open. "Flushed" is
  not a delivery guarantee: it does not show that the peer received every frame;
- `membership_process_evidence_refusals_total` — governor/worker-admission evidence the membership
  FSM refused (different token, or a DEAD/DEPARTING identity).

Recovery: replace the node under a fresh NodeId; a restarted process under the old NodeId is refused.

### GET /api/v1/metrics/history

Get historical metrics for nodes over a time range.

**Query Parameters:**
- `range` (optional) -- Time range. Values: `5m`, `15m`, `1h` (default), `2h`.

**Example:**
```bash
curl "http://localhost:8080/api/v1/metrics/history?range=15m"
```

**Response:**
```json
{
  "timeRange": "15m",
  "nodes": {
    "node-1": [
      {
        "timestamp": 1704067200000,
        "metrics": {"cpu.usage": 0.45, "heap.used": 268435456}
      }
    ]
  }
}
```

### GET /api/v1/metrics/timeouts

Get per-subsystem cumulative timeout-fired counters. One entry per
`TimeoutsConfig` subsystem group (14 subsystems mirroring the
`[timeouts.*]` TOML sections in `aether.toml`). Counters are
`LongAdder`-backed, monotonically increasing for the lifetime of the node
process; subsystems with zero fires are still present in the response.

Used by TC-07-G3 (integration test) to verify that operator-configured
timeout settings actually fire when exercised — currently the only
observable signal for `[timeouts.*]` taking effect.

**Example:**
```bash
curl http://localhost:8080/api/v1/metrics/timeouts
```

**Response:**
```json
{
  "subsystems": {
    "invocation":    {"firedCount": 0},
    "forwarding":    {"firedCount": 0},
    "deployment":    {"firedCount": 0},
    "rollingUpdate": {"firedCount": 0},
    "cluster":       {"firedCount": 0},
    "consensus":     {"firedCount": 12},
    "election":      {"firedCount": 0},
    "swim":          {"firedCount": 0},
    "observability": {"firedCount": 0},
    "dht":           {"firedCount": 3},
    "worker":        {"firedCount": 0},
    "security":      {"firedCount": 0},
    "repository":    {"firedCount": 0},
    "scaling":       {"firedCount": 0}
  }
}
```

### POST /api/v1/metrics/backfill

**Dev-mode-only.** Seeds synthetic historical-metric samples into the local
node's `ClusterSyncCollector` ring buffer so historical-range queries
(`/api/v1/metrics/history?range=...`) can be exercised deterministically
without waiting hours for the sliding window to populate organically.
Gated by `AETHER_INSECURE_DEV_MODE=true` — same gate pattern as
`/api/v1/scheduled-tasks/inject` and `/api/v1/alerts/inject`. Precondition: a node with
operator-provided TLS certificates refuses to start in dev-mode, so this route is never
reachable on a node configured with real TLS.

Used by TC-11-H1 (historical-metrics range queries) to make the 5m, 15m,
1h, 2h range assertions deterministic.

**Request body:**
```json
{
  "metric": "cpu.usage",
  "startTimeMs": 1704067200000,
  "endTimeMs":   1704074400000,
  "intervalMs":  60000,
  "valueFn":     "linear"
}
```

Fields:
- `metric` — metric key written into each synthetic snapshot's map; non-blank.
- `startTimeMs` / `endTimeMs` — inclusive epoch-millis window; `startTimeMs < endTimeMs`.
- `intervalMs` — spacing between successive samples; `> 0`.
- `valueFn` — synthetic-value generator. One of:
  - `"constant:<double>"` (e.g. `constant:42.5`) — emits the same value at every sample.
  - `"linear"` — 0 at `startTimeMs`, 1 at `endTimeMs`, linear in between.
  - `"sine"` — `0.5 + 0.5·sin(2π·progress)`.
  - Any unknown value falls back to `constant:0.0`.

**Response:**
```json
{
  "nodeId":         "node-1",
  "metric":         "cpu.usage",
  "samplesWritten": 121,
  "startTimeMs":    1704067200000,
  "endTimeMs":      1704074400000
}
```

**Error responses (all surface a structured cause message):**
- Missing/blank `metric` field → `metric field is required`.
- `startTimeMs >= endTimeMs` → `startTimeMs must be strictly less than endTimeMs`.
- `intervalMs <= 0` → `intervalMs must be greater than 0`.
- `AETHER_INSECURE_DEV_MODE` unset / `false` → `metrics backfill requires AETHER_INSECURE_DEV_MODE=true`.

### GET /api/v1/nodes/metrics

Get per-node CPU and heap metrics.

**Response:**
```json
[
  {
    "nodeId": "node-1",
    "cpuUsage": 0.45,
    "heapUsedMb": 256,
    "heapMaxMb": 512
  }
]
```

### GET /api/v1/nodes/metrics/{id}

Per-node variant of `/api/v1/nodes/metrics`. The request lands on any node and is forwarded to
the node identified by `{id}` (via the standard `nodeIdParam(0)` forwarding pattern shared with
`/api/v1/nodes/status/{id}`, `/api/v1/nodes/routes/{id}`, etc.). Response shape matches `GET
/api/v1/nodes/metrics`.

### GET /api/v1/artifacts/metrics

Get artifact storage and deployment metrics.

**Response:**
```json
{
  "artifactCount": 5,
  "chunkCount": 120,
  "memoryBytes": 52428800,
  "memoryMB": "50.00",
  "deployedCount": 3,
  "deployedArtifacts": [
    "org.example:my-slice:1.0.0",
    "org.example:other-slice:2.0.0"
  ]
}
```

### GET /api/v1/invocations/metrics

Get per-method invocation metrics.

**Query Parameters:**
- `artifact` (optional) -- Filter by artifact (partial match)
- `method` (optional) -- Filter by method name (exact match)

**Examples:**
```bash
# All metrics
curl http://localhost:8080/api/v1/invocations/metrics

# Filter by artifact
curl "http://localhost:8080/api/v1/invocations/metrics?artifact=order-service"

# Filter by method
curl "http://localhost:8080/api/v1/invocations/metrics?method=processOrder"
```

**Response:**
```json
{
  "snapshots": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "method": "processOrder",
      "count": 1000,
      "successCount": 990,
      "failureCount": 10,
      "totalDurationNs": 50000000000,
      "p50DurationNs": 10000000,
      "p95DurationNs": 100000000,
      "avgDurationMs": 50.0,
      "slowInvocations": 5
    }
  ]
}
```

### GET /api/v1/invocations/metrics/slow

Get slow invocation details.

**Response:**
```json
{
  "slowInvocations": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "method": "processOrder",
      "durationNs": 500000000,
      "durationMs": 500.0,
      "timestampNs": 1704067200000000000,
      "success": false,
      "error": "TimeoutException"
    }
  ]
}
```

### GET /api/v1/invocations/metrics/strategy

Get current slow invocation threshold strategy.

**Response (Fixed):**
```json
{"type": "fixed", "thresholdMs": 100}
```

**Response (Adaptive):**
```json
{"type": "adaptive", "minMs": 10, "maxMs": 1000, "multiplier": 3.0}
```

**Response (PerMethod):**
```json
{"type": "perMethod", "defaultMs": 100}
```

**Response (Composite):**
```json
{"type": "composite"}
```

### POST /api/v1/invocations/metrics/strategy

Strategy changes are not currently supported. This endpoint always returns an error.

**Response:**
```json
{"error": "Strategy change via API is not supported"}
```

---

## Controller Configuration

### GET /api/v1/controller/config

Get current controller configuration.

**Response:**
```json
{
  "cpuScaleUpThreshold": 0.8,
  "cpuScaleDownThreshold": 0.2,
  "callRateScaleUpThreshold": 1000.0,
  "evaluationIntervalMs": 1000
}
```

### POST /api/v1/controller/config

Accepts only fields the control loop reads. The loop reads `warmUpPeriod`, `sliceCooldown` and `scalingConfig`, none of which the request
carries, so a request that names nothing changes nothing.

The four fields the loop never read are refused with `400`, naming the field and the scaling setting to use instead:

| Field | Use instead |
|-------|-------------|
| `cpuScaleUpThreshold` | `scalingConfig.scaleUpThreshold` |
| `cpuScaleDownThreshold` | `scalingConfig.scaleDownThreshold` |
| `callRateScaleUpThreshold` | `scalingConfig.weights` |
| `evaluationIntervalMs` | `scalingConfig.evaluationInterval` |

**Request:**
```json
{
  "cpuScaleUpThreshold": 0.75
}
```

**Response (400)**, `application/problem+json` (see [Error Responses](#error-responses)); one refusal per named field in `detail`,
joined by `; `:
```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "cpuScaleUpThreshold is not read by the control loop; use scalingConfig.scaleUpThreshold in the scaling configuration",
  "instance": "/api/v1/controller/config",
  "requestId": "a1b2c3d4"
}
```

**Response to an empty request `{}`:** `{"status": "unchanged", "config": {...}}` with the live configuration.

### GET /api/v1/controller/status

Get controller status including whether it is enabled and its configuration.

**Response:**
```json
{
  "enabled": true,
  "evaluationIntervalMs": 5000,
  "config": {
    "cpuScaleUpThreshold": 0.8,
    "cpuScaleDownThreshold": 0.2,
    "callRateScaleUpThreshold": 1000.0,
    "evaluationIntervalMs": 1000
  }
}
```

### POST /api/v1/controller/evaluate

Trigger immediate controller evaluation.

**Response:**
```json
{
  "status": "evaluation_triggered"
}
```

### GET /api/v1/controller/decisions

Get the leader control loop's per-slice scaling decision snapshot (#425). Returns the latest
decision recorded for each registered artifact during the most recent evaluation cycle, plus the
cluster-average CPU usage surfaced as honest node-capacity context (`clusterCpuContext` is never
acted on by the autoscaler — the per-artifact composite load is the sole scaling driver). Snapshot
read only, no hot-path cost. LEADER-bound (the control loop runs on the leader).

Each decision carries an `outcome` (one of `SCALED_UP`, `SCALED_DOWN`, `HELD`, `BLOCKED`, `CAPPED`)
and the `guard` that shaped it (one of `NONE`, `WINDOW_NOT_FULL`, `SLICE_IN_PROGRESS`, `COOLDOWN`,
`MAX_INSTANCES`, `CLUSTER_CAP`, `ERROR_BLOCK`), together with the driving `loadFactor` and the
instance arithmetic (`currentInstances`, `requestedInstances`, `cappedInstances`) and the `atMs`
timestamp.

**Response:**
```json
{
  "clusterCpuContext": 0.42,
  "decisions": [
    {
      "artifact": "org.example:orders:1.0.0",
      "outcome": "CAPPED",
      "guard": "MAX_INSTANCES",
      "loadFactor": 1.8,
      "currentInstances": 2,
      "requestedInstances": 5,
      "cappedInstances": 3,
      "atMs": 1720512000000
    }
  ]
}
```

---

## Alert Management

### GET /api/v1/alerts

Get all alerts (active + history combined).

**Response:**
```json
{
  "active": [...],
  "history": [...]
}
```

### GET /api/v1/alerts/active

Get active alerts only.

### GET /api/v1/alerts/history

Get alert history only. Projected from the cluster event log (`THRESHOLD_BREACHED` as `TRIGGERED`,
`THRESHOLD_CLEARED` as `RESOLVED`, `ALERT_INJECTED` as `INJECTED`), so it is **cluster-wide** — a
breach observed on any node is visible from any node. Before #957 this endpoint returned only what the
receiving node had itself observed, from an in-memory 100-entry deque.

**Retention, stated precisely because "durable" would overclaim it:** history is bounded by the
cluster-events stream's `RetentionPolicy` — by default 10,000 events **OR** 16 MB **OR** 24 hours,
`RetentionMode.ANY`, whichever floor is reached first. It is not unbounded and it is not permanent.
The read itself is bounded to the most recent 100 entries.
`[mechanism: RetentionPolicy on system:cluster-events:1.0.0, configured in AetherNode]`

### POST /api/v1/alerts/inject

Insert a synthetic alert entry directly, bypassing threshold evaluation. The entry is visible via `GET /api/v1/alerts` (active list) immediately after this call returns and is also written to alert history with status `INJECTED`. Used by integration tests and operator tooling when no threshold-driven path can produce the alert under test.

**RBAC:** OPERATOR · **Routing:** ANY (the injected alert is published to the cluster event stream, so any node serves it back)

**Request:**
```json
{
  "name": "test-alert",
  "severity": "WARNING",
  "message": "synthetic alert from operator",
  "metric": "test.integration.counter",
  "value": 42.0
}
```

`name`, `severity` (one of `INFO`, `WARNING`, `CRITICAL`), and `message` are required. `metric` and `value` are optional context fields.

**Response:**
```json
{
  "alertId": "injected-1715431200000-1",
  "name": "test-alert",
  "severity": "WARNING",
  "message": "synthetic alert from operator",
  "timestamp": 1715431200000
}
```

---

## Threshold Configuration

### GET /api/v1/thresholds

Get all configured alert thresholds.

**Response:**
```json
{
  "cpu.usage": {"warning": 0.7, "critical": 0.9},
  "heap.usage": {"warning": 0.7, "critical": 0.85}
}
```

### POST /api/v1/thresholds

Set an alert threshold. Thresholds are persisted to the KV-Store and replicated across all cluster nodes.

**Request:**
```json
{
  "metric": "cpu.usage",
  "warning": 0.7,
  "critical": 0.9
}
```

**Response:**
```json
{
  "status": "threshold_set",
  "metric": "cpu.usage",
  "warning": 0.7,
  "critical": 0.9
}
```

### DELETE /api/v1/thresholds/{metric}

Remove an alert threshold. The removal is persisted to the KV-Store and replicated across all cluster nodes.

**Example:**
```bash
curl -X DELETE http://localhost:8080/api/v1/thresholds/cpu.usage
```

**Response:**
```json
{
  "status": "threshold_removed",
  "metric": "cpu.usage"
}
```

---

## Traces

### GET /api/v1/traces

List recent invocation traces.

**Query Parameters:**
- `limit` (int, default 100) -- Maximum traces to return
- `method` (string) -- Filter by callee method name
- `status` (string) -- Filter by outcome: `SUCCESS` or `FAILURE`
- `minDepth` (int) -- Minimum depth filter
- `maxDepth` (int) -- Maximum depth filter

**Example:**
```bash
curl "http://localhost:8080/api/v1/traces?limit=50&method=processOrder"
```

**Response:**
```json
{
  "traces": [
    {
      "requestId": "abc-123",
      "method": "processOrder",
      "depth": 2,
      "durationNs": 15000000,
      "status": "SUCCESS",
      "timestamp": 1704067200000
    }
  ]
}
```

### GET /api/v1/traces/{id}

Get all trace nodes for a specific request ID.

**Example:**
```bash
curl http://localhost:8080/api/v1/traces/abc-123
```

**Response:**
```json
{
  "requestId": "abc-123",
  "nodes": [
    {
      "method": "processOrder",
      "depth": 0,
      "durationNs": 15000000,
      "status": "SUCCESS"
    },
    {
      "method": "validateInventory",
      "depth": 1,
      "durationNs": 5000000,
      "status": "SUCCESS"
    }
  ]
}
```

### GET /api/v1/traces/stats

Get aggregated trace statistics.

**Response:**
```json
{
  "totalTraces": 10000,
  "avgDepth": 2.3,
  "avgDurationMs": 15.0,
  "successRate": 0.995,
  "methodCounts": {
    "processOrder": 5000,
    "validateInventory": 3000
  }
}
```

### POST /api/v1/traces/inject

Insert a synthetic trace entry directly into the node-local trace store. The entry is visible via `GET /api/v1/traces` immediately after this call returns and is indistinguishable in shape from runtime-emitted traces, except for the synthetic `nodeId=@injected` / `caller=@injected` markers. Used by integration tests and operator tooling when no deterministic invocation path can produce a trace under test.

**RBAC:** OPERATOR · **Routing:** ANY (node-local; the invocation trace store is not consensus-replicated, so the inject lands on the receiving node and the read-back must hit the same node)

**Request:**
```json
{
  "operation": "processOrder",
  "durationMs": 123,
  "depth": 2,
  "requestId": "req-abc-123",
  "traceId": "trace-xyz-789"
}
```

`operation` is required and maps to the trace's `callee` field. `durationMs` defaults to `10`, `depth` defaults to `0`. `requestId` and `traceId` are independently optional; if both are omitted, a UUID is generated and used as the trace correlator; if only `traceId` is given, it fills the `requestId` slot (the trace store keys entries by `requestId`).

**Response:**
```json
{
  "traceId": "req-abc-123",
  "requestId": "req-abc-123",
  "operation": "processOrder",
  "durationMs": 123,
  "depth": 2,
  "timestamp": "2026-05-11T08:30:00.000Z"
}
```

---

## DHT (Distributed Hash Table)

### GET /api/v1/dht/replication-map

Operator-facing inspection of the active DHT replication topology — which keys
live on which nodes under the current replication factor. The endpoint walks
the local DHT storage tier (one node's view; for cluster-wide audits query
every node and union) and reports, for each key, the ordered list of node IDs
responsible for replication.

**Query parameters (optional):**
- `limit` — max entries to return (default 100, capped at 10000).
- `prefix` — only include keys whose UTF-8 byte prefix matches.

**Response:**
```json
{
  "replicationFactor": 3,
  "totalKeys":         142,
  "returned":          100,
  "entries": [
    {"key": "user:1",  "nodes": ["node-1", "node-2", "node-3"]},
    {"key": "user:2",  "nodes": ["node-2", "node-3", "node-1"]},
    {"key": "order:1", "nodes": ["node-3", "node-1", "node-2"]}
  ]
}
```

`nodes[0]` is the primary; subsequent entries are replicas walking the
consistent-hash ring clockwise. `totalKeys` reflects the count of keys
matching the supplied `prefix` (or full storage size when no prefix is
given); `returned` is bounded by `limit`. See
`aether/docs/.internal/production-readiness-followup-2026-05-21.md` P-NEW-F.

---

## Storage (Hierarchical Storage Engine)

Operator-facing inspection and snapshot control for the node's Hierarchical Storage
Engine instances (#207) — the content-addressed block stores that back content,
artifact, and stream storage. Each instance exposes its tier topology
(`MEMORY` / `LOCAL_DISK` / `REMOTE`), per-tier capacity utilisation, a
`ReadinessState` (`LOADING_SNAPSHOT` / `SNAPSHOT_LOADED` / `READY`), and metadata
snapshot epoch/timestamp.

The `/api/v1/storage*` routes are **per-node diagnostics** served node-locally (the
receiving node's own instances). The `/api/v1/cluster/storage*` routes are
**leader-aggregated**: the leader publishes every node's storage status into the
KV-Store and returns the cluster-wide rollup.

### GET /api/v1/storage

List the storage instances on the connected node with their tier utilisation and
readiness.

**Routing:** LOCAL (node-local; not forwarded). **RBAC:** VIEWER.

**Response:**
```json
{
  "instances": [
    {
      "name": "content",
      "tiers": [
        {"level": "MEMORY",     "usedBytes": 1048576,  "maxBytes": 134217728,   "utilizationPct": 0.8},
        {"level": "LOCAL_DISK", "usedBytes": 52428800, "maxBytes": 10737418240, "utilizationPct": 0.5}
      ],
      "readiness": {"state": "READY", "isReadReady": true, "isWriteReady": true},
      "wal": null
    },
    {
      "name": "streams",
      "tiers": [
        {"level": "MEMORY",     "usedBytes": 2097152,  "maxBytes": 134217728,   "utilizationPct": 1.6},
        {"level": "LOCAL_DISK", "usedBytes": 31457280, "maxBytes": 10737418240, "utilizationPct": 0.3}
      ],
      "readiness": {"state": "READY", "isReadReady": true, "isWriteReady": true},
      "wal": {"totalBytes": 8388608, "walPartitions": 4}
    }
  ],
  "maintenance": {
    "lastRunMs": 1700000000099,
    "outcome": "OK",
    "consecutiveFailedTicks": 0,
    "lastFailure": null,
    "demoted": 7,
    "promoted": 3,
    "collected": 5
  }
}
```

- `maintenance` (#800): what the storage maintenance tick (demotion, promotion, garbage collection) has done on this node. `lastRunMs` is when the latest tick finished (`0` before the first); `outcome` is `NEVER_RUN`, `OK` or `FAILED` (a demotion, promotion or garbage-collection pass threw); `consecutiveFailedTicks` counts the ticks in a row with a failed pass; `lastFailure` is the cause of the latest failed pass and stays after a recovery (`null` if none ever failed); `demoted`, `promoted` and `collected` are blocks since boot. A promotion cycle runs off the tick, so its result counts in the first tick that ends after the cycle ended. A failing pass also raises `storage-maintenance-pass-failed`; a pass that does not complete raises `storage-maintenance-pass-overdue`.
- `utilizationPct`: `usedBytes / maxBytes` as a percentage rounded to one decimal (`0.0` when `maxBytes` is 0).
- `readiness.isReadReady` / `isWriteReady`: whether the instance's `StorageReadinessGate` currently admits reads / writes. `isReadReady` turns true once the local snapshot is loaded; `isWriteReady` turns true when the node reports ready (its DHT-backed instances admitted), and stays false before that. Nothing in the storage engine consults the gate yet: it is an observability signal.
- `wal` (#634-3): live stream-WAL usage — non-`null` **only on the `streams` instance**. The WAL is a
  sibling directory of the segment store, not a storage tier, so without this field the `streams`
  instance under-reports its real disk footprint by the entire WAL. Every other instance reports
  `null` rather than a zero that would read as "has a WAL, currently empty".
- `wal.totalBytes`: sum of live WAL bytes across every stream partition on this node — derived from
  the same snapshot as [`GET /api/v1/storage/retention`](#get-apiv1storageretention)'s `walTotalBytes`,
  so the two surfaces always agree.
- `wal.walPartitions`: number of partitions on this node that currently have a WAL.

### GET /api/v1/storage/{name}

Detail for a single named storage instance on the connected node, including the
latest metadata-snapshot marker. Returns a failure when no instance with that name
exists on the node.

**Routing:** LOCAL. **RBAC:** VIEWER.

**Response:**
```json
{
  "name": "content",
  "tiers": [
    {"level": "MEMORY",     "usedBytes": 1048576,  "maxBytes": 134217728,   "utilizationPct": 0.8},
    {"level": "LOCAL_DISK", "usedBytes": 52428800, "maxBytes": 10737418240, "utilizationPct": 0.5}
  ],
  "snapshot": {"lastEpoch": 42, "lastTimestampMs": 1716280000000},
  "readiness": {"state": "READY", "isReadReady": true, "isWriteReady": true},
  "maintenance": {
    "demotion": {"active": true, "blocksDemoted": 11, "bytesMoved": 4096, "lastRunMs": 1716280000011},
    "promotion": {"enabled": true, "active": true, "blocksPromoted": 7, "bytesMoved": 7168, "failed": 2, "cycles": 5, "lastRunMs": 1716280000005},
    "garbageCollection": {"active": true, "blocksCollected": 13, "lastRunMs": 1716280000013}
  },
  "wal": null,
  "prefetch": {"active": true, "tracked": 12, "hintsSent": 40, "hintsReceived": 31, "started": 9, "warmed": 7,
               "droppedCooldown": 3, "droppedInFlight": 0, "droppedUntracked": 0, "droppedDormant": 0,
               "failed": 1, "notCopied": 1, "expired": 0},
  "gossip": {"sent": 120, "received": 98, "dropped": 4, "droppedUnknownInstance": 0, "droppedMalformed": 0, "trimmed": 1}
}
```

- `snapshot.lastEpoch` / `lastTimestampMs`: epoch and epoch-millis of the most recent metadata snapshot taken by the instance's `SnapshotManager` (`0` when none has been taken yet).
- `maintenance`: what the instance's background maintenance has done **on this node** since boot (counters are not persisted and not cluster totals). `active` is whether the manager is running now. Demotion, promotion and GC of `artifacts` and `content` run on every node once it reports ready and stop when the node starts draining or stops; `streams` GC runs on every node from build; `streams` demotion follows the leader. `promotion.enabled` is `false` for `streams` and for an instance with `[storage.<name>] promotion = false`. `promotion.failed` counts copies that failed on the source read or the target write; it rising while `blocksPromoted` stands still raises the `storage-promotion-stalled` cluster event (below). `lastRunMs` is `0` until a pass has run.
- The same counters are on the Prometheus endpoint as `aether_storage_promotion_blocks`, `_bytes`, `_failed` and `_cycles`, tagged `instance` (instances that promote only).
- **Operator event `storage-promotion-stalled`** (`OPERATOR_WARNING`, subject = the instance): three consecutive promotion cycles copied nothing while copy attempts failed, that is, the faster tier rejects the write or the source tier cannot be read. It detects failing copies only: a tier sitting above its promotion watermark is skipped without an attempt and raises nothing. Recovery: check both tiers' health and free space (`memory_max_bytes` / `disk_max_bytes` in `[storage.<name>]`), or set `[storage.<name>] promotion = false`. `storage-promotion-resumed` (INFO) closes it, and only a cycle that copied a block successfully does: a cycle with nothing to copy leaves it raised.
- `wal`: same semantics as on `GET /api/v1/storage` — non-`null` only when `{name}` is `streams`.
- `prefetch`: this node's cross-node block prefetching for the instance; `null` when the instance does not take part (`[storage.<name>] prefetch = false`, and always for `streams`). `active` is false until the node reports ready. `tracked` is the blocks with a live read counter; `hintsSent` / `hintsReceived` count hints handed to SWIM gossip and received from it; `started` is prefetches that got a slot and `warmed` the ones that copied a block into a local cache tier. Every other started prefetch is counted: `notCopied` (the block was already local, absent, or could not be tracked) or `failed` (the fetch failed); `expired` is the part of `failed` that held its slot for the 30 s slot bound without finishing (the slot is then given back and the fetch is no longer awaited). A started prefetch is exactly one of `warmed`, `notCopied`, `failed` or still running. Hints are advisory and dropped, never queued: `droppedCooldown` (block tried less than 30 s ago), `droppedInFlight` (`prefetch_max_in_flight` prefetches already running, default 4), `droppedUntracked` (reads not counted because 10,000 blocks were already tracked), `droppedDormant` (hints that arrived before the node was ready, or while it stopped).
- `gossip`: the node's prefetch gossip, the same numbers for every instance that prefetches (one SWIM channel carries them all); `null` for an instance that does not, and while SWIM is not running. `sent` / `received` count the datagrams SWIM sent and accepted on the prefetch channel; `dropped` counts those it refused to send (the hint list did not fit the datagram budget even trimmed) or to accept (unknown channel, sender not a member, more than 8 per second). `droppedUnknownInstance` is hints naming an instance this node does not have, `droppedMalformed` bytes that did not decode, `trimmed` hint lists cut to fit the budget (the hottest are kept). A rising `dropped` or `trimmed` means hints are being lost to the budget, not that anything is broken: they are advisory.

### POST /api/v1/storage/snapshot/{name}

Force an immediate metadata snapshot of the named storage instance (calls the
instance's `SnapshotManager.forceSnapshot()`). Returns the epoch and timestamp of
the snapshot just taken.

**Routing:** routed to the `STORAGE` task-group owner. **RBAC:** ADMIN (default for unlisted mutations).

**Request:** empty body (`{}`).

**Response:**
```json
{
  "name": "content",
  "epoch": 43,
  "timestampMs": 1716280001234
}
```

### GET /api/v1/cluster/storage

Cluster-wide rollup of every node's storage instances. The leader first publishes
each node's current storage status into the KV-Store, then groups the statuses by
instance name and reports per-instance totals plus a per-node breakdown.

**Routing:** LEADER (forwarded to the current leader). **RBAC:** VIEWER.

**Response:**
```json
{
  "instances": [
    {
      "name": "content",
      "nodeCount": 3,
      "totalUsedBytes": 157286400,
      "totalMaxBytes": 32212254720,
      "totalWalBytes": 0,
      "nodes": [
        {
          "nodeId": "node-1",
          "tiers": [
            {"level": "MEMORY",     "usedBytes": 1048576,  "maxBytes": 134217728,   "utilizationPct": 0.8},
            {"level": "LOCAL_DISK", "usedBytes": 52428800, "maxBytes": 10737418240, "utilizationPct": 0.5}
          ],
          "readiness": {"state": "READY", "isReadReady": true, "isWriteReady": true},
          "walBytes": 0
        }
      ]
    }
  ]
}
```

- `totalUsedBytes` / `totalMaxBytes`: sums across every tier of every node hosting the instance.
- `walBytes` (#634-3): the node's live stream-WAL bytes as published with its storage status — non-zero
  only on the `streams` instance rows (`0` everywhere else). `totalWalBytes` is the sum of `walBytes`
  across the instance's nodes: on the `streams` instance it is the cluster's total WAL footprint.

### GET /api/v1/cluster/storage/{name}

Cluster-wide detail for a single named instance — the per-node breakdown including
each node's snapshot marker. Returns a failure when no node reports an instance with
that name.

**Routing:** LEADER. **RBAC:** VIEWER.

**Response:**
```json
{
  "name": "streams",
  "nodeCount": 3,
  "totalUsedBytes": 94371840,
  "totalMaxBytes": 32212254720,
  "totalWalBytes": 25165824,
  "nodes": [
    {
      "nodeId": "node-1",
      "tiers": [
        {"level": "MEMORY",     "usedBytes": 2097152,  "maxBytes": 134217728,   "utilizationPct": 1.6},
        {"level": "LOCAL_DISK", "usedBytes": 31457280, "maxBytes": 10737418240, "utilizationPct": 0.3}
      ],
      "snapshot": {"lastEpoch": 42, "lastTimestampMs": 1716280000000},
      "readiness": {"state": "READY", "isReadReady": true, "isWriteReady": true},
      "walBytes": 8388608
    }
  ]
}
```

- `walBytes` / `totalWalBytes`: same semantics as on `GET /api/v1/cluster/storage` — per-node live WAL
  bytes and their sum; non-zero only for the `streams` instance.

### WAL placement (`[storage.streams] wal_path`)

The stream WAL's base directory is configurable per node via the `streams` storage instance's TOML
section (#634-3):

```toml
[storage.streams]
wal_path = "/data/aether/stream-wal"
```

- **Empty or absent (the default):** the WAL directory is DERIVED as
  `<sibling of the artifacts instance's disk_path>/stream-segments/<nodeId>/wal` — the pre-#634-3
  location, byte-identical, so existing deployments need no config change.
- **Set:** the effective directory is `<wal_path>/<nodeId>`. The node-id suffix is appended
  unconditionally — multiple nodes on one host (an in-JVM `EmberCluster`, co-located containers)
  must never share a WAL directory, and the mandatory suffix keeps that invariant independent of
  operator input.

An unwritable WAL directory is a **boot error** (#634 item 2): a node that cannot honour the
durability its streams declare refuses to start rather than silently acking publishes without fsync.

### GET /api/v1/storage/retention

The tri-floor retention view (#634-3/4): for every `(stream, partition)` this node holds anything
for, the local sources of history (WAL, in-memory ring, sealed segments) joined with the two
retention floors that drive reclamation (the durable sealed bound and the entity checkpoint), plus
the joint **tri-floor invariant** verdict evaluated over all of them.

**Routing:** LOCAL (per-node view; not forwarded). **RBAC:** VIEWER.

**The tri-floor invariant.** An entity partition with a committed checkpoint must have SOME local
source starting at or below `checkpoint + 1` — `coveredFrom <= checkpointFloor + 1`, where
`coveredFrom` is the MINIMUM of the sources' start offsets. This is deliberately the NECESSARY half
of reachability, not the sufficient one: the check does not prove the union of sources is hole-free
up to the head (reclamation is oldest-first on every mover, so an interior hole has no producer
today — a clean verdict means "no source starts too late", not "every record is present"). The
sources cover: sealed segments `[earliestSegment, sealedThrough]`, the in-memory ring
`[ringTail, head]`, and the WAL's replayable window `(truncatedUpto, lastOffset]` (records at or
below the truncation watermark are discarded on replay regardless of their physical presence). A
MATERIALIZED partition holding nothing at all (`coveredFrom = -1`) under a committed checkpoint is
also violated — the restarted-empty case. Either way a future fold cannot rebuild the partition
without serving state that is missing committed writes — so it will REFUSE; this surface reports the
condition BEFORE that refusal is the first symptom. The three sources are read as a NON-ATOMIC cut
(WAL snapshot, then segment index, then KV), so a single read can show a transient phantom — the
periodic watch therefore requires TWO consecutive violated observations before raising.

**Scope: LOCAL.** WAL, ring, and segment offsets describe the node you query. `checkpointFloor` is
read from replicated KV, so it agrees across nodes; the verdict does not — a partition can be
violated on one node while a replica still holds the range. That per-node asymmetry is what makes
the view actionable (see recovery below).

**Response:**
```json
{
  "walTotalBytes": 8388608,
  "partitions": [
    {
      "stream": "entity:orders",
      "partition": 0,
      "wal": {
        "sizeBytes": 2097152,
        "lastOffset": 1900,
        "truncatedUpto": 1502,
        "lastCompactedUpto": 1502,
        "fsyncCount": 1901,
        "fsyncMeanMicros": 84.3,
        "fsyncMaxMicros": 2210.5,
        "failStopped": false
      },
      "ringTail": 1650,
      "sealedThrough": 1502,
      "reclaimedThrough": -1,
      "earliestSegment": 0,
      "checkpointFloor": 1502,
      "coveredFrom": 0,
      "violated": false,
      "violation": ""
    }
  ],
  "walRecoveryHeadsLost": 0,
  "walReclamationHeldBackTicks": 0
}
```

| Field | Description |
|-------|-------------|
| `walTotalBytes` | Total live WAL bytes across every partition on this node — the same number the `streams` storage instance reports as `wal.totalBytes` (both derive from one snapshot) |
| `walRecoveryHeadsLost` | WAL recoveries on this node, since process start, REFUSED because a WAL file started above the partition's durable sealed watermark (#1278, `WalHeadLost`). That watermark already counts every offset retention reclaimed (the persisted `reclaimedThrough` floor), so any non-zero value is lost records: the ERROR log names the stream, partition and offset range, and the stream is not materialized on this node. Counted once per distinct WAL file and lost range, however often the recovery is re-attempted. Recovery: keep the WAL file; restore the streams metadata snapshot if a newer copy exists, or rely on a replica holding the partition from the lost offset. Data written before #1278 has no floor and refuses on every replica, so it is cleared only by wiping and recreating the partition. A gap BETWEEN records, or a duplicate offset, refuses too (`WalReplayMismatch`) and is not counted here |
| `walReclamationHeldBackTicks` | Consecutive WAL-truncation ticks (30 s each) in which some partition's sealed watermark ON DISK — the refs in the latest streams metadata snapshot, which is the only bound truncation may use (#1345) — sat below its live watermark without advancing. `0` while the snapshot keeps up. Climbing means WAL reclamation is halted because the streams snapshot cannot be written or read (disk full, permissions, a torn newest file); the WAL grows, bounded by the disk. The tick WARNs from the second such tick and every 10 after, naming the partitions and their WAL bytes. Recovery: make the streams snapshot directory writable and `LATEST` readable; the next snapshot advances the bound and the counter resets |
| `partitions[]` | One row per `(stream, partition)` this node holds anything for — materialized (ring/WAL) or held only as sealed segments — sorted by stream, then partition |
| `stream` / `partition` | The partition coordinate (`entity:`-prefixed streams are durable-entity logs) |
| `wal` | The partition's live WAL counters; `null` when it has no WAL (non-durable path, or a segment-only row) |
| `wal.sizeBytes` | End of valid data in the WAL file (live bytes; lazily-truncated records still count until compaction reclaims them) |
| `wal.lastOffset` | Last appended offset (`-1` when nothing appended yet) |
| `wal.truncatedUpto` | Truncation watermark — records at or below it are discarded on replay regardless of physical presence, so the replayable window is `(truncatedUpto, lastOffset]`; resets on crash by design (a reclamation hint, not a durability fact) |
| `wal.lastCompactedUpto` | Last offset physically reclaimed by a compaction rewrite (`-1` when the file was never compacted) |
| `wal.fsyncCount` | Group commits completed since the WAL was opened |
| `wal.fsyncMeanMicros` / `fsyncMaxMicros` | Mean / slowest single fsync since open, in microseconds |
| `wal.failStopped` | `true` when this partition's WAL refused further appends after a failed fsync (#634-7 fail-stop — a retried fsync can falsely succeed after the OS drops the dirty pages, so the WAL stops instead). The transition raises `storage-wal-fail-stopped` with subject `stream[partition]` and counts in gauge `aether.streams.wal.failstopped` (#2201 D-01). Every publish on the partition fails until the recovery action: **replace the node** (`POST /api/v1/nodes/replace/{id}`). A fail-stopped node is not restarted: under terminal removal a dead owner never returns and nothing reads its WAL again, so what survives is what reached the surviving replicas (see `confirmation_factor`); a refused append was never acked |
| `ringTail` | Earliest offset still in the in-memory ring (`-1` when the materialized ring is EMPTY — has never held a record, e.g. right after a restart; a partition with no ring at all appears only as a segment-only row or not at all) |
| `sealedThrough` | The durable sealed bound — what WAL truncation chases (`-1` when nothing is sealed) |
| `reclaimedThrough` | The persisted reclaimed-through floor (#1278): the highest offset retention reclaimed for this partition, `-1` when it never reclaimed any. Written durably before the segment refs it licenses are dropped; after a restart the sealed bound is rebuilt from it, so a WAL starting at `reclaimedThrough + 1` is reclaimed history, not a lost head |
| `earliestSegment` | Earliest sealed-segment start offset still retained (`-1` when no segments are retained) |
| `checkpointFloor` | The entity checkpoint (`throughOffset`, from replicated KV); `-1` when no fold has ever checkpointed, or the stream is not an entity log |
| `coveredFrom` | The MINIMUM start offset across local sources (`earliestSegment`, `ringTail`, WAL window start); `-1` when this node holds nothing replayable — which under a committed checkpoint is itself a violation (restarted-empty) |
| `violated` | The tri-floor invariant failed: a checkpoint exists and either no local source reaches back to `checkpoint + 1` (`coveredFrom > checkpointFloor + 1`) or nothing local exists at all (`coveredFrom = -1`) |
| `violation` | Human-readable gap description naming the missing offset range (`""` when not violated) |

Absence is data here: `-1` per the table above, and a `null` `wal` on a partition of a durable stream
means that partition is on the non-durable path on this node.

**Periodic invariant watch.** A violation nobody polls for would stay invisible. A periodic watch re-runs
this same assembly **every 5 minutes** and, for each NEWLY violated partition, WARN-logs and raises
one operator alert — name **`retention-invariant`**, severity **`CRITICAL`** — through the alert
injection path (visible via `GET /api/v1/alerts/active` and `aether alerts active`). A raise requires the
SAME partition to be violated on TWO consecutive ticks (the tri-floor join is a non-atomic cut, so a
truncate landing between reads can synthesize a one-tick phantom). No re-alert while the same
violation persists; a partition that recovers and later relapses re-earns its two ticks and alerts
again.

**Operator recovery — what clears a `violated` row.** A violated partition means a fold from the
checkpoint would refuse on this node: the records in `[checkpointFloor + 1, coveredFrom - 1]` are on
no local source. Recovery is restoring the missing range from a replica that still holds it
(re-replication via partition backfill). If no replica holds the range, the remaining option is
accepting the documented loss and re-baselining the checkpoint. The flag is computed on read: it
clears on the next read (and the next watch tick) after local sources again cover `checkpoint + 1`.

This is a PER-NODE coverage diagnostic: nodes legitimately differ, and that difference is the signal, so
there is no cluster aggregate. The periodic `retention-invariant` alert is the push-side surface; this
endpoint and `aether storage retention` are the pull side.

---

## Observability Depth

Per-method logging-ladder depth thresholds. Since #277 these routes are backed by the unified
observability config store (see [Observability Config](#observability-config) below), not a
separate depth registry. `POST /api/v1/observability/depth` **materializes** a method-scope config:
on an unconfigured method it pins the baseline-equivalent toggles (logging + metrics + tracing on,
spans off) with the requested depth — so setting a depth never darkens an injection point, it only
changes the logging-ladder threshold. `DELETE` removes the method-scope config, falling back to the
next-broader scope (else the baseline default depth).

### GET /api/v1/observability/depth

List all configured per-method depth overrides.

**Response:**
```json
{
  "overrides": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "method": "processOrder",
      "depthThreshold": 3
    }
  ]
}
```

### POST /api/v1/observability/depth

Set a per-method depth threshold.

**Request:**
```json
{
  "artifact": "org.example:my-slice:1.0.0",
  "method": "processOrder",
  "depthThreshold": 3
}
```

**Response:**
```json
{
  "status": "depth_set",
  "artifact": "org.example:my-slice:1.0.0",
  "method": "processOrder",
  "depthThreshold": 3
}
```

### DELETE /api/v1/observability/depth/{artifact}/{method}

Remove a per-method depth override.

**Example:**
```bash
curl -X DELETE http://localhost:8080/api/v1/observability/depth/org.example:my-slice:1.0.0/processOrder
```

**Response:**
```json
{
  "status": "depth_removed",
  "artifact": "org.example:my-slice:1.0.0",
  "method": "processOrder"
}
```

---

## Observability Config

Per-injection-point runtime observability facet control (#277). An injection point is one
`artifactBase/methodName` dispatch seam; each resolves to one of three **effective states**:

- **`baseline`** — no config at any scope. The ambient facets run (depth-leveled logging, sampled
  tracing, invocation counting), spans off. "Off means baseline, not blind."
- **`configured`** — an explicit non-off config. Only the facets its toggles select run
  (`logging`, `metrics`, `tracing`; `spans` is reserved, no body yet — #304), at the config's own
  `depth`. Logging and tracing share one sampling decision, so a logging-only config logs sampled
  successes plus all failures.
- **`darkened`** — an explicit all-off config. Identity: the call runs untouched (one volatile
  read), the operator's deliberate opt-out.

**Scope hierarchy** (nearest wins, whole-snapshot — never a per-field merge): method scope
(`artifactBase` + `methodName`) → artifact scope (`artifactBase` + `*`) → global scope (`*` + `*`)
→ baseline. Pass `*` in the artifact and/or method segment to address the artifact or global scope.

> Reads are leader-forwarded. The replicated config fields (`state`, toggles, `depth`) are
> cluster-consistent; the per-node live field `invocationCount` (and baseline cells that have no
> config key) reflect the responding leader node.

### GET /api/v1/observability/config

List the effective observability state of every known injection point and config scope.

**Response:**
```json
[
  {
    "artifactBase": "org.example:my-slice",
    "methodName": "processOrder",
    "state": "configured",
    "logging": true,
    "metrics": true,
    "spans": false,
    "tracing": true,
    "depth": 2,
    "invocationCount": 1421
  }
]
```

`invocationCount` is `null` when no live cell is registered for the key (e.g. a wildcard scope).
For a `baseline` entry the toggle fields show the baseline-equivalent set (what actually runs).

### GET /api/v1/observability/config/{artifactBase}/{methodName}

Effective state for a single injection point or scope. `*` is accepted for the artifact (`base/*`)
and global (`*/*`) scopes.

### POST /api/v1/observability/config

Set a whole config snapshot at a scope (ADMIN). Every field is required; a `false` turns that facet off.

**Request:**
```json
{
  "artifact": "org.example:my-slice",
  "method": "processOrder",
  "logging": true,
  "metrics": true,
  "spans": false,
  "tracing": true,
  "depth": 2
}
```

**Response:**
```json
{
  "status": "config_set",
  "artifact": "org.example:my-slice",
  "method": "processOrder",
  "logging": true,
  "metrics": true,
  "spans": false,
  "tracing": true,
  "depth": 2
}
```

Use `*` for `artifact` and/or `method` to set the artifact or global scope.

### DELETE /api/v1/observability/config/{artifactBase}/{methodName}

Remove the config at a scope (ADMIN); resolution falls back to the next-broader scope (else the
baseline).

**Response:**
```json
{
  "status": "config_removed",
  "artifact": "org.example:my-slice",
  "method": "processOrder"
}
```

---

## Log Level Management

Runtime log level control with cluster-wide persistence via KV-Store consensus.

### GET /api/v1/logging/levels

Get all runtime-configured log level overrides.

**Response:**
```json
{
  "org.pragmatica.aether.node": "DEBUG",
  "org.pragmatica.consensus": "WARN"
}
```

### POST /api/v1/logging/levels

Set log level for a specific logger. The change is persisted to the KV-Store and replicated across all cluster nodes.

**Request:**
```json
{
  "logger": "org.pragmatica.aether.node",
  "level": "DEBUG"
}
```

Available levels: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, `FATAL`, `OFF`

**Response:**
```json
{
  "status": "level_set",
  "logger": "org.pragmatica.aether.node",
  "level": "DEBUG"
}
```

### DELETE /api/v1/logging/levels/{logger}

Reset a logger to its configuration default. The removal is persisted to the KV-Store and replicated across all cluster nodes.

**Example:**
```bash
curl -X DELETE http://localhost:8080/api/v1/logging/levels/org.pragmatica.aether.node
```

**Response:**
```json
{
  "status": "level_reset",
  "logger": "org.pragmatica.aether.node"
}
```

---

## Dynamic Configuration

Configuration overrides are persisted to the KV-Store and replicated across all cluster nodes. Overrides take precedence over base configuration from TOML/environment/system properties.

**Note:** Dynamic configuration routes are only available when `DynamicConfigManager` is enabled.

### GET /api/v1/config

Get all configuration values (base + overrides merged).

**Response:**
```json
{
  "database.host": "localhost",
  "database.port": "5432",
  "server.port": "8080"
}
```

### GET /api/v1/config/overrides

Get only dynamic overrides from the KV store.

**Response:**
```json
{
  "database.port": "5433"
}
```

### POST /api/v1/config

Set a configuration override. Omit `nodeId` for cluster-wide, include it for node-specific.

**Request (cluster-wide):**
```json
{
  "key": "database.port",
  "value": "5433"
}
```

**Request (node-specific):**
```json
{
  "key": "server.port",
  "value": "9090",
  "nodeId": "node-2"
}
```

**Response:**
```json
{
  "status": "config_set",
  "key": "database.port",
  "value": "5433"
}
```

### DELETE /api/v1/config/{key}

Remove a cluster-wide configuration override. The base value from TOML/env/system properties is restored.

**Example:**
```bash
curl -X DELETE http://localhost:8080/api/v1/config/database.port
```

**Response:**
```json
{
  "status": "config_removed",
  "key": "database.port"
}
```

### DELETE /api/v1/config/nodes/{id}/{key}

Remove a node-specific configuration override.

**Example:**
```bash
curl -X DELETE http://localhost:8080/api/v1/config/nodes/node-2/server.port
```

**Response:**
```json
{
  "status": "config_removed",
  "key": "server.port"
}
```

---

## Deployments

Unified deployment API supporting immediate, canary, blue-green, and rolling strategies. The cluster leader executes the deployment commands (start, promote, complete, rollback); a request sent to another node is forwarded to it. See [Refused deployment commands](#refused-deployment-commands).

### GET /api/v1/deploy

List all active deployments across all strategies.

A deployment whose record cannot be read is listed with the `state` `UNREADABLE` as long as a rollback can end it; until then a new rollout of its slices is refused. `GET /api/v1/deploy/{id}` names the corrupt field. If that field is the routing, the weights are shown as all-old. A record that a rollback cannot end is not listed and does not refuse a new rollout.

**Response:**
```json
{
  "deployments": [
    {
      "deploymentId": "2bKyJE8yxxxxxxxxxxx",
      "blueprintId": "org.example:my-service:2.0.0",
      "oldVersion": "1.0.0",
      "newVersion": "2.0.0",
      "state": "DEPLOYED",
      "strategy": "ROLLING",
      "routingNewWeight": 0,
      "routingOldWeight": 1,
      "createdAt": 1704067200000,
      "updatedAt": 1704067200000
    }
  ]
}
```

### GET /api/v1/deploy/{id}

Get a single deployment by ID. Use `current` as the ID to resolve to the first active deployment.

**Response:** one element of the list above. `routingNewWeight` and `routingOldWeight` are the rollout's recorded routing value; no traffic is split according to them.

**Errors:** `404` for an unknown ID. `500` when the committed record of the deployment cannot be read; the message names the field, and the rollback if one can end the deployment (see [Deployment Record Cannot Be Read](../guides/deploy-guide.md#deployment-record-cannot-be-read)).

### POST /api/v1/deploy

Start a new deployment.

**Request:**
```json
{
  "blueprint": "org.example:my-service:2.0.0",
  "strategy": "CANARY",
  "instances": 3,
  "thresholds": {"maxErrorRate": 0.01, "maxLatencyMs": 500},
  "cleanupPolicy": "GRACE_PERIOD",
  "canary": {
    "stages": [
      {"trafficPercent": 5, "observationMinutes": 10},
      {"trafficPercent": 50, "observationMinutes": 10}
    ]
  }
}
```

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `blueprint` | string | Yes | Blueprint coordinates (group:artifact:version) |
| `strategy` | string | Yes | `CANARY`, `BLUE_GREEN`, `ROLLING` |
| `instances` | integer | No | Number of new version instances (default: 3). Values below 3 are refused with `400` — the rollout writes this count onto every slice of the blueprint, so it carries the same floor as the blueprint's own `instances` (#1495) |
| `thresholds` | object | No | `maxErrorRate` (default: 0.01), `maxLatencyMs` (default: 500), numbers (a quoted number is read as written); a value such as `"high"` is refused with `400`. Stored, not evaluated |
| `cleanupPolicy` | string | No | `IMMEDIATE`, `GRACE_PERIOD` (default), `MANUAL`. Stored, not acted on |
| `canary` | object | For `CANARY` | `stages`, a non-empty list of `trafficPercent` (1 to 100, each higher than the one before it) and `observationMinutes` (0 or more); other values are refused with `400`. No percentage of traffic is split off, and no observation period is enforced |
| `blueGreen` | object | No | `drainTimeoutMs` (default: 30000). Nothing acts on it |
| `rolling` | object | No | `requireManualApproval` (default: false). No effect: every promote is manual |

**Response:** Same as `GET /api/v1/deploy/{id}`.

**Errors:** `500` when a slice of the blueprint belongs to an active rollout whose record cannot be read; the message names that rollout and ends with `end it with: rollback <id>`. Roll it back first.

**Known limit:** Wait until a publish has finished deploying, or has been rolled back, before you start a rolling update of the same application. Otherwise a slice both contain can go to the rolling update while the publish is rolled back, or can end up stopped; complete or roll back the rolling update, then publish again to repair it.

### POST /api/v1/deploy/promote/{id}

Advance a deployment to its next stage. It changes the rollout's recorded routing value (`routingNewWeight`/`routingOldWeight`), and no request body field is read. **It does not split or switch traffic by percentage** (see [What a rollout does to traffic](../guides/deploy-guide.md#what-a-rollout-does-to-traffic)). The value depends on the strategy:
- **ROLLING**: records 100 % new
- **CANARY**: records the next stage's percentage; the first call records the first stage's, and after the last stage, 100 % new
- **BLUE_GREEN**: records 100 % new

Requires leader node.

**Response:** Same as `GET /api/v1/deploy/{id}`, errors included.

### POST /api/v1/deploy/rollback/{id}

Rollback to old version. Requires leader node. It also works on a deployment whose record cannot be read, as long as the versions, state, strategy and slices in it are readable; otherwise it answers `500` and changes nothing.

**Response:** Same as `GET /api/v1/deploy/{id}`.

### POST /api/v1/deploy/complete/{id}

Complete the deployment (finalize new version, decommission old).

**Response:** Same as `GET /api/v1/deploy/{id}`, errors included.

### Refused deployment commands

Each command is decided on the deployment record as read and is written by the leader as one all-or-nothing transaction conditioned on that record `[mechanism: the transaction applies only if the submitting leader is still the committed one and every value it was built from is unchanged]`. Consequently:

- Of two commands decided on the same record, at most one is written. The other is refused. A command for which only a slice target or blueprint moved is rebuilt and submitted again.
- At most one of two concurrent starts of the same blueprint (`group:artifact`), or of any two blueprints that share a slice, becomes active, except two starts of different versions of one blueprint that share no slice, submitted at the same moment: both can become active. They do not change each other's slices, targets, routing or records; `GET /api/v1/deploy` lists both, and each is completed or rolled back by its own id.
- A write submitted by a leader that has since been replaced is not applied.
- A command on a `COMPLETED`, `ROLLED_BACK` or `FAILED` deployment answers `409` naming that state, also after a leader change.

| Status | Error | Commands | Meaning |
|--------|-------|----------|---------|
| 404 | `DeploymentNotFound` | promote, rollback, complete | No deployment has this id, or it is unfinished and the leader has not restored it |
| 404 | `BlueprintNotFound` | start | The blueprint is not committed (the start waits up to 5 s for it) |
| 409 | `NoCurrentVersion` | start | No version is running yet; publish with `POST /api/v1/blueprints/deploy` |
| 409 | `SameVersionDeployment` | start | The requested version is already active |
| 409 | `DeploymentAlreadyExists` | start | A deployment of the same blueprint (`group:artifact`, any version), or of another blueprint that shares a slice, is active; the message names it, its blueprint and its state |
| 409 | `BlueprintApplyOpen` | start | An apply of a version of the blueprint is open; the message names it, when it opened, its attempt id and the abort command. Start again once it has ended, or [abort it](#post-apiv1blueprintsabortid) |
| 409 | `SliceOwnershipConflict` | start | The blueprint declares a slice another blueprint owns; see [Slice owned by another blueprint](#slice-owned-by-another-blueprint-409-conflict) |
| 409 | `StartBasisChanged` | start | The blueprint's slices, or the old or new version of any of them, changed while the deployment was starting; the message lists every slice with its versions as found |
| 409 | `InvalidTransition` | promote, rollback, complete | The deployment's state does not allow the command |
| 409 | `DeploymentChanged` | promote, rollback, complete | Another command changed the deployment first; the message names its state and routing |
| 409 | `TargetContended` | start, promote, rollback, complete | Concurrent changes to a slice target or its blueprint outlasted the retries |
| 409 | `TargetAbsent`, `OrphanTarget`, `BlueprintAbsent`, `TargetMoved` | commands that write slice targets | The slice target or its blueprint does not allow the write |
| 503 | `NOT_ASSIGNED`, `NoCommittedLeader` | start, promote, rollback, complete | Leadership is moving, or there is no committed leader |
| 500 | `ConsensusFailure` | start, promote, rollback, complete | The apply failed or timed out. The write may still be committed afterwards |

A `404` or `409` in this table means the command wrote nothing. Check `GET /api/v1/deploy` before sending another command: none of these answers asks for the same request to be sent again. After `ConsensusFailure`, check first as well; a start that commits late is listed and accepts promote, rollback and complete.

---

## Cluster Topology

### GET /api/v1/cluster/topology

Get live cluster topology with per-node details. Returns core/passive/worker counts from the actual connected topology (not static boot-time config).

When a cluster generation snapshot is available the `coreCount` field is derived from the snapshot's `ON_DUTY`+`HEALTHY` core members, and the response additionally carries the current `epoch` string (`"incarnation:rabiaTerm:localCounter"`). When no snapshot is available yet, `coreCount` falls back to `topologyManager.reportedActiveNodeCount()` and the `epoch` field is omitted.

The `fsmMembers` array (Wave-1 diagnostic extension, cluster-topology-overhaul spec item 6) exposes the queried node's authoritative per-member `MembershipFsm` truth: lifecycle state (`Observed` / `Member` / `Suspect` / `Departing` / `Dead`), the SWIM incarnation high-water mark, and the last-known descriptor `role` / `source` labels. DEAD members are included (retained for incarnation-fenced rejoin), so a remote run reads membership truth without `docker logs`.

Each `nodeDetails` and `fsmMembers` entry carries BOTH `role` (the self-asserted descriptor role from `AETHER_ROLE`) and `assignedRole` (#259 — the CDM-assigned role from the KV-Store `ActivationDirective`, or `UNASSIGNED` when none). The two diverge for worker-demoted nodes: a node still reporting descriptor `role: "core"` but `assignedRole: "WORKER"` is running in observer mode under a CDM demotion. The CLI `cluster topology` table surfaces this as the `ASSIGNED` column.

**Response:**
```json
{
  "coreCount": 5,
  "coreMax": 15,
  "coreMin": 3,
  "workerCount": 0,
  "clusterSize": 5,
  "coreNodes": ["node-1", "node-2", "node-3", "node-4", "node-5"],
  "connectedPeerCount": 5,
  "nodeDetails": [
    {
      "nodeId": "node-1",
      "role": "ACTIVE",
      "assignedRole": "CORE",
      "health": "CONNECTED",
      "hostname": "aether-node-1",
      "zone": "",
      "address": "aether-node-1:6000"
    },
    {
      "nodeId": "lb-passive",
      "role": "PASSIVE",
      "assignedRole": "UNASSIGNED",
      "health": "CONNECTED",
      "hostname": "aether-lb",
      "zone": "",
      "address": "0.0.0.0:7000"
    }
  ],
  "epoch": "1:7:142",
  "fsmMembers": [
    {
      "nodeId": "node-1",
      "fsmState": "Member",
      "incarnation": 3,
      "role": "core",
      "assignedRole": "CORE",
      "source": "docker"
    },
    {
      "nodeId": "node-9",
      "fsmState": "Dead",
      "incarnation": 1,
      "role": "core",
      "assignedRole": "WORKER",
      "source": "docker"
    }
  ]
}
```

### GET /api/v1/cluster/journal

Dump the queried node's transition journal (cluster-topology-overhaul spec, Wave 1 Enrichment A) — a bounded, in-memory, per-node ring buffer recording **every membership-FSM transition** (layer `FSM`) and **every transport peer-lifecycle transition** (layer `PEER`), plus the dialer expected-vs-actual Hello diagnostic (`cause` prefixed `dialer-hello`) and the boot future-history detection (`cause: boot-future-history`). Local route (each node serves its own journal); read-only; pure observability — not consensus, not KV, lost on restart. Capacity defaults to 4096 entries per layer (override with the `aether.journal.capacityPerLayer` system property).

**Query parameters:**

| Parameter | Description |
|-----------|-------------|
| `layer` | `fsm` or `peer`; omitted returns both layers merged in sequence order |
| `limit` | Maximum entries per layer, newest kept (default `256`) |

**Response:**
```json
{
  "count": 2,
  "entries": [
    {
      "seq": 17,
      "wallClockMs": 1765432100123,
      "layer": "FSM",
      "nodeId": "node-3",
      "from": "Suspect",
      "to": "Dead",
      "cause": "Stopped",
      "incarnation": 2,
      "role": "core"
    },
    {
      "seq": 18,
      "wallClockMs": 1765432100456,
      "layer": "PEER",
      "nodeId": "node-3",
      "from": "CONNECTED",
      "to": "REMOVED",
      "cause": "authoritative-remove",
      "incarnation": -1,
      "role": ""
    }
  ]
}
```

Errors: `layer` values other than `fsm` / `peer` are rejected.

### GET /api/v1/cluster/membership

Membership diagnostics — the responding node's authoritative `MembershipFsm` lifecycle view plus its quorum-loss self-drain readiness. Purpose: diagnose SWIM-under-concurrent-loss situations without log-scraping — per survivor, which peers are SUSPECT/DEAD and whether this node's quorum-loss self-drain window is armed and below threshold. **Per-node local view** (each node serves its own membership state); read-only; **not leader-forwarded** — query an individual node to read *that* node's view (e.g. each survivor's view during a multi-core-loss window).

`requiredThreshold` is the simple-majority quorum threshold `coreCount / 2 + 1` (`0` while the core count is still unknown at bootstrap). `armed` is a cold-start latch: a node that has never observed a quorate count never self-drains. Since #557 the count behind that latch is the *observed-reachability* core count (`MembershipFsm.strictCoreObservedMemberCount`), not the boot-seeded one — previously every configured core counted from process start, so the latch armed on configuration before the cluster had formed and the cold-start guard was already spent when formation began. DEAD members are retained in `members[]` for incarnation-fenced rejoin.

**RBAC:** VIEWER · **Routing:** LOCAL

**Response:**
```json
{
  "nodeId": "core-1",
  "strictCoreMemberCount": 2,
  "countedCoreMemberCount": 5,
  "requiredThreshold": 3,
  "belowThreshold": true,
  "armed": true,
  "coreAbsence": {
    "armed": true,
    "fenced": false,
    "sinceLastPingMs": 6200,
    "remainingMs": 3800,
    "thresholdMs": 10000
  },
  "members": [
    {"nodeId": "core-1", "state": "Member",  "incarnation": 1, "role": "core", "strictCore": true,  "countsTowardEffective": true},
    {"nodeId": "core-3", "state": "Suspect", "incarnation": 2, "role": "core", "strictCore": false, "countsTowardEffective": true},
    {"nodeId": "core-4", "state": "Dead",    "incarnation": 2, "role": "core", "strictCore": false, "countsTowardEffective": false}
  ]
}
```

| Field | Description |
|-------|-------------|
| `nodeId` | The node answering — whose local view this is |
| `strictCoreMemberCount` | Core members in FSM state exactly `Member` — the quorum-loss numerator |
| `countedCoreMemberCount` | Core members counting toward effective membership (`Member` + `Suspect`) |
| `requiredThreshold` | Simple-majority quorum threshold `coreCount / 2 + 1` (`0` while core count unknown at bootstrap) |
| `belowThreshold` | Whether the strict count is currently below threshold |
| `armed` | Whether this node has ever observed a quorate count (cold-start latch; a never-quorate node never self-drains). "Observed" is literal since #557: the count is reachability-derived, so the latch cannot arm on configuration alone |
| `coreAbsence` | #590 — the COMMUNITY tier's fence, the twin of the core-tier fields above. The core broadcasts `ClusterSyncPing` cluster-wide; a node that stops receiving them has lost the core and dissolves itself locally, without the consensus write an isolated community could never complete |
| `coreAbsence.armed` | Whether a term-accepted core ping has ever arrived. `false` means this node has never heard the core and is cold-starting — **not** isolated. Without this latch every community would fence itself during formation |
| `coreAbsence.fenced` | Whether the local dissolve has already fired. Terminal: recovery is a re-join, not a node deciding on its own that it is serving again |
| `coreAbsence.sinceLastPingMs` | Age of the last term-accepted ping (`-1` if none ever arrived). Pings from a stale leader are rejected by term fencing and do **not** refresh this, so a partitioned-away former leader cannot hold a community open |
| `coreAbsence.remainingMs` | Time left before this node fences itself (`-1` when unarmed or already fenced). **The field to watch during a suspected partition** |
| `coreAbsence.thresholdMs` | The configured `timeouts.cluster.core_absence` |
| `members[]` | Every tracked peer (DEAD retained for incarnation-fenced rejoin) |
| `members[].state` | FSM lifecycle state (`Observed` / `Member` / `Suspect` / `Departing` / `Dead`) |
| `members[].incarnation` | Member incarnation |
| `members[].role` | `core` / `worker` / `unknown` |
| `members[].strictCore` | In the strict `Member`-only quorum set |
| `members[].countsTowardEffective` | In the `Member` + `Suspect` counted set |

> **Why core-absence is on a LOCAL endpoint and not the leader's.** A node approaching its core-absence
> fence is, by definition, one the core is losing contact with — so a leader-forwarded answer is the one
> answer nobody can obtain during the incident it describes. Query the suspect node's own management
> port. The leader's complementary view (which members the core reads as absent, on the longer
> `timeouts.cluster.community_absence` window) does not time the re-placement of a Dead worker's slices.
> That window times a silent governor's replacement, and is one term of the longer wait after which the
> leader records as departed a worker that is absent without a Dead verdict. The slices of a worker declared
> Dead are placed again once the worker's stop bound (`core_absence` + 2 x `ping_interval` + 5 s, 17 s at
> the defaults) has passed since the leader took the departure (#3374). The config load refuses a stop bound
> that is not below `community_absence`, and a `core_absence` + 2 x `ping_interval` of 30 s or more, the
> time after which a core accepts the connection of a removed node again. A node started from a config file
> does not use its `[timeouts.cluster]` values yet and runs the defaults. The cases this does not cover are
> in [known limitations](known-limitations.md).

### GET /api/v1/ownership/{domain}

Committed ownership + fence diagnostics (#345 item 1f) — for every partition/key in the requested domain: the owner `NodeId`, the committed fence `Epoch`, the responding node's LOCAL per-domain epoch high-water, and a `fenced` flag. Purpose: let an operator (or the cloud handover test) verify that the ownership fence engaged after a takeover — the committed `epoch` is the live fencing token the Rabia applier compares to reject a deposed owner's strictly-older epoch, and `fenced` pinpoints the node/arc that has already observed a newer epoch than the still-committed owner (the deposed-owner window). **Per-node local view** (each node serves its own committed state and its own high-water table); read-only; **not leader/owner-forwarded**. The committed ownership atoms are Rabia-replicated, so a read off any caught-up node reflects the fenced owner; the high-water is per-node, so `fenced` is answered from THIS node's fence table.

`{domain}` is one of `community` (governor ownership of a community — identity is the community id, owner is the governor), `dht` (DHT partition ownership — identity is the partition id), or `stream` (stream-partition ownership — identity is `{stream}:{partition}`). Entries are sorted by `identity`; an empty `entries[]` means no ownership of that domain is committed yet. Any other `{domain}` value is rejected with a `400` (`Unknown ownership domain '<value>' …`).

**RBAC:** VIEWER · **Routing:** LOCAL

**Response (`GET /api/v1/ownership/stream`):**
```json
{
  "domain": "stream",
  "entries": [
    {"identity": "orders:0", "owner": "core-1", "epoch": {"incarnation": 1, "rabiaTerm": 7, "localCounter": 3}, "highWater": {"incarnation": 1, "rabiaTerm": 7, "localCounter": 3}, "fenced": false},
    {"identity": "orders:1", "owner": "core-2", "epoch": {"incarnation": 1, "rabiaTerm": 7, "localCounter": 1}, "highWater": {"incarnation": 1, "rabiaTerm": 8, "localCounter": 0}, "fenced": true}
  ]
}
```

| Field | Description |
|-------|-------------|
| `domain` | The requested domain (`community` / `dht` / `stream`) |
| `entries[]` | One row per committed ownership atom, sorted by `identity` |
| `entries[].identity` | Domain-specific partition/key: community id (`community`), partition id (`dht`), or `{stream}:{partition}` (`stream`) |
| `entries[].owner` | Committed owner `NodeId` (governor id for `community`) |
| `entries[].epoch` | Committed fence `Epoch` (`fenceEpoch`) as `{incarnation, rabiaTerm, localCounter}` — the fencing token |
| `entries[].highWater` | This node's LOCAL per-domain monotonic epoch high-water as `{incarnation, rabiaTerm, localCounter}`; equals `epoch` in steady state, floors to `epoch` when the arc has not been observed |
| `entries[].fenced` | `true` when `highWater` is strictly after `epoch` — the deposed-owner window in which this node has observed a newer epoch than the committed owner record shows, so the committed owner would be rejected as stale here (`false` in steady state) |

### GET /api/v1/cluster/generation

Get the current cluster generation snapshot as observed by the queried node. The snapshot is a leader-projected view of core members, communities, and DHT partition ownership at a specific epoch; every node caches the latest snapshot it received via pings and serves it locally. This endpoint is always safe to call — when no snapshot has been received yet it returns an empty skeleton with `epoch: null` and `mode: "unknown"` instead of a 503.

See [`cluster-generation-spec.md`](../specs/cluster-generation-spec.md) §14.1 for the underlying model.

**Response (snapshot present):**
```json
{
  "epoch": { "incarnation": 1, "rabiaTerm": 7, "localCounter": 142 },
  "rabiaTerm": 7,
  "mode": "HIERARCHICAL",
  "quiescence": "QUIESCED",
  "quiescenceDetail": "",
  "core": {
    "desiredSize": 5,
    "members": [
      {
        "nodeId": "node-1",
        "host": "aether-node-1",
        "port": 6000,
        "lifecycle": "ON_DUTY",
        "healthHint": "HEALTHY",
        "joinedEpoch": { "incarnation": 1, "rabiaTerm": 7, "localCounter": 0 },
        "lastSeenEpoch": { "incarnation": 1, "rabiaTerm": 7, "localCounter": 142 }
      }
    ]
  },
  "communities": [
    {
      "communityId": "worker-pool-a",
      "governorNodeId": "node-6",
      "communityTerm": 3,
      "communityEpoch": { "incarnation": 1, "rabiaTerm": 3, "localCounter": 42 },
      "memberCount": 4,
      "health": { "healthy": 4, "suspected": 0, "faulty": 0 },
      "partitions": ["worker-pool-a"],
      "lastAckAtCore": { "incarnation": 1, "rabiaTerm": 7, "localCounter": 140 },
      "quiescence": "QUIESCED",
      "quiescenceDetail": ""
    }
  ],
  "partitions": [
    {
      "partitionId": "core",
      "ownerNodeId": "node-1",
      "ownerCommunityId": "core",
      "ownerEpoch": { "incarnation": 1, "rabiaTerm": 7, "localCounter": 0 },
      "ownershipTerm": 1
    }
  ]
}
```

**Response (no snapshot yet):**
```json
{
  "epoch": null,
  "rabiaTerm": 0,
  "mode": "unknown",
  "quiescence": "UNKNOWN",
  "quiescenceDetail": "",
  "core": { "desiredSize": 0, "members": [] },
  "communities": [],
  "partitions": []
}
```

### POST /api/v1/cluster/await-quiesced

Block until the queried node has `observedEpoch >= requested` AND the local snapshot reports cluster-wide quiescence at that epoch. Useful for tests and operators that need to wait for a known steady state before proceeding.

**Query parameters:**
- `epoch` — required, in `incarnation:term:counter` form (e.g. `1:7:142`); the cluster incarnation leads (#1529), and the pre-#1529 `term:counter` form is refused with `400`.
- `timeout` — optional, default `30s`, max `120s`. Plain numbers are treated as seconds; suffix `s` is permitted.

**Status codes:**
- `200 OK` — quiescence reached.
- `408 Request Timeout` — deadline elapsed before reaching the requested epoch + quiescence.
- `400 Bad Request` — missing/malformed `epoch` or `timeout`.

**Response (success):**
```json
{
  "epoch": "1:7:142",
  "quiescence": "QUIESCED",
  "waitedMs": 1234
}
```

See [`cluster-generation-spec.md`](../specs/cluster-generation-spec.md) §14.1.

### GET /api/v1/cluster/governors

List active community governors (worker pool leaders elected via SWIM).

**Response:**
```json
{
  "governors": [
    {
      "governorId": "node-6",
      "community": "default:local:0",
      "memberCount": 4,
      "members": ["node-6", "node-7", "node-8", "node-9"]
    }
  ]
}
```

Returns empty list if no worker communities exist (all nodes are core).

### GET /api/v1/cluster/communities

List worker communities: lifecycle state, target size, roster and the leader's live-member count (#1652).
Served by the leader. `GET /api/v1/cluster/communities/{id}` returns one entry, or 404 when no committed
record exists for the id.

**Response:**
```json
{
  "communities": [
    {
      "communityId": "default:local:0",
      "state": "ACTIVE",
      "targetSize": 4,
      "role": "WORKER",
      "createdAt": 1759000000000,
      "dissolvedAt": null,
      "governorId": "node-6",
      "members": ["node-6", "node-7", "node-8", "node-9"],
      "memberCount": 4,
      "communityTerm": 2,
      "liveMembers": 3
    }
  ]
}
```

Each entry is the union of two committed records: `CommunityValue` (`state`, `targetSize`, `role`,
`createdAt`, `dissolvedAt`) and the governor's roster (`governorId`, `members`, `communityTerm`). A
community known to only one of them shows the other half as `null`.

- `state` is one of `FORMING`, `ACTIVE`, `DEGRADED`, `DISSOLVED`. `DISSOLVING` exists in the state enum
  but nothing writes it today (#1656), so it is not a state you will see.
- `liveMembers` is **the leader's instantaneous view, not committed state**: roster members still directed
  to the community that the leader has not observed absent. It is the same count the leader compares
  against the viability floor to move a community between `ACTIVE` and `DEGRADED`. It is `null` when the
  serving node cannot observe it (not the leader, or no roster), never a stand-in `0`.

**What the core cannot see.** A worker that loses contact with the core fences itself locally: it stops
serving and writes nothing, because it cannot reach the core. The core therefore never records that
community as `DISSOLVED`. What it shows is the consequence it observes: `liveMembers` drops and the
community moves to `DEGRADED` once live membership falls below the floor. The worker's own fence is visible
only on that worker, in the `coreAbsence` field of its `GET /api/v1/cluster/membership` (a LOCAL route; ask
the worker directly).

---

## Declarative Cluster Configuration

### GET /api/v1/cluster/config

Get the current cluster configuration from the KV-Store.

**Response:**
```json
{
  "tomlContent": "[cluster]\nname = \"production\"\n...",
  "clusterName": "production",
  "version": "0.21.1",
  "coreCount": 5,
  "desiredTopology": [
    {"sourceName": "hetzner-eu", "role": "core", "count": 3},
    {"sourceName": "hetzner-eu", "role": "worker", "count": 4},
    {"sourceName": "aws-us", "role": "core", "count": 2}
  ],
  "coreMin": 3,
  "coreMax": 9,
  "deploymentType": "local",
  "configVersion": 7,
  "updatedAt": 1711468800000
}
```

`desiredTopology` is the authoritative desired shape, per source and per role. `coreCount` is
DERIVED from it — the sum of the `core` entries — rather than stored alongside it, so the two
cannot drift. It is retained because most consumers only need the total, but it cannot say where
those cores live, which is what `POST /api/v1/cluster/scale` needs in a multi-source cluster.

**Not Found (404, changed 2026-09-04, #837).** No cluster configuration is stored yet (e.g. right
after a `docker compose down -v` volume wipe, before the first `aether cluster bootstrap`). This
used to answer HTTP 500 — a bare, statusless internal cause defaulted to the server-error status
rather than naming the actual condition. Absence of a resource on a GET is a 404, not a server
failure:
```json
{"detail": "No cluster configuration stored"}
```
Recovery: `aether cluster bootstrap <aether-cluster.toml>`.

### GET /api/v1/cluster/provisioning

Provisioning diagnostics — answers "why is a core-membership deficit being or not being filled?" without log-scraping. Combines the leader's end-of-pass reconcile decision snapshot, the provisioning circuit-breaker state, and the most recent provisioning failure. Surfaced only on the leader that owns a Cluster Topology Manager; on any other node a `leader: false` body with zeroed counters and an explanatory `lastReason` is returned (the numeric fields are not meaningful in that case).

`deficit` is `configuredCoreCount - effective`, clamped to `>= 0`. `lastTrigger` is the reconcile trigger that produced the snapshot (`NONE` when not leader). `lastProvisionFailure` is `null` when no provisioning failure has been recorded; it holds real failures only. A provision that is waiting for a complete inventory (a provider not ready at boot, no cluster configuration committed yet) is not a failure and never counts toward the circuit: it shows as `inventoryWaiting: true` with the reason and time in `lastInventoryWait`, and `inventoryWaits` counts all such waits since the node started. `inventoryWaiting` and `lastInventoryWait` clear when an admission gets past the inventory, when a node becomes ready, the desired count changes or the cluster phase turns NORMAL, and when the leader deactivates, so a wait that no longer exists is not reported.

**RBAC:** VIEWER · **Routing:** LEADER

**Response (leader):**
```json
{
  "leader": true,
  "configuredCoreCount": 5,
  "countedCoreMembers": 4,
  "effective": 4,
  "deficit": 1,
  "armedForProvisioning": true,
  "reachedFullMembership": true,
  "quorumSafe": true,
  "lastTrigger": "DEFICIT_FOLLOW_UP",
  "lastReason": "deficit 1; provisioning replacement",
  "deficitAgeMs": 4200,
  "circuitBreaker": {
    "consecutiveFailures": 0,
    "tripped": false,
    "nextAllowedMs": 0,
    "sources": {}
  },
  "lastProvisionFailure": null,
  "inventoryWaiting": false,
  "inventoryWaits": 0,
  "lastInventoryWait": null
}
```

**Response (non-leader / no topology manager):**
```json
{
  "leader": false,
  "configuredCoreCount": 0,
  "countedCoreMembers": 0,
  "effective": 0,
  "deficit": 0,
  "armedForProvisioning": false,
  "reachedFullMembership": false,
  "quorumSafe": false,
  "lastTrigger": "NONE",
  "lastReason": "Provisioning diagnostics available only on the leader that owns a cluster topology manager",
  "deficitAgeMs": 0,
  "circuitBreaker": {"consecutiveFailures": 0, "tripped": false, "nextAllowedMs": 0, "sources": {}},
  "lastProvisionFailure": null,
  "inventoryWaiting": false,
  "inventoryWaits": 0,
  "lastInventoryWait": null
}
```

### GET /api/v1/cluster/status

Get aggregated cluster status including node health, slice deployment info, and certificate status.

**Response:**
```json
{
  "clusterName": "production",
  "desiredVersion": "0.21.1",
  "desiredCoreCount": 5,
  "actualCoreCount": 5,
  "state": "CONVERGED",
  "leaderId": "node-1",
  "nodes": [
    {"nodeId": "node-1", "role": "core", "kvState": "READY", "derivedStatus": "READY", "version": "0.21.1", "isLeader": true}
  ],
  "slicesDeployed": 12,
  "sliceInstances": 36,
  "certificateExpiresAt": "2026-04-25T00:00:00Z",
  "certificateDaysRemaining": 29,
  "configVersion": 7,
  "uptimeSeconds": 86400
}
```
Per-node fields: `kvState` is the node's heartbeat-reported readiness (`SYNCING` / `READY` / `DRAINING`) as cached by the leader from the leader↔node heartbeat. Despite the legacy field name, this value is **never** read from, stored in, or committed to the KV-Store — it is node-authoritative and presence/heartbeat-derived; empty string when the leader has not yet received a heartbeat. `derivedStatus` is the operator-visible projection of presence (SWIM/QUIC) ∪ heartbeat-readiness ∪ quorum. See `aether/docs/specs/membership-architecture-v2-spec.md`.

**Not Found (404, changed 2026-09-04, #837).** Status is assembled from the stored cluster config
plus live node/membership data; with no config stored (e.g. right after a volume wipe, before the
first bootstrap) there is no honest way to fill `clusterName`, `desiredVersion`, or
`desiredCoreCount` — fabricating them, or adding a new "config absent" flag alongside the existing
fields, would misrepresent a response this route has never returned before. This previously
answered HTTP 500 for the same reason as `GET /api/v1/cluster/config` above (see its 404 note):
```json
{"detail": "No cluster configuration stored"}
```
Recovery: `aether cluster bootstrap <aether-cluster.toml>`.

### POST /api/v1/cluster/config

Apply a cluster configuration change. Computes a diff against the stored config and executes actionable changes.

**Scale-only in rc5 (#686); rollout of the other changes is not available in this release.** The only actionable changes are a role's core/worker count going up or
down (`ScaleUp`/`ScaleDown`), applied as a fenced desired-count write that the leader's reconciler
actuates. Non-scale changes — sources, roles, runtime, source fields, cluster-level fields — are not
applicable through this route; a plan containing any of them is rejected in full (typed
`UnsupportedApplyAction`, or a validation error for an immutable field) and nothing is actuated,
including any scale in the same plan. A rollout of the other changes needs a new cluster. This is the
same statement the CLI reference makes for `aether cluster apply`, which calls this route.

**Routed apply (#686).** A request may carry `route`, the client's claim of who fills the pools the plan
changes: `LEADER` (the leader's reconcilers, after the commit) or `APPLY` (the CLI, before the commit).
Without `route` the rule above holds unchanged. With `route`:

- `expectedVersion` must be the stored `configVersion`; `0` is refused (`UnfencedOverwrite`), and a moved
  config is refused (`VersionConflict`).
- The server recomputes the diff and decides the route of every pool-changing action itself, from the
  committed auto-heal value (an absent record counts as enabled): a worker or spot pool is `LEADER`, a core
  pool is `LEADER` with auto-heal on and `APPLY` with it off. The claim never decides; it only has to match.
- Config-only actions (community placement, non-version cluster-level fields, a new source's declaration,
  and the removal of a role or source whose committed counts are all 0) are admitted on either route.
- Version, runtime, runtime-profile and immutable-field changes stay refused, whatever `route` says.
- The write is fenced on exactly what the request was checked against. The stored config the version fence read is the
  compare-and-set value of the commit (no re-read at write time), and for a routed apply the auto-heal record the route
  check read, an absent record included, is part of the transaction's read set. A config write, or a flip or first write of
  the auto-heal record, between the check and the commit refuses the commit. Scale and upgrade use the same config fence.
  [mechanism: leader transaction with the read config as `expected` and a whole-value read witness on the auto-heal key]

Refusals with `route` present, each a 409 unless noted, checked before the route comparison:

| `code` | When | Next step in the message |
|---|---|---|
| `SourceReplaceRefused` | A source-level field changes (it replaces every node of the source) on a source with a non-core role above 0, or while auto-heal is on. | Disable auto-heal, or move the roles to a new source and remove the old one. |
| `LivePoolRemovalRefused` | A worker or spot role, or a source holding one, is removed while its committed count is above 0. | Set the count to 0, apply, wait until `aether cluster status` shows 0 live, then remove the entry. |
| `CoreFillRefused` | A core role is added with nodes while auto-heal is on. | Disable auto-heal, apply, re-enable. |
| `MultiSourceCoreScaleRefused` | A core scale-up while auto-heal is on and several sources declare the core role. | Disable auto-heal, apply, re-enable. |
| `ParseFailed` (400) | Explicit communities are configured and the plan adds or rescales a worker role. | Change `community.target_size` instead. |
| `RouteMismatch` | An action's route differs from the claim. A plan mixing `LEADER` and `APPLY` actions always gets it. | Re-plan against the current state. |
| `AutoHealChanged` | The auto-heal record moved (a flip, or the first write of the key) between the route check and the commit; `observed` and `now` appear in the `CodedProblem` detail text, not as JSON members. Nothing was committed. | Re-plan: re-run `aether cluster apply`. |

**Error codes.** Every config refusal carries a `code` member in its `application/problem+json` body,
alongside the RFC 9457 members. Classify a refusal by `code`, never by the status alone: a 409 is both
the definitive `RouteMismatch` and the transient "Current core leader required for config update".

| Class | `code` / response |
|---|---|
| Definitive (do not retry the same request) | `VersionConflict` (also when the config moved between the check and the commit), `UnfencedOverwrite`, `RouteMismatch`, `AutoHealChanged`, `SourceReplaceRefused`, `LivePoolRemovalRefused`, `CoreFillRefused`, `MultiSourceCoreScaleRefused`, `UnsupportedApplyAction` (501), `ImmutableFieldChange`, `ValidationFailed`, `VersionChangeViaApply`, `RuntimeChangeViaApply`, `RuntimeProfileChangeViaApply`, `ParseFailed` (community guards and the community-retirement guard), `ClusterEventsFactorsRefused` |
| Transient (retry) | 409 "Current core leader required for config update" and 503 during an election: no `code`. `ClusterTopologyManagerUnavailable` (503) is typed and also transient. |

**Request:**
```json
{
  "tomlContent": "[cluster]\nname = \"production\"\n...",
  "expectedVersion": 7,
  "route": "LEADER"
}
```

`route` is optional.

**Response (applied):**
```json
{
  "configVersion": 8,
  "clusterName": "production",
  "coreCount": 5,
  "updatedAt": 1711468800000,
  "outcome": "STORED"
}
```

**Response (no actionable changes, nothing stored):**
```json
{
  "clusterName": "production",
  "fromVersion": 7,
  "toVersion": 7,
  "plannedChanges": [],
  "changeCount": 0,
  "rejectedCount": 0,
  "outcome": "UNCHANGED"
}
```

`outcome` says what the server did: `STORED`, `UNCHANGED`, or `WOULD_STORE` (preview only).

### POST /api/v1/cluster/config-preview

Answer what `POST /api/v1/cluster/config` would do with the same request, storing nothing (#4480). The
request body, the parsing and the planning refusals are those of the apply route, `expectedVersion` and `route`
included. No path from this route writes the configuration store. [mechanism: the preview handler plans and
describes; only the apply handler executes a plan]

**RBAC:** ADMIN

An apply can still be refused at commit time where its preview was not: the preview does not check that this
node is the current leader, and another write, or a flip of the auto-heal record, can land in between.

**Response (the apply would store a version):**
```json
{
  "clusterName": "production",
  "fromVersion": 7,
  "toVersion": 8,
  "plannedChanges": ["..."],
  "changeCount": 1,
  "rejectedCount": 0,
  "outcome": "WOULD_STORE"
}
```

With no stored configuration `fromVersion` is `0`. When there is nothing to change the answer is the
`UNCHANGED` response of the apply route.

### POST /api/v1/cluster/scale

Scale one `(source, role)` of the desired cluster topology.

Cluster state stores a desired count per source and per role, so a scale request names which
source absorbs the change. A cluster-wide core count cannot express that: with cores in two
sources, "scale cores to 7" does not say where the new nodes go.

**RBAC:** ADMIN · **Routing:** LEADER

**Request:**
```json
{
  "source": "hetzner-eu",
  "role": "core",
  "count": 7,
  "expectedVersion": 7
}
```

| Field | Description |
|-------|-------------|
| `source` | Source name. Blank asks the server to infer it, which succeeds only when exactly one source declares `role`. |
| `role` | `core`, `worker` or `spot`. Blank defaults to `core`. |
| `count` | Target node count for this source and role. |
| `expectedVersion` | Config version read from `GET /api/v1/cluster/config`; the request is rejected if it no longer matches. Required: an omitted or `null` field is refused at decode time (HTTP 400, `Type mismatch: expected long`). An explicit `0` is not a wildcard: against a stored config it is refused as an unfenced overwrite (#1086). |

**Response:**
```json
{
  "success": true,
  "source": "hetzner-eu",
  "role": "core",
  "previousCount": 5,
  "newCount": 7,
  "configVersion": 8
}
```

**Validation.** Quorum arithmetic applies to `core` only — it is what keeps a majority reachable,
and it is checked against the resulting **cluster-wide** core total, not the per-source count.
Scaling one core source to 1 is accepted when another source carries 2, because the cluster total
is 3. Worker and spot counts carry no quorum constraint and are required only to be non-negative — scaling a worker tier to zero (drain-all) is legitimate.

**Refusals** (both HTTP 400):

- Undeclared `(source, role)` — the topology is not changed with a scale (and `aether cluster apply`
  is scale-only in rc5). Adding the pair here would turn a mistyped source name into a real provisioning target.
- Blank `source` when several sources declare the role. The response names the candidates.

**Conflicts** (HTTP 409):

- `expectedVersion` no longer matches the stored config version (checked first, before validation
  and before the write).
- `expectedVersion` is an explicit `0` against a stored config — `UnfencedOverwrite`, the same #289
  fence `POST /api/v1/cluster/config` applies. Every stored config a scale can reach carries a
  version of at least 1, so `0` never means "fresh cluster" here; it is a mismatch. Unlike a stale
  non-zero version, it is checked at the write, after validation, so a request the validator would
  refuse still answers with the validator's own cause (#1086). An omitted or `null` field is neither
  case: it fails decoding with HTTP 400.
- The write itself lost a concurrent race (RFC-0018): the KV applier rejects a config write built on
  a stale read, and the route confirms the requested count actually landed before reporting success.
  A `VersionConflict` here means another writer — an operator or the auto-heal reconciler — advanced
  the config between this request's read and its commit. Recovery: re-read
  `GET /api/v1/cluster/config` and re-issue the scale with the fresh `expectedVersion`.
- No cluster config is stored yet (e.g. right after a `docker compose down -v` volume wipe and fresh
  bootstrap — #335). A scale request cannot create one: it carries only `source`/`role`/`count`.
  Semver version, distribution strategy, zones, and deployment settings have no source but the
  operator — `aether cluster bootstrap` derives all of those from a full `aether-cluster.toml`.
  Cluster name is the one exception: every running node already knows it
  (`AetherNodeConfig.clusterName()`, stamped from `AETHER_CLUSTER_NAME` at boot), but that value
  isn't reachable from the route today — `ManageableNode` exposes no accessor for it. The
  response names the missing recovery command with the request's own source/role/count filled in
  (`aether cluster bootstrap <aether-cluster.toml>`, then retry the scale) instead of guessing at
  defaults or answering 500.

**`health` values (changed 2026-08-27, #558).** This field previously reported `NodeState.health`,
which was `HEALTHY` for every node the observer had ever discovered — nothing ever drove a node out of
that state, so a dead node still read `HEALTHY`. It now reports what is actually known:

| Value | Meaning |
|-------|---------|
| `CONNECTED` | A live transport link to this node is observed right now |
| `DISCOVERED` | The observer knows this node id, but there is no live link |
| `UNKNOWN` | The node is not in the observer's map at all |

Note that `DISCOVERED` is not a claim of ill health — it means no live link is currently observed, which
during formation is routine. For a liveness judgement prefer the membership view's on-duty set.

### GET /api/v1/cluster/topology/circuit-breaker

Snapshot of the CTM (Cluster Topology Manager) provisioning circuit breaker. The breaker trips after `MAX_CONSECUTIVE_PROVISIONING_FAILURES` (default 3) failed slot-deadline expirations or provider API rejections, halting provisioning in that source until a recovery trigger fires. There is one breaker per source binding (spec §8.3): a failing source opens only its own, and another source keeps provisioning. Recovery triggers: `setDesiredSize` (that source), `onNodeReady` (the joined node's source; every source when it is not known), phase NORMAL transition and leader handoff (every source), or operator reset. The top-level fields aggregate the sources (worst count, latest window, tripped when any is); `sources` lists each source that holds a failure, and a refusal counted before a source was resolved appears as `(unresolved)` and gates nothing.

**RBAC:** ADMIN · **Routing:** LEADER

**Response:**
```json
{
  "consecutiveFailures": 0,
  "trippedAt": 3,
  "nextAllowedMs": 0,
  "tripped": false,
  "sources": {}
}
```

### POST /api/v1/cluster/topology/circuit-breaker/reset

Operator-triggered reset of the CTM provisioning circuit breaker. Use after fixing an underlying provisioning issue (provider credentials, network connectivity, capacity quota) when none of the auto-recovery triggers (above) have fired. Returns the prior consecutive-failure count for the audit log. The optional body `{"source": "<name>"}` resets only that source's breaker; with `{}`, or with no body at all, every source's breaker is reset and the count is the sum. A malformed source name, and one the committed cluster configuration does not declare (as the handling node has applied it), is refused with 400 rather than silently resetting nothing.

**RBAC:** ADMIN · **Routing:** LEADER

**Response:**
```json
{
  "status": "reset",
  "priorFailureCount": 3,
  "scope": "all"
}
```

### GET /api/v1/cluster/topology/auto-heal

Snapshot of the CTM auto-heal toggle. When `enabled=false`, `handleDeficit` is a no-op — deficit-driven replacement provisioning is halted until re-enabled. Operator-controlled gate, distinct from the failure-driven circuit breaker. Use during disruption-budget testing, planned maintenance windows, or any scenario where the cluster should not automatically rebuild after node loss.

The toggle is a durable cluster fact (#685): it is stored as a typed record (`AutoHealStateKey` / `AutoHealStateValue`) in the consensus-replicated KV, not in the leader process's memory. `status` always answers from that record — an absent key (a fresh cluster, or one that has never had auto-heal touched) means enabled, matching the pre-#685 default. **A read reflects the log applied LOCALLY; the disable becomes visible on a node when that node applies the committed Put — bounded by consensus latency, not zero; a node behind on apply answers the previous value until then.** [mechanism: read-through against `KVStore.getTyped`; unit-proven by `ClusterTopologyManagerAutoHealDurabilityTest` — two independent `ClusterTopologyManager` instances over one shared `KVStore`, one instance disabling while the other, which never received the call, observes it]. A redundant toggle call (requesting the value this node's local, possibly-stale view already believes) still writes through unconditionally rather than short-circuiting on that local read. In particular, a leader failover no longer reverts an operator's disable: the newly-elected leader's CTM reads the same durable record the previous leader wrote, instead of starting from a fresh in-memory default.

**RBAC:** ADMIN · **Routing:** LEADER

**Response:**
```json
{
  "enabled": true
}
```

### GET /api/v1/cluster/topology/role-mismatches

Provisioned nodes whose advertised role label disagrees with the role the leader provisioned them with (#689). A node's role is a self-asserted SWIM label (`AETHER_ROLE` → `aether-role` → `NodeInfo` `role` label); a blank or unknown label is classified **CORE** by every peer, deliberately — acting on an unresolved view is the dangerous direction for the core tier. So an intended worker whose label never arrived (env not threaded, user-data lost it, image booted without it) silently joins the core set, and every community-tier mechanism gated on "positively not a core" — the core-absence fence first — is suppressed on it. This route is where that becomes visible without log access; the same fact is logged at WARN by the leader when the node is first observed.

**Scope, stated:** leader-scoped and intent-based. The leader compares only nodes it provisioned itself (auto-heal replacements and worker reconcile); bootstrap nodes, nodes provisioned by an earlier leader and hand-started nodes have no intent on record and are never listed — absence of intent is not a mismatch. The intent is retained for the node id until the node is **decommissioned**, and every join of that id is compared: a rejoin of that id that is still mislabelled is re-reported (the WARN fires again) and stays listed; a rejoin that now carries the right label clears the entry. A listed node that departs (`NodeRemoved`) **stays listed** until it is decommissioned or leadership changes; a replacement provisioned under a fresh id gets its own comparison. *Superseded by #1543 (2026-10-09): a node id never returns, so the same-id rejoin cases above (crash, OOM, operator restart) are not live under terminal removal; recovery is a replacement under a fresh id, which the leader compares as a new node.* On re-activation of the same leader the ledger is re-derived from membership's current view for every still-tracked provisioned node. `advertisedRole` is the role membership holds for the node (`MemberDescriptor.role`, the self-asserted label after the blank-downgrade merge — never the observer's first sighting, which can be label-less when the node was learned by gossip), `""` when no label ever arrived; `classifiedAs` is what membership made of it. The classification itself is unchanged.

CLI: `aether cluster topology role-mismatches`.

**RBAC:** VIEWER · **Routing:** LEADER

**Response:**
```json
{
  "mismatches": [
    { "nodeId": "worker-3", "intendedRole": "worker", "advertisedRole": "", "classifiedAs": "CORE" }
  ]
}
```

### POST /api/v1/cluster/topology/auto-heal/enable

Re-enable CTM auto-heal. Writes `AutoHealStateValue(enabled=true, reason)` through the same consensus-backed command path as other topology mutations; every node converges on it once it applies the committed Put (see the staleness note under `GET .../auto-heal`). If a deficit exists at the time of the call, the next reconcile picks it up immediately (no scheduled poll wait) on the node applying the write. Returns the prior `enabled` state, as observed by this node's local (possibly stale) view, for the audit log. A same-state call (already enabled, by that local view) still writes through unconditionally — the write is never skipped on a local-read shortcut, since that read can lag the durable value (#685 review round 1).

**RBAC:** ADMIN · **Routing:** LEADER

**Response:**
```json
{
  "enabled": true,
  "previousState": false
}
```

### POST /api/v1/cluster/topology/auto-heal/disable

Disable CTM auto-heal. Writes `AutoHealStateValue(enabled=false, reason)` through the same consensus-backed command path as other topology mutations; already-in-flight provisioning attempts on any node continue to completion. While disabled the cluster also deletes no instance on its own initiative (a departed node, an orphan, the retry or re-check of either): the reap is held and the `instance-reap-held` event names the node (#1038); a retirement directed from outside is not held: the node-replacement protocol's drain (`POST /nodes/replace`, upgrade runs) and a community-placement retirement. The worker and community paths are held the same way: while disabled the cluster provisions or terminates no worker (a worker or spot source/role short of or over its desired count) and begins no community placement operation on its own initiative, and raises `auto-heal-scaling-held` once per source/role or community. Two things are not held: an operator-directed retirement, and a desired count or community `target_size` that an operator commits while auto-heal is disabled (explicit intent: the disable records each source/role's committed count and each community's `target_size`, and only a commit that changes that subject's own value releases it; a commit that leaves it unchanged releases nothing). The disable is one transaction fenced on the committed configuration it read those values from: if the configuration changed in between, the disable is refused and should be retried. A surplus core member (more core members than the committed core count, e.g. an original that returned after its replacement joined) is not drained on the cluster's own initiative either: the `core` subject is held on the committed core count the same way, and a core count committed while disabled releases it (#3324). Enabling auto-heal, or a release, raises `auto-heal-scaling-resumed`. Returns the prior `enabled` state, as observed by this node's local (possibly stale) view, for the audit log. A same-state call (already disabled, by that local view) still writes through unconditionally — the write is never skipped on a local-read shortcut, since that read can lag the durable value (#685 review round 1). The disable survives a leader failover (#685) — see the staleness note under `GET .../auto-heal`.

**RBAC:** ADMIN · **Routing:** LEADER

**Response:**
```json
{
  "enabled": false,
  "previousState": true
}
```

### POST /api/v1/cluster/upgrade

Change the version the cluster provisions (#1543 part C). The upgrade rewrites the `[cluster] version` line of the committed TOML — the one replacements render their image tag and jar URL from — and stores the same version beside it, under the `expectedVersion` fence. After it, every node a replacement or scale-up provisions boots the target version, and a later `POST /api/v1/cluster/config` built from the committed TOML does not put the old version back. After the version is stored the leader starts a rolling-upgrade run (`GET /api/v1/upgrade/status`) that replaces the running nodes, one at a time, through the replacement machinery: no node is restarted under its own id. A re-issued upgrade to the stored version attaches to a live run towards it (`status` is `ATTACHED`, or `ATTACHED_PAUSED` when that run is paused; attaching does not resume it), starts the run again if one is still owed (a node does not yet report the version), and otherwise answers `already at version`. A node's version is known to the leader only when it joined after bootstrap (a bootstrap peer's version is not yet carried to the other nodes), and a node whose version is unknown counts as not on the target, so a same-version re-issue on a cluster that was never upgraded replaces such nodes; an upgrade to a different version while a run is live is refused (`409`).

**RBAC:** ADMIN

**Request:**
```json
{
  "targetVersion": "0.26.0",
  "expectedVersion": 7
}
```

| Field | Description |
|-------|-------------|
| `targetVersion` | Version to upgrade to. |
| `expectedVersion` | Config version read from `GET /api/v1/cluster/config`; the request is rejected if it no longer matches (#1424, the same fence as `POST /api/v1/cluster/config` and `/cluster/scale`). Required: an omitted or `null` field is refused at decode time (HTTP 400, `Type mismatch: expected long`). An explicit `0` is not a wildcard: against a stored config it is refused as an unfenced overwrite. `aether cluster upgrade` reads the version from the same `GET /api/v1/cluster/config` that supplies the current version and sends it. **Breaking change for a client that omitted the field.** |

**Response:**
```json
{
  "status": "INITIATED",
  "from": "1.0.0-rc1",
  "to": "0.26.0"
}
```

`status` is `INITIATED` when the request stored the version or started a run, `ATTACHED` when it attached to a live run towards the version, and `ATTACHED_PAUSED` when that run is paused. A re-issue of the stored version returns it as both `from` and `to`.

**Error (already at target version):**
```json
{
  "error": "Cluster is already at version 0.26.0"
}
```

**Conflicts (HTTP 409, #1424).** `expectedVersion` no longer matches the stored config version
(`VersionConflict`), or is an explicit `0` against a stored config (`UnfencedOverwrite`). A request for the
stored version is not checked against `expectedVersion`: it attaches to a live run, starts an owed one, or answers "already at version". Recovery:
re-read `GET /api/v1/cluster/config` and re-issue with the fresh `expectedVersion`. The store-level
RFC-0018 successor fence still rejects a write built on a stale read.

**Upgrade run refusals.** Starting the run can be refused. **503**: the leader has no membership state yet; retry. **409**: the node is not the leader, the run changed concurrently, or a run to another version is already live. In each case the requested version may already be stored; re-issue the same request.

**Conflicts (HTTP 409, #1543 part C — `UpgradeVersionPinned`).** A runtime profile referenced by a source role pins the launch artifact LITERALLY: `image` on a container runtime, or `jar_url` on a JVM runtime. Replacements would keep booting the pinned artifact and ignore the version, so the upgrade is refused before any write and the message names the profile(s). A pin written with the `{version}` placeholder (`image = "registry/aether-node:{version}"`, `jar_url = ".../v{version}/aether-node.jar"`) follows `[cluster] version` at render time and is not refused. The placeholder must already be in the committed config: `POST /api/v1/cluster/config` does not currently change runtime-profile content. **`UpgradeDockerImageUnversioned`** is the same refusal for a `docker` source: a docker replacement boots the `image` its runtime profile pins at the committed version (the provider's configured image otherwise), so a docker role whose profile pins no image, or one without `{version}`, would be replaced by the same image; the message names the source(s). A config whose `[cluster] version` is not a plain `version = "..."` line, or that uses CRLF line endings, is refused with a typed parse failure rather than half-rewritten.

**Version changes through apply (HTTP 409, #1543 part C — `VersionChangeViaApply`).** `POST /api/v1/cluster/config` refuses a TOML whose `[cluster] version` differs from the committed one (previously a generic 501 "escalate"); the message points at this route.

**Conflicts (HTTP 409, changed 2026-09-04, #837).** No cluster config is stored yet (e.g. right
after a `docker compose down -v` volume wipe and fresh bootstrap). An upgrade request cannot create
one: it carries only `targetVersion`, not the cluster name, topology, or deployment settings a
config requires — mirroring `POST /api/v1/cluster/scale`'s identical refusal (see its Conflicts
section above). This previously answered HTTP 500. The response names the missing recovery
command:
```json
{"detail": "No cluster configuration stored. ... Run 'aether cluster bootstrap <aether-cluster.toml>' first, then retry 'aether cluster upgrade --version 0.26.0'."}
```

---

## API Key Management

### POST /api/v1/cluster/keys

Create an API key entry. Used by `aether cluster rotate-key` to push new keys and by bootstrap to store the admin
key.

An id that exists is not replaced. Sending the same create again is safe: when the record held under the id is
`ACTIVE` with the same `keyHash` and `authorizationRole`, the answer is the normal success and nothing is written (no
second audit entry). With any other record under the id (another hash, another role, revoked or expired) the request
is refused with `409 Conflict` and nothing is written.

**RBAC:** ADMIN

**Request:**
```json
{
  "keyId": "ak_1a2b3c4d",
  "keyHash": "<SHA-256 hex>",
  "gracePeriodMs": 300000
}
```

**Response:**
```json
{
  "keyId": "ak_1a2b3c4d",
  "status": "ACTIVE"
}
```

### GET /api/v1/cluster/keys

List all API keys with status.

**RBAC:** ADMIN

**Response:** a JSON array of key records. Each record carries its own `status`
(`ACTIVE`, `REVOKED`, or `EXPIRED`) — clients must read the per-record field rather than matching
a status token against the whole document.

The listing covers **every credential the node accepts**, from both sources, and `source` says
which:

| `source` | Where the key lives | Revocable via this API |
|---|---|---|
| `cluster` | The replicated cluster key store, created by `POST /api/v1/cluster/keys` or minted at formation as the bootstrap admin key | **Yes** |
| `config` | The node's `[app-http.api-keys.<key>]` table or the `AETHER_API_KEYS` environment variable | **No** — see below |

```json
[
  {
    "keyId": "ak_1a2b3c4d",
    "status": "ACTIVE",
    "createdAt": 1712000000000,
    "expiresAt": -1,
    "revokedAt": -1,
    "gracePeriodMs": 300000,
    "authorizationRole": "ADMIN",
    "source": "cluster"
  },
  {
    "keyId": "config:ops-preprovisioned",
    "status": "ACTIVE",
    "createdAt": -1,
    "expiresAt": -1,
    "revokedAt": -1,
    "gracePeriodMs": 0,
    "authorizationRole": "ADMIN",
    "source": "config"
  }
]
```

A `config` record's `keyId` is synthetic (`config:<declared name>`) and never the key value; its
timestamps are `-1` because a file declaration has no creation, expiry or revocation event. It is
reported `ACTIVE` because the node does accept it.

#### When no stored ADMIN key is valid

The leader creates the bootstrap admin key only when it finds no record of it and no ADMIN key record. A stored
record is final while the cluster has it: a key that was revoked or has expired stays so, and no new bootstrap admin
key is created beside it. After a whole-cluster restart that brings no record back, **the same key is created again,
valid as `ADMIN`**, unless the cluster secret was changed. A restore of a backup taken before the revocation brings
the key back as valid too. When the stored records include no valid ADMIN key, a node logs one `WARN`, the first time
it becomes leader after its start, that names the way back: a key with role ADMIN in the configuration file of
**every node**, brought in by replacing the nodes one at a time (call with a `replacement` id and start each new node
yourself) or by a whole-cluster restart with a restore. The steps, and what happens while only some nodes have the
entry, are in
[backup-recovery.md](../operators/runbooks/backup-recovery.md#when-no-stored-admin-key-is-valid).

`[verified: EmberConfigAdminKeyRecoveryTest, for new nodes that have the entry and for the whole-cluster restart;
the replacement id call: read from the code]`

**Clients that act on this listing must filter on `source`.** `aether cluster rotate-key` does:
it considers only `cluster` records, because a `config` record cannot be retired here. A record
with no `source` field comes from an older node and is treated as `cluster`.

### POST /api/v1/cluster/keys/revoke/{id}

Revoke an API key. The key remains valid during its grace period, but never past its `expiresAt`. Validity is computed
from the stored record, and a revocation takes the earlier of the end in the record it reads and the requested end. A
repeated revocation keeps the first `revokedAt` of the record it reads, and `gracePeriodMs` is counted from there, so
it can differ from the grace period the request asked for. The answer carries the stored `gracePeriodMs`.

The store refuses a revocation that would move the end of validity later than the record held, so a revocation decided
on a copy that is behind does not replace a newer record. When it is refused and the record held is no longer
`ACTIVE`, the answer reports that record's `status` and `gracePeriodMs`, and no audit entry is written. When the record
still reads `ACTIVE`, the answer is `409 Conflict`: the key was not revoked.

**RBAC:** ADMIN

**Only `source: "cluster"` keys can be revoked here.** Revocation commits a `REVOKED` record
through consensus, which works because the cluster key store is that key's authority. A key
declared in a node's configuration file is refused, with a message naming the file: the file is its
authority, the node cannot rewrite an operator's file, and the config validator is consulted before
the cluster key store — so a tombstone would sit in the store while the key kept authenticating.
Reporting success there would tell an operator a live credential was dead.

To retire a `config` key, remove its `[app-http.api-keys.<key>]` table (or its `AETHER_API_KEYS`
entry) from the node configuration and roll the change out by replacing the node
(`POST /api/v1/nodes/replace/{id}`): a node id never returns, so restarting the node in place is not
a supported way to apply it.

**Request:**
```json
{
  "immediate": false,
  "gracePeriodMs": 300000
}
```

Both fields are required; `gracePeriodMs` is ignored when `immediate` is `true`.

**Response:**
```json
{
  "status": "revoked",
  "keyId": "ak_1a2b3c4d",
  "gracePeriodMs": 300000
}
```

### POST /api/v1/cluster/gossip-key/rotate

Rotate the SWIM gossip encryption key in place (#683). The leader generates 32 bytes of fresh key
material and writes one `GossipKeyRotationKey` record through consensus: `currentKeyId` is the previous
id plus one, and the previous key rides along so nodes mid-rotation keep decrypting each other. Every
running node applies it through its existing `GossipKeyRotationHandler`. The response carries ids only
— the key is never returned or logged. The write is version-fenced and confirmed: a rotation that loses
a race against a concurrent one is reported as a failure, never as a success for a write that did not
land.

**Consequences an operator must accept before invoking this — see SECURITY.md:**

1. The key material is stored in the consensus log and its snapshots, readable by any KV reader.
2. **The first rotation has no decrypt overlap.** With no prior record there is no previous key to
   carry, so the emergency rotation — the one that runs during an actual leak response — replaces the
   boot key outright. Only rotations from the second onward are seamless.
3. **A node that boots after a rotation is out of step with the cluster's gossip until it replays the
   rotation record.** It holds only the `cluster_secret`-derived key, which the cluster no longer
   accepts, so its gossip is rejected in both directions. It dials the cores it was configured with itself, forms quorum
   and receives the record by consensus replay, so this normally takes seconds (about one second on an
   in-JVM cluster; not measured on a multi-host cluster, #1200). Auto-heal replacements and scale-up
   nodes are included.

   **If a node does not catch up, check the SEED nodes, not the new node.** The seeds raise the
   operator event `gossip-key-unknown-from-peer` (subject: the sender's address) and log
   `Failed to decrypt gossip from <address>`; `gossip-key-peer-decrypted` closes the event when that
   sender's gossip decrypts. A **restarted existing member** that never catches up refuses to boot
   with a `FATAL` line naming gossip-key divergence.
4. **Rotation protects only against a leaked gossip key.** Admission is `cluster_secret`-derived
   mutual TLS: a holder of `cluster_secret` still joins and replays the record (#2474).

**RBAC:** ADMIN (exact route; an appended path segment is 404, never a weaker permission) · **Routing:** LEADER

**Response:**
```json
{
  "currentKeyId": 2,
  "previousKeyId": 1,
  "rotatedAt": 1757800000000
}
```

### POST /api/v1/backup/declare-genesis

Make this cluster's state the KV backup head in place of a backup of ANOTHER lineage (#1532). The
leader raises its committed cluster incarnation to `max(its own, the head's) + 1` — never backwards
(`ClusterIncarnationKey`, lineage unchanged) — then commits a declaration naming exactly that lineage and incarnation (`declared-lineage.txt`)
beside the backup and pushes it; the next change-triggered flush then supersedes the head as a
fast-forward, and the old lineage stays in git history. The declaration is the only way the backup's
lineage changes: a head of another lineage is otherwise gated whatever the incarnations. The incarnation
write is a leader transaction witnessed on the incarnation the leader read, so a concurrent restore or
declaration makes it refuse (`NOT_COMMITTED`) rather than be overwritten. Re-running after a failed push
publishes the declaration already committed locally, without moving the incarnation again.

**Refusals:**

| Status | When |
|---|---|
| 409 `SameLineage` | The head already belongs to this cluster's lineage — nothing to supersede |
| 409 `RemoteIsNewer` | The head is this cluster's lineage and AHEAD of it — restore it instead |
| 409 `NOTHING_TO_SUPERSEDE` | The backup is empty — the first flush establishes this cluster's lineage |
| 409 `NOT_COMMITTED` | A concurrent write won; re-read and retry |
| 503 `DeclarationNotPublished` | The incarnation committed but the declaration did not reach the backup; re-run the command |
| 409 `BACKUP_NOT_ENABLED` | `[backup]` is not enabled with a path on this node |
| 503 `NOT_LEADER` / `NO_INCARNATION` / `HeadUnreadable` | Retry against the leader, after genesis, or once the head is reachable and readable |

**RBAC:** ADMIN (exact route) · **Routing:** LEADER

**Response:**
```json
{
  "lineageId": "01K4ZT9Q6W3X8Y2B7C5D1E0F9G",
  "incarnation": 4,
  "supersededLineageId": "01K4ZS0000000000000000OLD0",
  "supersededIncarnation": 3
}
```

### GET /api/v1/cluster/keys/audit

List API key audit trail (create, rotate, revoke, expire events), newest first.

**Bound (#3528):** the audit keeps the newest **1000 entries per key** (counted per `keyId`, ordered by `timestamp`); the response never holds more than 1000 entries for one key plus the entries written since the last sweep. The cluster leader's 60-second key sweep removes the older entries through a consensus batch (at most 1000 removals per sweep), so every node drops the same entries and no node prunes its own store. The bound is enforced once per sweep, not at each write: between two sweeps a key can hold its 1000 plus the writes of that period. A backup taken before this bound can hold more than 1000 entries for a key; restoring it succeeds unchanged, and the leader's sweeps trim it afterwards (a key far over the bound takes several sweeps). Nothing needs to be done by the operator. `[mechanism: leader sweep submits KVCommand.Remove batches through consensus; unit-tested over three simulated stores, not multi-node failure-injection verified: aether/node ApiKeyAuditRetentionTest]`

**RBAC:** ADMIN

**Response:**
```json
{
  "entries": [
    {
      "keyId": "ak_1a2b3c4d",
      "action": "CREATED",
      "timestamp": 1712000000000,
      "operatorHint": "bootstrap"
    }
  ]
}
```

---

## Topology

### GET /api/v1/slices/topology

Get the cluster-wide topology graph showing data flow between endpoints, slices, resources, and pub-sub topics. Nodes are grouped per-slice with `sliceArtifact` for swim-lane layout. Topic connectors carry `topicConfig` for cross-slice pub-sub matching.

The graph preserves route declaration order from TOML configuration files.

**Response:**
```json
{
  "nodes": [
    {
      "id": "endpoint:GET:/api/shorten",
      "type": "ENDPOINT",
      "label": "GET /api/shorten",
      "sliceArtifact": "org.example:url-shortener:1.0.0"
    },
    {
      "id": "slice:org.example:url-shortener:1.0.0",
      "type": "SLICE",
      "label": "UrlShortener",
      "sliceArtifact": "org.example:url-shortener:1.0.0"
    },
    {
      "id": "topic-pub:org.example:url-shortener:1.0.0:org.example.url-shortener:click-events:1.0.0",
      "type": "TOPIC_PUB",
      "label": "org.example.url-shortener:click-events:1.0.0",
      "sliceArtifact": "org.example:url-shortener:1.0.0"
    },
    {
      "id": "topic-sub:org.example:analytics:1.0.0:org.example.url-shortener:click-events:1.0.0",
      "type": "TOPIC_SUB",
      "label": "org.example.url-shortener:click-events:1.0.0",
      "sliceArtifact": "org.example:analytics:1.0.0"
    }
  ],
  "edges": [
    {
      "from": "endpoint:GET:/api/shorten",
      "to": "slice:org.example:url-shortener:1.0.0",
      "style": "SOLID",
      "topicConfig": ""
    },
    {
      "from": "topic-pub:org.example:url-shortener:1.0.0:org.example.url-shortener:click-events:1.0.0",
      "to": "topic-sub:org.example:analytics:1.0.0:org.example.url-shortener:click-events:1.0.0",
      "style": "DOTTED",
      "topicConfig": "org.example.url-shortener:click-events:1.0.0"
    }
  ]
}
```

**Node types:** `ENDPOINT`, `SLICE`, `TOPIC_PUB`, `TOPIC_SUB`, `RESOURCE`

**Edge styles:**
- `SOLID` — direct intra-slice connections (endpoint→slice, slice→resource) and slice-to-slice dependencies
- `DOTTED` — cross-slice pub-sub topic connectors (topic-pub→topic-sub)

**Node ID formats:**
- Endpoints: `endpoint:{method}:{path}`
- Slices: `slice:{artifact}`
- Resources: `resource:{artifact}:{type}:{config}` (per-slice)
- Topic publishers: `topic-pub:{artifact}:{namespace}:{topic}:{version}` (per-slice)
- Topic subscribers: `topic-sub:{artifact}:{namespace}:{topic}:{version}` (per-slice)

**Topic addressing:** Pub/sub topics are identified by their resolved canonical
`namespace:topic:version` address (the same `ResourceAddress` model used by streams — see
[Stream Namespaces](#stream-namespaces)). A bare/legacy topic declaration (`order-events`) has its
namespace derived from the publishing slice's blueprint Maven coordinates (`groupId.artifactId`) and
its version defaulted to `1.0.0`; an explicitly-namespaced declaration is used verbatim. The
`namespace`/`label`/`topicConfig` values therefore carry the fully-qualified address, so a bare
publisher and an explicitly-namespaced subscriber of the same logical topic resolve to the same
address and connect. The `system` namespace is reserved for framework-internal topics.

**Cross-slice matching:** Publishers and subscribers whose resolved `namespace:topic:version`
addresses are equal are connected many-to-many via DOTTED edges. The `topicConfig` field on these
edges contains the matching canonical address.

---

## Artifact Repository

### GET /repository/info/{groupPath}/{artifactId}/{version}

Get artifact metadata including size, checksums, and deployment status.

**Example:**
```bash
curl http://localhost:8080/repository/info/org/example/my-slice/1.0.0
```

**Response:**
```json
{
  "artifact": "org.example:my-slice:1.0.0",
  "size": 1048576,
  "chunkCount": 16,
  "md5": "d41d8cd98f00b204e9800998ecf8427e",
  "sha1": "da39a3ee5e6b4b0d3255bfef95601890afd80709",
  "deployedAt": 1704067200000,
  "isDeployed": true
}
```

### GET /repository/artifacts

**Not implemented — returns HTTP 501.** The route is registered, but artifacts are content-addressed in the DHT, which
exposes no scan primitive, so a repository-wide listing needs an index that does not exist yet (tracked by #527).
Use `GET /repository/{groupPath}/{artifactId}/maven-metadata.xml` (`aether artifacts versions <group:artifact>`) to list
the versions of a known artifact, `GET /repository/info/{groupPath}/{artifactId}/{version}` for one artifact, and
`GET /api/v1/artifacts/metrics` for repository totals. A group id that begins with `artifacts.` is unaffected: only the
exact path `/repository/artifacts` is refused.

### GET /repository/{groupPath}/{artifactId}/{version}/{filename}

Download an artifact file from the repository.

**Content-Type**: Determined dynamically by file extension.

CLI: `aether artifacts get <group:artifact:version> [--out=<file>] [--file=<filename>]`
streams the response bytes to stdout (default) or to the `--out` file. The
`--file` option overrides the default `<artifactId>-<version>.jar` filename
segment.

### PUT /repository/{groupPath}/{artifactId}/{version}/{filename}

Upload an artifact file to the repository. Maximum upload size: 64 MB.

**Content-Type**: Binary content (e.g., `application/java-archive`).

**Write-once and idempotent (#1778)**: a coordinate is written once. Both a fresh upload and an upload of
IDENTICAL content (size, MD5, SHA-1 and SHA-256 all match) return HTTP 200 OK with a JSON body; clients distinguish the two
via the `status` field. An upload that differs from the stored content is refused with `409 Conflict` naming the
what differs between the stored and the offered content: size and each digest (the stored content is kept); a `-SNAPSHOT` version is refused with `400` (SNAPSHOTs stay
available through the Local repository); an upload to an archived version is refused with `409`. A transient DHT
failure answers `503` with `Retry-After`; a failed existence check never deploys.

Fresh upload response:

```json
{
  "status": "uploaded",
  "coords": "org.example:my-slice:1.0.0",
  "size": 524288,
  "md5": "...",
  "sha1": "..."
}
```

Duplicate upload response (identical content already in store; size/md5/sha1 come from the
persisted metadata, and nothing is uploaded):

```json
{
  "status": "already-present",
  "coords": "org.example:my-slice:1.0.0",
  "size": 524288,
  "md5": "...",
  "sha1": "..."
}
```

The refusals above (`400`, `409`) and `503`/`500` carry the reason as `text/plain`.

### POST /repository/{groupPath}/{artifactId}/{version}/{filename}

Alternative upload method (same behavior as PUT).

### DELETE /repository/{groupPath}/{artifactId}/{version}

Archives the version (#1778): its files stop resolving and the version leaves the versions list, but every key is
kept, so "absent" still means "never written". Requires OPERATOR or ADMIN (as a push does). Allowed once the version
has been stored for at least the minimum retention period (default 7 days, `artifact_archive_retention` in `[slice]`).

| Status | Meaning |
|--------|---------|
| `200` | `{"status":"archived","coords":"org.example:my-slice:1.0.0"}`; archiving an archived version is a no-op |
| `404` | nothing was ever stored for the version |
| `409` | stored for less than the retention period |
| `503` | transient DHT failure; retry |

CLI: `aether artifacts archive <group:artifact:version>` (`delete` is accepted as an alias). A `GET` of a file of an
archived version answers `410 Gone`; `404` stays "never written".

### GET /repository/{groupPath}/{artifactId}/maven-metadata.xml

Get Maven metadata XML for an artifact. Rendered from the artifact's versions set in the consensus KV plane: the versions that are stored and not archived; `404` when there are none.

**Content-Type**: `application/xml`

---

## WebSocket Endpoints

### WS /ws/status

Real-time cluster status streaming via WebSocket. Pushes periodic JSON snapshots containing uptime, node metrics, slices, and cluster info.

**Message Format:**
```json
{
  "uptimeSeconds": 123456,
  "nodeMetrics": [
    {
      "nodeId": "node-1",
      "isLeader": true,
      "cpuUsage": 0.45,
      "heapUsedMb": 256,
      "heapMaxMb": 512
    }
  ],
  "slices": [
    {
      "artifact": "org.example:my-slice:1.0.0",
      "state": "ACTIVE",
      "instances": [
        {"nodeId": "node-1", "state": "ACTIVE"}
      ]
    }
  ],
  "cluster": {
    "nodes": [
      {"id": "node-1", "isLeader": true}
    ],
    "leaderId": "node-1",
    "nodeCount": 3
  }
}
```

### WS /ws/events

Real-time cluster event streaming via WebSocket. Pushes only new events since the last broadcast (1-second interval). No data is sent when there are no new events.

**Connection:**
```javascript
const ws = new WebSocket('ws://localhost:8080/ws/events');
ws.onmessage = (event) => {
  const events = JSON.parse(event.data);
  events.forEach(e => console.log(`[${e.severity}] ${e.type}: ${e.summary}`));
};
```

**Message Format:**
```json
[
  {
    "timestamp": "2024-01-15T10:30:00Z",
    "type": "NODE_JOINED",
    "severity": "INFO",
    "summary": "Node node-2 joined cluster (now 3 nodes)",
    "details": {
      "nodeId": "node-2",
      "clusterSize": "3"
    }
  }
]
```

Messages are only sent when new events have occurred since the previous broadcast. Each message is a JSON array of `ClusterEvent` objects.

## WebSocket Authentication

When API keys are configured, WebSocket connections require first-message authentication:

1. Client connects to WebSocket endpoint
2. Server sends: `{"type":"AUTH_REQUIRED"}`
3. Client sends: `{"type":"AUTH","apiKey":"your-api-key"}`
4. Server responds: `{"type":"AUTH_SUCCESS"}` or `{"type":"AUTH_FAILED","reason":"..."}`

If not authenticated within 5 seconds, the connection is closed.

With `security_mode = "api-key"` (the default) and no key configured, the feeds are fail-closed: only the cluster bootstrap admin key authenticates. Connections are authorized immediately only under an explicit `security_mode = "none"`, which leaves the whole management plane open.

---

## Worker Pools

### GET /api/v1/workers

List worker nodes across all communities, read from committed consensus state (the governor
announcements written by each community's `GovernorAnnouncer`). One row per worker; a worker that is
also its community's governor is flagged with `isGovernor`. Members of dissolved communities are
omitted. Rows are ordered by community, then node id.

This is the per-worker projection of the same announcements that `/api/v1/cluster/governors` projects
per-community.

**Response:**
```json
{
  "workers": [
    {
      "nodeId": "governor-1",
      "community": "east",
      "governorId": "governor-1",
      "isGovernor": true,
      "communityTerm": 7,
      "announcedAt": 1700000000000
    },
    {
      "nodeId": "worker-a",
      "community": "east",
      "governorId": "governor-1",
      "isGovernor": false,
      "communityTerm": 7,
      "announcedAt": 1700000000000
    }
  ]
}
```

A cluster running no workers returns `{"workers":[]}`.

### GET /api/v1/workers/health

**Not implemented — returns HTTP 501.** Workers publish only their community roster to consensus
(`GovernorAnnouncementValue`); no per-worker health fact is replicated, so the leader has nothing to
report. Use `GET /api/v1/workers` for the roster and `GET /api/v1/cluster/membership` for per-node SWIM
state. The corresponding `aether workers health` CLI subcommand was removed in #525.

### GET /api/v1/workers/endpoints

**Not implemented — returns HTTP 501.** Only the *governor's* `tcpAddress` is recorded in consensus,
never per-worker endpoints, so a cluster-wide worker endpoint table cannot be assembled. Use
`GET /api/v1/routes` for the cluster HTTP route table. The corresponding `aether workers endpoints` CLI
subcommand was removed in #525.

---

<!-- Canary and blue-green deployment endpoints are now unified under /api/v1/deploy above. -->

---

## Endpoint Summary

Every route below is served under the `/api/v1/v1` prefix (landed 2026-08-28, #300), composed at one
site by `ManagementRoute`'s `API_BASE` constant [mechanism:
`aether/aether-management-api/.../route/ManagementRoute.java`; design:
[`management-api-versioning-spec.md`](../specs/management-api-versioning-spec.md) §2.1]. Three
surfaces are deliberately unversioned carve-outs and stay bare: the health probes
(`/health/live`, `/health/ready` — spec §2.2), the artifact-repository routes (`/repository/**` —
spec §2.2), and the WebSocket endpoints (`/ws/*`, likewise outside the `ManagementRoute` enum). The Stream Management
and Stream Namespaces sections below are intentionally not covered by this note or this table — a
separate, still in-flight consolidation effort (spec §3.2–§3.3) owns that surface; see
[`versioning-and-compatibility.md`](versioning-and-compatibility.md) for status.

| Method | Path | Section |
|--------|------|---------|
| GET | `/health/live` | Health Probes |
| GET | `/health/live/{id}` | Health Probes |
| GET | `/health/ready` | Health Probes |
| GET | `/health/ready/{id}` | Health Probes |
| GET | `/api/v1/nodes/status` | Cluster Status |
| GET | `/api/v1/health` | Cluster Status |
| GET | `/api/v1/nodes` | Cluster Status |
| GET | `/api/v1/events` | Cluster Status |
| GET | `/api/v1/slices` | Slice Management (cluster-wide) |
| GET | `/api/v1/nodes/slices` | Slice Management (per-node) |
| GET | `/api/v1/slices/status` | Slice Management |
| GET | `/api/v1/slices/config/{id}` | Slice Management |
| GET | `/api/v1/nodes/routes` | Slice Management (per-node) |
| GET | `/api/v1/nodes/routes/{id}` | Slice Management (per-node) |
| GET | `/api/v1/routes` | Slice Management (cluster-wide) |
| POST | `/api/v1/scale` | Slice Management |
| POST | `/api/v1/blueprints` | Blueprint Management |
| GET | `/api/v1/blueprints` | Blueprint Management |
| GET | `/api/v1/blueprints/{id}` | Blueprint Management |
| GET | `/api/v1/blueprints/{id}/status` | Blueprint Management |
| DELETE | `/api/v1/blueprints/{id}` | Blueprint Management |
| POST | `/api/v1/blueprints/deploy` | Blueprint Management |
| POST | `/api/v1/blueprints/publish` | Blueprint Management |
| POST | `/api/v1/blueprints/validate` | Blueprint Management |
| GET | `/api/v1/metrics` | Metrics |
| GET | `/api/v1/metrics/comprehensive` | Metrics |
| GET | `/api/v1/metrics/derived` | Metrics |
| GET | `/api/v1/metrics/prometheus` | Metrics |
| GET | `/api/v1/metrics/transport` | Metrics |
| GET | `/api/v1/metrics/history` | Metrics |
| GET | `/api/v1/metrics/timeouts` | Metrics |
| POST | `/api/v1/metrics/backfill` | Metrics (dev-mode only) |
| GET | `/api/v1/nodes/metrics` | Metrics |
| GET | `/api/v1/nodes/metrics/{id}` | Metrics |
| GET | `/api/v1/artifacts/metrics` | Metrics |
| GET | `/api/v1/invocations/metrics` | Metrics |
| GET | `/api/v1/invocations/metrics/slow` | Metrics |
| GET | `/api/v1/invocations/metrics/strategy` | Metrics |
| POST | `/api/v1/invocations/metrics/strategy` | Metrics |
| GET | `/api/v1/controller/config` | Controller |
| POST | `/api/v1/controller/config` | Controller |
| GET | `/api/v1/controller/status` | Controller |
| GET | `/api/v1/controller/decisions` | Controller |
| POST | `/api/v1/controller/evaluate` | Controller |
| GET | `/api/v1/alerts` | Alert Management |
| GET | `/api/v1/alerts/active` | Alert Management |
| GET | `/api/v1/alerts/history` | Alert Management |
| GET | `/api/v1/thresholds` | Threshold Configuration |
| POST | `/api/v1/thresholds` | Threshold Configuration |
| DELETE | `/api/v1/thresholds/{metric}` | Threshold Configuration |
| GET | `/api/v1/traces` | Traces |
| GET | `/api/v1/traces/{id}` | Traces |
| GET | `/api/v1/traces/stats` | Traces |
| GET | `/api/v1/observability/depth` | Observability Depth |
| POST | `/api/v1/observability/depth` | Observability Depth |
| DELETE | `/api/v1/observability/depth/{artifact}/{method}` | Observability Depth |
| GET | `/api/v1/observability/config` | Observability Config |
| GET | `/api/v1/observability/config/{artifactBase}/{methodName}` | Observability Config |
| POST | `/api/v1/observability/config` | Observability Config |
| DELETE | `/api/v1/observability/config/{artifactBase}/{methodName}` | Observability Config |
| GET | `/api/v1/dht/replication-map` | DHT |
| GET | `/api/v1/storage` | Storage (per-node) |
| GET | `/api/v1/storage/{name}` | Storage (per-node) |
| GET | `/api/v1/storage/retention` | Storage (per-node) |
| POST | `/api/v1/storage/snapshot/{name}` | Storage |
| GET | `/api/v1/cluster/storage` | Storage (cluster-wide) |
| GET | `/api/v1/cluster/storage/{name}` | Storage (cluster-wide) |
| GET | `/api/v1/entity/checkpoints` | Durable Entities (per-node) |
| GET | `/api/v1/entity/keyspaces` | Durable Entities |
| GET | `/api/v1/topics/{namespace}/{topic}/{version}/groups` | Durable Topics (per-node) |
| POST | `/api/v1/topics/{namespace}/{topic}/{version}/rebuild/{group}` | Durable Topics (per-node) |
| GET | `/api/v1/logging/levels` | Log Level Management |
| POST | `/api/v1/logging/levels` | Log Level Management |
| DELETE | `/api/v1/logging/levels/{logger}` | Log Level Management |
| GET | `/api/v1/config` | Dynamic Configuration |
| GET | `/api/v1/config/overrides` | Dynamic Configuration |
| POST | `/api/v1/config` | Dynamic Configuration |
| DELETE | `/api/v1/config/{key}` | Dynamic Configuration |
| DELETE | `/api/v1/config/nodes/{id}/{key}` | Dynamic Configuration |
| GET | `/api/v1/deploy` | Deployments |
| GET | `/api/v1/deploy/{id}` | Deployments |
| POST | `/api/v1/deploy` | Deployments |
| POST | `/api/v1/deploy/promote/{id}` | Deployments |
| POST | `/api/v1/deploy/rollback/{id}` | Deployments |
| POST | `/api/v1/deploy/complete/{id}` | Deployments |
<!-- Rolling update endpoints replaced by unified /api/v1/deploy above -->
| GET | `/api/v1/slices/topology` | Topology |
| GET | `/repository/info/{group}/{artifact}/{version}` | Artifact Repository |
| GET | `/repository/{group}/{artifact}/{version}/{file}` | Artifact Repository |
| PUT | `/repository/{group}/{artifact}/{version}/{file}` | Artifact Repository |
| POST | `/repository/{group}/{artifact}/{version}/{file}` | Artifact Repository |
| WS | `/ws/status` | WebSocket |
| WS | `/ws/events` | WebSocket |

| GET | `/api/v1/nodes/lifecycle` | Node Lifecycle |
| GET | `/api/v1/nodes/lifecycle/{id}` | Node Lifecycle |
| POST | `/api/v1/nodes/drain/{id}` | Node Lifecycle |
| POST | `/api/v1/nodes/shutdown/{id}` | Node Lifecycle |
| POST | `/api/v1/nodes/replace/{id}` | Node Lifecycle |
| GET | `/api/v1/nodes/replacements` | Node Lifecycle |
| POST | `/api/v1/nodes/replacements/settle/{id}` | Node Lifecycle |
| GET | `/api/v1/upgrade/status` | Node Lifecycle |
| POST | `/api/v1/upgrade/pause` | Node Lifecycle |
| POST | `/api/v1/upgrade/resume` | Node Lifecycle |
| POST | `/api/v1/upgrade/abort` | Node Lifecycle |
| POST | `/api/v1/nodes/unconfirmed/clear/{id}` | Node Lifecycle |
| POST | `/api/v1/nodes/drain-attest/{id}` | Node Lifecycle |
| GET | `/api/v1/scheduled-tasks` | Scheduled Tasks |
| GET | `/api/v1/scheduled-tasks/{section}` | Scheduled Tasks |
| POST | `/api/v1/scheduled-tasks/pause/{section}/{artifact}/{methodName}` | Scheduled Tasks |
| POST | `/api/v1/scheduled-tasks/resume/{section}/{artifact}/{methodName}` | Scheduled Tasks |
| POST | `/api/v1/scheduled-tasks/trigger/{section}/{artifact}/{methodName}` | Scheduled Tasks |
| GET | `/api/v1/scheduled-tasks/state/{section}/{artifact}/{methodName}` | Scheduled Tasks |
| POST | `/api/v1/scheduled-tasks/inject` | Scheduled Tasks (dev-mode only) |
| GET | `/api/v1/scheduled-tasks/executions-by-node/{section}/{artifact}/{methodName}` | Scheduled Tasks |
| POST | `/api/v1/certificates/configure-short-validity` | Certificates (dev-mode only) |
| GET | `/api/v1/workers` | Worker Pools |
| GET | `/api/v1/workers/health` | Worker Pools (501 — not implemented) |
| GET | `/api/v1/workers/endpoints` | Worker Pools (501 — not implemented) |
| POST | `/api/v1/cluster/migrate` | Cluster Migration (501 — not implemented) |
| POST | `/api/v1/cluster/migrate/plan` | Cluster Migration (501 — not implemented) |

---

## Node Lifecycle

Observe node membership/readiness and drive graceful operations (drain, shutdown, activation).

Node membership is presence-derived (SWIM/QUIC via NTT); node readiness/drain is heartbeat-reported and leader-cached. This state is **never** stored in or committed to the KV-Store. See `aether/docs/specs/membership-architecture-v2-spec.md`.

**Readiness values (heartbeat-reported):** `SYNCING`, `READY`, `DRAINING`. A node that is no longer present (SWIM/QUIC) simply disappears from the membership view — there is no terminal KV state.

### GET /api/v1/nodes/inflight

Number of requests this node's in-flight tracker is currently counting (the tracker the drain gate closes and
waits on). **Routing:** LOCAL on the bare form; `GET /api/v1/nodes/inflight/{id}` is forwarded to node `{id}`.
**Auth:** VIEWER.

**Response:**
```json
{"count": 3}
```

### GET /api/v1/nodes/lifecycle

Get membership + readiness for all nodes.

**Routing:** LEADER — the readiness view is leader-cached from the heartbeat, so a request received by a follower is forwarded to the current leader.

**Query parameters:**

| Name | Type | Required | Description |
|------|------|----------|-------------|
| `state` | string | no | Case-insensitive readiness value (e.g. `READY`, `DRAINING`), or a `+`-separated union (e.g. `READY+SYNCING`). When present, the response is filtered to entries whose `state` is a member of the set. Omit for the unfiltered list. An empty filter (`+` alone) matches no entry. |

**Examples:**
- `GET /api/v1/nodes/lifecycle?state=READY` — only nodes currently `READY`.
- `GET /api/v1/nodes/lifecycle?state=READY+SYNCING` — nodes whose readiness is `READY` or `SYNCING`.

The `state` value is node-authoritative and heartbeat-reported (`NodeReportedState`); it is never read from the KV-Store.

**Response:**
```json
[
  {
    "nodeId": "node-1",
    "state": "READY",
    "updatedAt": 0,
    "version": "1.0.0"
  },
  {
    "nodeId": "node-2",
    "state": "DRAINING",
    "updatedAt": 0,
    "version": "1.0.0"
  }
]
```

`version` (#1543 part C) is the software version the node advertises in its `version` label, so an upgrade can be checked against what nodes actually run. It is empty when the answering node holds no label for that peer: the label rides the SWIM ANNOUNCE and the QUIC Hello, not the steady-state gossip, so a peer learned only from gossip, or a node built before the label existed, shows `""`. Empty means unknown, not "old".

### GET /api/v1/nodes/lifecycle/{id}

Get membership + readiness for a specific node.

**Response:**
```json
{
  "nodeId": "node-1",
  "state": "READY",
  "updatedAt": 0,
  "version": "1.0.0"
}
```

### POST /api/v1/nodes/drain/{id}

Begin draining a node. The leader delivers a `DRAIN` command on the leader↔node heartbeat; the node self-drains (finishes in-flight requests) and reports `DRAINING` on its heartbeat. The CDM evacuates slices respecting the disruption budget. No node-state KV write happens on this path.

**Disruption-budget guard — core-scoped, workers bypass entirely.** Workers carry no consensus weight, so the guard applies only to CORE targets: draining a core is refused with `409 Conflict` when it would leave fewer than `coreCount / 2 + 1` core-scoped nodes operational, where `coreCount` and the post-drain count are both computed from `MembershipFsm.coreCountedMembers()` (never from raw presence, which would count workers alongside cores). A **worker** target bypasses this guard entirely rather than being checked against a narrowed worker-only threshold — there is no worker-capacity floor. If operational continuity for workers is ever needed, that is a distinct feature with its own semantics, not an implicit side effect of the core-quorum guard.
`[mechanism: role resolved via MembershipFsm.memberDescriptor + ActivationDirective override (label-first, directive-overrides), quorum arithmetic in DrainLedgerTransitions.admit (budgetHolds), judged in the ledger writer against the open entries; the role rule is DrainRoster.roleOf]`

When no installed voter authority is available, a core target is refused with `409 Conflict` like any other budget refusal (no voter majority exists to keep); this was a `503` before the budget moved into the drain ledger (#3413 P11a B5).

Which guard applied — and why — is always visible in `message`, both on success and (implicitly, via `detail`) on rejection, rather than left for the operator to infer from silence:
- `"...admitted by the drain ledger: disruption budget and slice floor held"` — the drain ledger's one admission judged the request (the budget for a core target, which a worker target bypasses; the slice floor unless `force`) against its open entries and accepted it. The note no longer carries the counts (`available`, `min`): the ledger answers with a refusal or an acceptance, and a refusal names its numbers in `detail`.

**Recovery when a core drain is rejected:** wait for an in-flight core drain to finish departing (it stops counting once membership no longer reports it), or grow core capacity, then retry. There is no override flag for this guard — `force` (below) overrides only the slice floor.

**Slice `minAvailable` floor (#1720).** Independently of the budget above, and for workers as well as cores (slices run on workers), a drain is refused with `409 Conflict` when it would leave a slice the target hosts below its `minAvailable` ACTIVE instances on the remaining nodes. The remaining nodes are the cluster's counted members minus the leader's pending drains minus the target, the same rule the automatic drain (leader reconciler) applies. The refusal names every such slice and its counts. Admission is serialised against concurrent operator drains by the drain ledger's one admission (`DrainLedgerTransitions.admit`, applied in ledger order on every replica), so two requests cannot both pass against one pending-drains snapshot, whichever leader issued them: the later in ledger order is refused with the slice-floor `409`. Add the query parameter `force=true` (`aether nodes drain <id> --override-floor`) to override: the drain is admitted and an `OPERATOR_WARNING` event with code `slice-floor-breached-by-force` (subject: the node, message: each breached slice and its counts) is raised, so a forced breach is never silent. A REFUSED drain raises `slice-floor-drain-refused` once per target (on entering refusal), and the next admission of that target, or its leaving the membership, raises its recovery event `slice-floor-drain-admitted` (severity `INFO`). Across a leader change the new leader reads the open refusal from the retained cluster event log before it raises either event: there is one refusal event and one recovery event while the refusal is still in the retained log and was delivered before the new leader reads `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberSliceFloorEventsTest.java]`. If it was lost, evicted or not yet delivered, the recovery is missing or the refusal is reported twice; if the log cannot be read, the drain proceeds, no recovery event is raised and the leader logs `Cannot read from the cluster event log`; a target that leaves before the new leader has taken over keeps its refusal open `[design intent — unverified]`. A refusal left open in the feed needs no operator action on the node: whether a drain is admitted is judged from committed state on every request, so check the target with `aether nodes` and repeat the drain if it is still wanted. `aether cluster destroy` passes `force` on every drain and shutdown, because destroying a cluster takes every slice below its floor by definition.

**A target absent from the readiness view (#2054).** The drain reads the target's reported state from the readiness view, which can lack a live node (right after formation or a leader election, after a transient disconnect, or after missed heartbeats). A target that membership still tracks and has not seen depart answers `503 Service Unavailable` with `detail` `readiness of <id> is unknown: it is a member that has not departed (leaderId=..., leaderAddress=...)`: nothing was queued, retry. `404 Not Found` is reserved for a departed or unknown node. The per-node lifecycle GET applies the same rule to a member absent from the leader's view.
`[mechanism: NodeLifecycleRoutes.absentFromReadinessView, shared by the lifecycle GET and the drain POST; verified: aether/node/src/test/java/org/pragmatica/aether/api/routes/NodeLifecycleRoutesDepartureVerdictTest.java]`

**The current leader is not drained (#3348).** A drain whose target is the current leader, or the node that is handling the request, is refused with `409 Conflict`. Every request for this route is forwarded to the node the receiver believes is the leader, so the handling node is the leader or a node just elected that has not yet applied its own election; both are refused. The decision uses only state the node holds, runs before any readiness lookup, budget read or dispatch, and nothing is commanded. The product has no leadership step-down command: stop the leader's process from outside the cluster (the service manager or the container runtime), the cluster elects another leader, then drain the node once it is no longer the leader. `shutdown` of the leader is refused the same way (see `POST /api/v1/nodes/shutdown/{id}`). When no leader is known and the target is another node, the leader rule does not apply and the target is answered as any target is (with no reported state, by the rule of the #2054 paragraph above: `503` readiness unknown or `404 Node lifecycle not found`).

**Response (target is the current leader, 409 Conflict):**
```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Cannot drain node node-1: it is the current leader or the node handling this request, and such a node is not drained. Move leadership first: stop this node's process from outside the cluster (the service manager or the container runtime) so the cluster elects another leader, then drain this node once it is no longer the leader. `aether nodes shutdown` is refused for the leader too."
}
```

**Response (slice floor, 409 Conflict):**
```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Cannot drain node node-2: it would leave org.example:orders:1.0.0 with 1 ACTIVE instance(s), below its minAvailable 2. Re-run with force=true to override, which takes the slice below its floor."
}
```

**Response (success):**
```json
{
  "success": true,
  "nodeId": "node-1",
  "state": "DRAINING",
  "message": "Drain command enqueued; target will self-drain via heartbeat DRAIN command (admitted by the drain ledger: disruption budget and slice floor held)"
}
```

**Response (worker target — guard bypassed):**
```json
{
  "success": true,
  "nodeId": "worker-2",
  "state": "DRAINING",
  "message": "Drain command enqueued; target will self-drain via heartbeat DRAIN command (admitted by the drain ledger: disruption budget and slice floor held)"
}
```

**Response (core target — budget exceeded, 409 Conflict):** the `type` is part of the contract: `aether cluster destroy` recognises this refusal by it, while the wording of `detail` may change.
```json
{
  "type": "urn:pragmatica:problem:refusal.budget-not-held",
  "title": "Conflict",
  "status": 409,
  "detail": "Disruption budget exceeded: draining node-3 would leave less than a voter majority of cores (role=core; worker drains bypass this guard)"
}
```

**The drain is reported only after its request's outcome (#3754).** The route answers from the outcome of `DrainPort.request`: `"success": true` means the request succeeded and the target is registered in the leader's DRAIN set, never only that the request was accepted. A drain that was not queued is audited as `drain not queued: <cause>` and emits no lifecycle event. The floor's warnings (`SLICE_FLOOR_BREACHED_BY_FORCE`, `SLICE_FLOOR_DRAIN_ADMITTED`) follow the same rule: they are raised only for a drain whose request succeeded.

**Fencing status: not wired yet.** At present the port is unfenced: the request runs its effect at once, with no leadership witness, so the outcome is the registration's and the route does not wait. The fenced path exists in the sink (`FencedDrainSink`) and is exercised only against a scripted witness port. When the fenced port is wired (the AetherNode lane of #3754), the leader commits a leadership witness before it queues a drain, and the route then waits for that commit: at most `applyTimeout` (30 s by default), plus the time the leader's own gate takes, so a client whose timeout is shorter would see a client-side timeout, not a status. A repeated request for a target whose commit is in flight would not start a second commit: it receives the first one's outcome, and a replacement drain that joins it answers the same `HttpError` an opened one does.

A target that is already registered answers at once and starts no commit. This is local to the node that answers: a deposed leader keeps its registry entries until the target's DEAD edge and keeps broadcasting them for as long as it still reports itself leader (after a deposition, until it detects it); they are broadcast again if that node regains leadership first. `[derived: design-3754-c1 R-C2; no test covers it]`
`[mechanism: NodeLifecycleRoutes.enqueueOperatorDrain maps the outcome of DrainPort.request; verified against a scripted witness port: aether/node/src/test/java/org/pragmatica/aether/api/routes/NodeLifecycleRoutesFencedDrainTest.java and aether/node/src/test/java/org/pragmatica/aether/node/assembly/FencedDrainSinkTest.java; the status table: NodeLifecycleRoutesDrainRefusalTest.java]`
`[unverified: a real leadership witness; no test runs one until the fenced port is wired]`

**Refusals when the drain was not queued.** Nothing was queued by any of these, so a retry is safe. The table is total: a cause it does not name answers 503.

| Cause | Status | Operator action |
|---|---|---|
| `NotLeader`, `LeadershipNotWitnessed`, `ActivationChanged` | `503 Service Unavailable` | leadership moved: retry against the current leader |
| `WitnessExpired`, `ApplyTimeout` | `504 Gateway Timeout` | the commit did not answer in time: retry |
| `AttemptCancelled` | `409 Conflict` | the node rejoined, or the attempt was cancelled, while the commit was in flight: re-read the node's state, then retry if it is still wanted |
| `CalledUnderOwnerMonitor` | `500 Internal Server Error` | a defect in the leader (a caller held the owner monitor); report it |
| any other cause (for example a failed submit) | `503 Service Unavailable` | retry |

[unverified: how `aether nodes drain` renders a `504`]

### POST /api/v1/nodes/shutdown/{id}

Enqueue a graceful shutdown for a node via the membership-v2 DRAIN-command channel. The same admission as drain applies, including the slice `minAvailable` floor and the `force=true` override described there (#1720); a refused shutdown answers `409` with `Cannot shutdown node <id>: ...`. The response is built from the request outcome and a shutdown that was not queued answers from the refusal table under `POST /api/v1/nodes/drain/{id}` (the shutdown rides the same DRAIN channel, so once the fenced port is wired it waits for the same commit). A shutdown of the current leader (or of the handling node) is refused with `409 Conflict` before anything is dispatched, with its own text: `Cannot shut down node <id>: it is the current leader or the node handling this request, and such a node is not shut down through the API. Move leadership first: stop this node's process from outside the cluster (the service manager or the container runtime) so the cluster elects another leader; ...` (#3348). A shutdown of any other node is unchanged. The leader's cluster-sync heartbeat carries `NodePingCommand.DRAIN` to the target, which self-drains (finishes in-flight requests) via its `DrainProcedure` and then halts; the CTM grace-terminate backstop reaps the container if it never self-exits. No direct lifecycle KV write happens on this path.

**Response:**
```json
{
  "success": true,
  "nodeId": "node-1",
  "state": "STOPPED",
  "message": "Shutdown command enqueued; target will self-drain then halt via heartbeat DRAIN command"
}
```

### POST /api/v1/nodes/replace/{id}

Start replacing a node with a fresh-id node (#1543): the replacement joins, the old node's seat (core) is swapped to it, a
canary confirms it, then the old node drains and retires. The old node is never restarted under its own id. Route target is
`LEADER`, authorization OPERATOR; one replacement runs at a time.

Body: `{"replacement": "<fresh node id>", "targetVersion": "<version>"}`. Both fields are optional. Without `replacement` the
leader provisions the new node (CTM mode); with it the operator starts that id itself (EXTERNAL mode) and the leader commits
its admission together with the replacement record. `targetVersion` is the version the replacement must run before it is kept.
Cores and workers are supported; a worker replacement swaps no voter seat.

**Response:** the committed record: `original`, `replacement`, `role`, `phase`, `mode`, `source`, `targetVersion`, `attempt`,
`reason`, `phaseDeadlineMs`, `epoch`.

Statuses, from `NodeReplacementRoutes.asManagementError`: `404` unknown node. `400` the node or replacement id does not parse,
or the node's role is not supported (`RoleNotSupported`). `401`/`403` the caller is not authorized (OPERATOR required). Every
other refusal is `409`, never `500`:
- another replacement is already in progress for the node, or the record changed concurrently;
- the chosen replacement id is already a member, paired or reserved (`ReplacementIdInUse`);
- a core replacement whose chosen id was a voter at genesis (`FormerVoterIdentity`: a core needs a fresh voter identity; restore the
  original WAL for a same-identity restart);
- an externally started replacement whose node has no provisioning source while the capacity ledger counts (`SourceRequired`), or that
  would exceed the fleet node limit (`FleetFull`);
- the node that received the request is not the leader any more (`NotLeader`; retry, the route targets the leader);
- replacement is not available on the node (`Unavailable`, a node built without the replacement service).

### GET /api/v1/nodes/replacements

Every replacement record, ordered by original node id, with the fields above. `phase` is one of `PROVISIONING`, `JOINING`,
`SWAPPING`, `CANARY`, `DRAINING_OLD`, `RETIRING_OLD`, `DONE`, `REVERTING`, `ROLLED_BACK`, `FAILED_KEPT_BOTH`.

### POST /api/v1/nodes/replacements/settle/{id}

Settle a replacement that stopped in `FAILED_KEPT_BOTH` (both nodes kept). Body `{"outcome": "keep-new"}` finishes retiring the
old node; `{"outcome": "roll-back"}` gives the new node up. `400` for any other outcome or an id that does not parse; `409` when the node has no replacement in `FAILED_KEPT_BOTH`
(`NothingToSettle`; an unknown node reads the same way), the record changed concurrently, or the node is not
the leader (`NotLeader`); `401`/`403` when the caller is not authorized.

### GET /api/v1/upgrade/status

The rolling-upgrade run (#1543 part F), started by `POST /api/v1/cluster/upgrade`. Route target is `LEADER`. The run replaces every node
that does not report the target version, one replacement at a time through the replacement machinery above: cores first with the
leader last (the leader when the run starts; a leader change mid-run is not re-ordered, the new leader is replaced by drain and re-election like any node), then workers. It never restarts a node under its own id.

**Response:** `present` (false = there never was a run; the other fields are empty), `targetVersion`, `state` (`RUNNING`, `PAUSED`,
`COMPLETED`, `ABORTED`), `stop` (the pending request: `NONE`, `PAUSE`, `ABORT`), `index` of `total` nodes done, `inFlight` (the node being
replaced now, empty = none), `order` (the original node ids in the order they are replaced), `reason` (why it is paused or ended),
`startedAtMs`, `updatedAtMs`, `epoch`.

A `PAUSED` run needs an operator: its `reason` names the node whose replacement was rolled back or stopped with both nodes kept (settle
it with `POST /api/v1/nodes/replacements/settle/{id}` first), or the refusal that stopped the start. Operator events: `upgrade-started`,
`upgrade-completed`, `upgrade-aborted`, `upgrade-paused` (with `upgrade-resumed` / `upgrade-pause-ended` as its recovery).

### POST /api/v1/upgrade/pause

Ask the run to stop. A pause is a request: it takes effect once the replacement in flight reaches a terminal state (immediately when none
is in flight); a replacement is never cut off mid-phase. Authorization OPERATOR, route target `LEADER`. Response: the run, as above.
`404` there is no run; `409` the run is not `RUNNING`, it changed concurrently, or the node is not the leader.

### POST /api/v1/upgrade/resume

Continue a `PAUSED` run. A node whose replacement was rolled back is tried again; a replacement that is still stopped with both nodes kept
pauses the run again, naming it. Authorization OPERATOR, route target `LEADER`. `404` there is no run; `409` the run is not `PAUSED`.

### POST /api/v1/upgrade/abort

End the run. Like a pause it is a request that waits for the replacement in flight to reach a terminal state, then the run is `ABORTED`;
nodes already replaced stay replaced, the others stay as they are. Not resumable: a new `POST /api/v1/cluster/upgrade` starts a new run.
Authorization OPERATOR, route target `LEADER`. `404` there is no run; `409` the run has already ended.

### POST /api/v1/nodes/unconfirmed/clear/{id}

Clears ONE `instance-termination-unconfirmed` mark, by retired node id, after the operator verified at the compute provider and terminated the
instance by hand. Body `{"instance": "<provider-instance-id>", "force": false}`; `unknown` is accepted for `instance`, an absent or blank `instance` is
refused, `force` is optional and defaults to false. Route target is `LEADER`, authorization OPERATOR.

Before it clears, the cluster asks the node's source provider twice: for the node's instances by the node's labels (so a wrong or `unknown` id does not hide
a listed instance) and, when `instance` is an id, for that instance by id (so an instance the provider shows without the node's labels is not missed). Either
showing an instance that is not terminated refuses the clear (`409`, naming the instance and its state), and so does either read failing (`409`, fail closed;
a not-found for the id is an answer, not a failure). `force: true` overrides both. An EXTERNAL node has no provider of ours to ask: its clear is refused (`409`,
"no provider to check this external node; use --force after confirming it is gone") unless `force` is given (an external node's own re-check normally confirms
its mark once it has left the membership).

An unforced clear does not itself remove the retired node's directive or departure record, so both can stay in the store. A forced clear removes them before it deletes the mark, and
is refused, keeping the mark, if it cannot.

The provider checks are reads with no effect on capacity: a refused clear leaves the node's reservation and the ledger as they were, and a clear that commits returns the
capacity only when every read showed the instance not live. A node that shows life, or rejoins, while the provider is read is refused at the commit.

The clear is audited: the cluster raises `instance-termination-cleared` naming the node, the authenticated operator, the instance the operator
attests, whether the provider check was forced, the provider state seen, the instance id the cluster itself had listed for the node (or `never listed`)
and the mark's cause; the event closes the open warning cluster-wide, like a confirmation. `400` for a missing `instance` or an id that does not parse;
`404` when the node has no mark and holds no worker slot; `409` when the node shows life in the membership (nothing is cleared, forced or not: a live node's instance must not be
terminated), the provider still lists the instance or cannot be asked, the mark changed or the clear was not confirmed committed (read the mark again
before retrying), or the node is not the leader; `401`/`403` when the caller is not authorized.
A replacement that holds a slot after `worker-never-joined` (#2360), kept or disappeared before it joined, has no mark and is accepted all the same: the clear runs the same provider checks, so it needs `--force` while the instance still runs, and then opens the slot.
The clear itself does not terminate the instance. The slot and the clear are known to that leader only: a new leader treats an instance that still has not joined as any other unjoined worker.
CLI: `aether cluster clear-unconfirmed <node> --instance <id|unknown> [--force]`; exit 0 cleared, 3 no such mark, 1 any other refusal or failure,
64 a missing or blank `--instance`.

### POST /api/v1/nodes/drain-attest/{id}

Ends the RUNNING drain of ONE node on the operator's statement that the drain's own process runs nowhere (#3413 E5). Body `{"confirmGone": true}`;
an absent body, an absent key or `false` is refused (`400`): the request is the statement. Route target is `LEADER`, authorization OPERATOR.

Any open entry of the node in the drain ledger, started or not, is ended as `ATTESTED`; a started entry ends authorized, so the next queued drain may start.
The cluster refuses (nothing ended) while it shows the entry's own process live: the node is live by membership evidence AND the leader has not recorded
a different process for it. So a node that restarted (the leader recorded another process for it) is attested without stopping it, while a node whose
process the leader does not know (for example right after a leader change, or before the leader has recorded any) is refused. The check is made at entry and
again immediately before the commit, and only ever refuses: it can delay the end, never cause an overlap.

The cluster cannot check the statement. If the drain's own process still runs and pushes, the next drain may push at the same time, and the guarantee that
two drains never overlap no longer holds for that pair. The statement is audited: the cluster raises `drain-attested` (INFO) naming the node, the
authenticated operator, the drain's process token and whether the drain had started. Nothing closes that event.

`400` for a missing statement or an id that does not parse; `404` when the node has no open drain; `409` when the entry's process is shown live or not known
(retry once the node is stopped, or the leader has recorded a different process for it), the entry changed while the statement was checked (read the drain
again), or the node is not the active leader; `503` when the node has not wired a seam the statement is judged by (the drain ledger reader or the process
liveness), which says nothing about the drain itself; `401`/`403` when the caller is not authorized.
CLI: `aether cluster drain-attest <node> --confirm-gone`; exit 0 ended, 3 no open drain, 1 any other refusal or failure, 64 a missing `--confirm-gone`.

### POST /api/v1/cluster/communities/placement/clear/{id}

Clears ONE parked community placement operation (#241), by community id, after the operator looked at the nodes the `community-placement-parked`
warning names. An operation is parked in `DRAIN_UNCERTAIN` (its drain acknowledgement deadline passed: the previous worker may or may not be drained; a
late acknowledgement resumes it by itself) or in `BLOCKED` with a target node the reconciler has not observed (an observed target resumes it by itself,
and a clear is then refused). Body `{"reason": "<what you checked>"}`; an absent or blank `reason` is refused. Route target is `LEADER`, authorization OPERATOR.

The clear is a single expected-value write that moves the operation to `COMPLETE`, with the operator and the reason in its detail. It removes, drains and
terminates NOTHING: the previous worker keeps its directive and placement and the replacement stays, so the community may hold one worker more than its
target until the next pass reduces it, and a previous worker that was already told to drain stays drained until an operator or the reconciler
retires it. Verify both nodes first.

The response is `{"community", "operation", "phase", "targetNode", "previousNode", "operator"}`, where `phase` is the phase the operation was parked in.
The clear is audited: the cluster raises `community-placement-cleared` naming the operator, the reason, the phase and both nodes; it closes the open
`community-placement-parked` warning cluster-wide, like `community-placement-resumed`, which closes it when the operation leaves the parked phase by itself.
`400` for a missing `reason`; `404` when the community has no operation; `409` when the operation is not parked, changed or the clear was not confirmed
committed (read the operation again before retrying), or the node is not the leader; `401`/`403` when the caller is not authorized.
CLI: `aether cluster clear-placement <community> --reason <text>`; exit 0 cleared, 3 no such operation, 1 any other refusal or failure, 64 a missing or blank `--reason`.

### POST /api/v1/cluster/node-ids/reserve

Reserves `count` node ids `<source>-<role>-<n>` (#1715). Body `{"source": "<name>", "role": "<role>", "count": <1..1000>}`; `source` and `role` are
names of letters, digits, `.`, `_` and `-`. Route target is `LEADER`, authorization OPERATOR.

The leader advances the committed per-`(source, role)` high-water (`NodeIdHighWaterKey`, part of the backed-up cluster state, so a restore keeps it) in ONE
compare-and-set leader transaction and answers only after that transaction is accepted. An id in the answer is therefore never returned again, to this or
another caller; a caller that dies before it provisions leaves a gap in the ordinals, never a reuse. The first reservation for a pair has no stored
value and starts above the larger of the persisted configuration's desired count for that source and role (bootstrap named `<source>-<role>-0..count-1`)
and one past the highest `<source>-<role>-<n>` among the node identities ever admitted (identity records are never deleted). An id that bootstrap used and
that is in neither of the two is not covered.

The response is `{"source", "role", "ids", "highWater"}`: `ids` ascending, `highWater` the committed counter after the advance. `400` for an invalid
`source`, `role` or `count`; `409` when this node is not the committed core leader, or when the compare-and-set was lost three times to concurrent
reservations (nothing is reserved; retry); `503` while no core leader is committed; `401`/`403` when the caller is not authorized.
CLI: `aether cluster node-ids reserve --source <name> [--role <role>] --count <N>`.

### POST /api/v1/nodes/promote/{id}

This compatibility endpoint acknowledges an existing immutable role. It never changes an
activation directive or writes consensus state. Accepted `targetRole` values are `CORE`, `WORKER`
and `SPOT` (case-insensitive). A different role returns HTTP 409 `IMMUTABLE_ROLE`; an unknown
node returns 404. Invalid input returns 400. Route target is `LEADER` and authorization is ADMIN.

For a worker requested as `WORKER`, the response has `success=true`, `previousRole="WORKER"`
and `newRole="WORKER"`. To change a fleet's role mix, provision a new node with the required role
and drain the old node through its existing lifecycle.

## Scheduled Tasks

### GET /api/v1/scheduled-tasks

List all registered scheduled tasks with active timer count and execution state.

**Response:**
```json
{
  "tasks": [
    {
      "configSection": "scheduling.cleanup",
      "artifact": "com.example:my-slice:1.0.0",
      "method": "cleanup",
      "interval": "5m",
      "cron": "",
      "leaderOnly": true,
      "paused": false,
      "registeredBy": "node-1",
      "lastExecutionAt": 1710345600000,
      "nextFireAt": 1710345900000,
      "consecutiveFailures": 0,
      "totalExecutions": 42,
      "lastOutcome": "SUCCESS",
      "completionTimeouts": 0,
      "lateResolutions": 0,
      "skippedOverlaps": 0,
      "eligibleHere": true,
      "ineligibleReason": ""
    }
  ],
  "activeTimers": 1,
  "schedulerState": "LEADING"
}
```

`activeTimers` is one scalar, and `0` there can mean several different things. `schedulerState` (this node's scheduler state machine: `DORMANT`, `FOLLOWING`, `LEADING` or `STOPPED`) and each task's `eligibleHere` / `ineligibleReason` tell them apart. Both describe the node that answers the request, not the cluster. `ineligibleReason` is empty when the task is eligible here and its timer is armed, otherwise the first of:

| `ineligibleReason` | Meaning |
|---|---|
| `SCHEDULER_DORMANT` | No quorum has been reported (or it was lost); nothing fires on this node. |
| `SCHEDULER_STOPPED` | The scheduler on this node was stopped. |
| `PAUSED` | The task is paused. |
| `UNKNOWN_MODE` | The task's execution mode could not be read; it runs nowhere. |
| `NOT_LEADER` | A `single`-mode task, and this node is not the leader. |
| `NOT_HOSTING` | An `all`-mode task, and this node does not host the slice. |
| `DRAINING` | An `all`-mode task, and this node is draining. |
| `TIMER_ARM_FAILED` | Eligible in every other respect, but no timer is armed. |

A scheduler that enters `DORMANT` logs a WARN naming it, as does every quorum notification that is not `ACTIVE`.

For an `execution_mode = "all"` task, `lastExecutionAt`/`nextFireAt`/`consecutiveFailures`/`totalExecutions` are aggregated across every node's own execution row rather than read from a single shared entry (`totalExecutions` summed, `consecutiveFailures`/`lastExecutionAt` max, `nextFireAt` min). A `single`-mode task's fields still come from the one node that ever executes it
[mechanism: `ScheduledTaskRoutes.toSummary` branches on `ExecutionMode.ALL` into `aggregateAllModeState`/`combineNodeStates`, the same per-node scan `executions-by-node` uses; pinned by `ScheduledTaskRoutesAllModeAggregationTest.java#ListSummary` — component-level against a real `KVStore`, not a live multi-node run].

### GET /api/v1/scheduled-tasks/{section}

Get scheduled tasks filtered by config section.

**Response:**
```json
{
  "tasks": [...],
  "configSection": "scheduling.cleanup",
  "schedulerState": "LEADING"
}
```

### POST /api/v1/scheduled-tasks/pause/{section}/{artifact}/{methodName}

Pause a scheduled task. Cancels the active timer; the task remains registered but will not fire until resumed.

**Response:**
```json
{
  "success": true,
  "configSection": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "action": "paused"
}
```

### POST /api/v1/scheduled-tasks/resume/{section}/{artifact}/{methodName}

Resume a paused scheduled task. Restarts the timer with the configured interval or cron expression.

**Response:**
```json
{
  "success": true,
  "configSection": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "action": "resumed"
}
```

### POST /api/v1/scheduled-tasks/trigger/{section}/{artifact}/{methodName}

Manually trigger a scheduled task immediately, regardless of its schedule or paused state.

**Response:**
```json
{
  "success": true,
  "configSection": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "action": "triggered"
}
```

**409 Conflict** — the task has a run already in flight (an automatic fixed-rate/cron fire, or another manual trigger that claimed first). The manual fire is refused rather than run concurrently with the in-progress execution, to avoid double-counting `totalExecutions`; retry once the in-progress run completes
[mechanism: `ScheduledTaskManager.tryClaim`/`release` guard the manual-trigger path; pinned by `aether/node/src/test/java/org/pragmatica/aether/api/routes/ScheduledTaskRoutesTriggerTest.java#ConflictGuard` and `aether/aether-invoke/.../ScheduledTaskManagerTest.java#TriggerGuard` — component-level against the real guard, not a live multi-node run].

### GET /api/v1/scheduled-tasks/state/{section}/{artifact}/{methodName}

Get detailed execution state for a specific scheduled task.

**Response:**
```json
{
  "configSection": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "lastExecutionAt": 1710345600000,
  "nextFireAt": 1710345900000,
  "consecutiveFailures": 0,
  "totalExecutions": 42,
  "skippedOverlaps": 0,
  "lastFailureMessage": "",
  "updatedAt": 1710345600000,
  "lastOutcome": "SUCCESS",
  "completionTimeouts": 0,
  "lateResolutions": 0
}
```

`lastOutcome` is the outcome of the most recent fire: `SUCCESS` (the callee completed it), `FAILURE` (a failure response, or the callee's node departed), `UNKNOWN` (a REMOTE fire, from a leader that does not host the slice, whose response did not arrive within the scheduler's completion bound (10 minutes; the leader holds the in-flight claim that long. The guarantee is exactly this: a SINGLE-mode fire is not started while this leader still has the previous fire in flight, up to the completion bound (10 minutes, a marked guess); past the bound the next fire runs; a SINGLE-mode fire is also claimed in cluster state (#1155), so a leader elected mid-fire does not start a second run while that claim stands and takes the task over only once the claim is stale (older than the bound plus a margin: 11 minutes by default), after which the old run's outcome is not recorded, though the old run, not cancellable, has still executed (a documented limit: after a takeover the callee can run twice, once recorded); `/trigger` and `/inject` take the same cluster claim; `/inject` also still records UNKNOWN at the invocation timeout, not at the bound): the callee may have run it, completed it or not, and nothing can say which), or empty (no fire recorded yet). An `UNKNOWN` fire is neither an execution nor a failure: it is not counted in `totalExecutions`, it neither extends nor resets `consecutiveFailures`, and `lastFailureMessage` keeps describing the last real failure. `completionTimeouts` and `lateResolutions` are monotonic counters: every fire that timed out, and every timed-out fire whose response arrived late. Their difference approximates the fires whose outcome was never learned (an estimate: it also holds fires still waiting for their answer and answers a leader change lost). There is deliberately no gauge of unanswered fires, because a gauge only a live process can lower sticks once that process is gone. A late response resolves its own fire into the execution (`totalExecutions` + 1) or the failure it was, but never overwrites the `lastOutcome` of a NEWER fire. The invoker retains at most 1024 timed-out fires, each for at most about 1 hour; a fire it no longer retains, or whose callee's node departed, stays unknown and is never converted to a failure. The log line for entering `UNKNOWN` is written once per transition, not per fire. The task is unknown while its NEWEST fire's outcome is `UNKNOWN`; a later fire that completes ends that, as does the late answer of the newest fire and the removal of the task, and each transition raises the cluster events `SCHEDULED_TASK_OUTCOME_UNKNOWN` / `SCHEDULED_TASK_OUTCOME_RESTORED` (#1723). A task hosted on the firing node is awaited without a timeout and never records `UNKNOWN`.

Same ALL-mode aggregation as the tasks-list summary above: for an `execution_mode = "all"` task every field is combined across each node's own row rather than read from a single shared entry. `lastFailureMessage`/`updatedAt` are not summable across nodes, so they are taken together from whichever per-node row has the higher `updatedAt`
[mechanism: `ScheduledTaskRoutes.buildStateResponse` branches on `ExecutionMode.ALL` into `aggregateAllModeState`/`combineNodeStates`; pinned by `ScheduledTaskRoutesAllModeAggregationTest.java#SingleTaskState` — component-level against a real `KVStore`, not a live multi-node run].

Both aggregate surfaces above (list summary and this single-task state) expose only the combined totals per task, never a per-node list field — the per-node breakdown lives exclusively on `GET /api/v1/scheduled-tasks/executions-by-node/{section}/{artifact}/{methodName}` below.

### POST /api/v1/scheduled-tasks/inject

**Dev-mode only.** Synchronously fire a scheduled task and advance its `lastExecutionAt` timestamp, bypassing the normal schedule. Used by integration tests that need a deterministic way to drive scheduled-task assertions — replaces the warn-then-pass demotion described in `aether/docs/.internal/audits/integration-test-audit-2026-05-21.md` §2.2 (RC1-blocker #16).

Gated by the `AETHER_INSECURE_DEV_MODE=true` environment variable on the node. When the gate is closed the endpoint returns a failure response and the task is not invoked. Precondition: a node with operator-provided TLS certificates refuses to start in dev-mode, so this route is never reachable on a node configured with real TLS.

**RBAC:** OPERATOR · **Routing:** LOCAL (operates on the node receiving the request)

**Request:**
```json
{
  "section": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup"
}
```

All three fields are required. The `(section, artifact, method)` triple identifies the task using the same coordinates as the `pause`/`resume`/`trigger`/`state` endpoints below (e.g. `/api/v1/scheduled-tasks/pause/{section}/{artifact}/{methodName}`).

**Response:**
```json
{
  "section": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "previousExecutionMs": 1710345600000,
  "currentExecutionMs": 1710345605123
}
```

`previousExecutionMs` is `0` when no prior state entry exists; otherwise it equals the `lastExecutionAt` value visible via `/api/v1/scheduled-tasks/state/{section}/{artifact}/{methodName}` immediately before the injection. `currentExecutionMs > previousExecutionMs` is guaranteed on success — tests may assert strict monotonic advancement without polling.

**Keying for `execution_mode = "all"` tasks (fixed in this PR):** `/inject` now keys its state write by `ctx.self()` for an `all`-mode task, exactly mirroring the automatic path, so the write lands on this node's own row and is immediately visible on the tasks-list summary, single-task state, and `executions-by-node` endpoints — no longer an orphaned write
[mechanism: `ScheduledTaskRoutes.injectStateKeyFor` branches on `task.executionMode()` the same way `ScheduledTaskManager.TaskOps#stateKeyFor` does for the automatic path; pinned by `ScheduledTaskRoutesInjectTest.java#KeyScoping.inject_onAllModeTask_advancesStateVisibleOnStateEndpoint` — component-level against a real `KVStore`, not a live multi-node run].

**Remaining caveat for `execution_mode = "single"` tasks:** `/inject` takes the task's claim for the whole invocation (#1155, the claim a scheduled fire takes, 409 while it is held), so the injected RUN cannot overlap a fire. Its state write is not bound to that claim, and it still writes the same unscoped state entry the leader's automatic fire uses as a read-modify-write: a concurrent writer to that same entry between the read and the write is silently lost (`/trigger` writes no state entry at all, so it is not a racer on this key). That gap is unchanged by the keying fix above and remains an accepted limitation of a dev/test-only route, not a defect to work around at call time.

### GET /api/v1/scheduled-tasks/executions-by-node/{section}/{artifact}/{methodName}

Surface per-node execution attribution for a scheduled task. Used by `TC-08-F3` to distinguish SINGLE-mode tasks (exactly one node executes per fire) from ALL-mode tasks (every cluster member executes per fire).

**RBAC:** OPERATOR · **Routing:** ANY (the receiving node services the request)

**Response:**
```json
{
  "section": "scheduling.cleanup",
  "artifact": "com.example:my-slice:1.0.0",
  "method": "cleanup",
  "executions": [
    {"nodeId": "node-1", "count": 12, "lastExecutionMs": 1710345600000}
  ]
}
```

`executions` is empty when the task has no prior state. Otherwise each entry pairs a `nodeId` with the number of executions attributed to it and the millisecond epoch of the most recent execution, sorted ascending by `nodeId`. As of #841 this is a real per-node breakdown, not an attribution stub: each entry comes from that node's own `ScheduledTaskStateKey`-scoped KV row, populated by scanning the live `KVStore` for state entries carrying a node component — a SINGLE-mode task therefore reports exactly the one node that has ever executed it, and an ALL-mode task reports one row per quorum member that has fired it independently
[mechanism: `ScheduledTaskRoutes.buildExecutionsByNode` scans the live `KVStore` by key type; pinned by `aether/node/src/test/java/org/pragmatica/aether/api/routes/ScheduledTaskRoutesExecutionsByNodeTest.java#MultipleNodes` and `#WithState` — component-level against a real `KVStore`, not a live multi-node run].

**Rolling-upgrade note:** a pre-#841 state entry (no node component) is excluded from this scan rather than misread as belonging to a node, so an ALL-mode task's per-node counts restart at zero after upgrading rather than continuing from the old shared total
[mechanism: the scan filters on `key.node().isPresent()` and task identity; pinned by `ScheduledTaskRoutesExecutionsByNodeTest.java#InvalidEntriesExcluded` — component-level, not a live multi-node run].

---

## Backup Management

Removed (#676). `POST /api/v1/backups`, `GET /api/v1/backups` and `POST /api/v1/backups/restore` were
served by `BackupService.disabled()` in every configuration — no other implementation ever existed —
so each returned `backup-disabled`. Declared-state durability is `[backup]` git-backed persistence,
which has no API: see the [backup-recovery runbook](../operators/runbooks/backup-recovery.md).

## Error Responses

All management-plane failures share one wire shape: an RFC 9457 `application/problem+json`
envelope with the standard `type` / `title` / `status` / `detail` / `instance` members plus a
`requestId` extension for tracing.

```json
{
  "type": "about:blank",
  "title": "Internal Server Error",
  "status": 500,
  "detail": "<cause message>",
  "instance": "/api/v1/cluster/topology",
  "requestId": "a1b2c3d4"
}
```

Cause → status resolution: a cause implementing `HttpStatusAware` surfaces its `httpStatus()`
(e.g. `ClusterConfigError.VersionConflict` → 409, `ClusterNotFound` → 404). Any other cause —
including serialization failures and unmapped domain causes (#308) — falls back to HTTP `500`
but STILL returns the structured `problem+json` body above, never a bare/empty 500. A scripted
client can therefore always parse `status` and `detail`.

A management `POST` whose body omits a required field, or carries one that cannot be parsed, answers `400`
and names the field in `detail`; `500` is reserved for genuine server faults (#954). This holds for
`/api/v1/deploy`, `/api/v1/scale`, `/api/v1/config`, `/api/v1/logging/levels`, `/api/v1/cluster/keys` and
`/api/v1/cluster/keys/revoke/{id}` (an unknown key is `404`; a key declared in node configuration is `409`),
`/api/v1/blueprints/deploy` and `/api/v1/blueprints/publish`.

The same applies to the read and operate routes' own refusals: an unknown blueprint or unloaded slice
is `404`; scaling a slice that belongs to no active blueprint, and applying a cluster config while the committed core leader
is another node, are `409` (with no leader committed yet, an election in progress, the config route answers `503`); a missing stream name on a consumer-group join or leave, an unknown `layer` on
`/api/v1/cluster/journal`, and a missing or malformed `epoch` or `timeout` on `/api/v1/cluster/await-quiesced`
are `400`; the cluster-topology routes answer `503` while the topology manager is not on the node, and the stream tail route answers `501` (deferred) (#954).

A caller-supplied id that cannot be parsed (a blueprint id, an artifact coordinate, a version, a node id) is `400` on every management route, and a refusal that several typed failures funnel into answers their common status when they agree (#1921).
A malformed integer path or query parameter (`partition=abc`, `max=abc`) and a malformed percent-escape in a topic group name are `400`; an unknown stream or consumer group on the stream routes, and an unknown topic or consumer group on the topic routes, is `404` (an unknown STREAM is one the answering node's replicated catalog view holds neither a registry entry nor a committed stream config for, never one whose partitions the node does not hold, so the holder and a non-holder answer alike, #1753; an unknown topic or consumer group is read from the answering node's own view: the committed config in its KV view or the object in its engine; either way a stream or topic created moments ago elsewhere can read as unknown until its commit applies on the answering node; a known group whose projection is not hosted on the node stays `409`); a malformed node id, partition or stream address on a route that is forwarded to another node is `400` before anything is forwarded, while a well-formed node id naming no connected node is `503` (#1921).

**Stream engine refusals on the stream read routes** (`STREAM_PARTITION`, `STREAM_READ`, `STREAMS_EVENTS`, `STREAM_CONSUMERS`) answer the status of their class, decided in one exhaustive mapper (`StreamErrorStatus`; a new engine error type does not compile until it is classified) (#1921):

| Status | Class | Engine refusals |
|---|---|---|
| `400` | the request is wrong | `PartitionOutOfRange`, `EventTooLarge`, `EVENT_DROPPED`, `AHSE_REQUIRED_FOR_STRONG`, `PartitionCeilingExceeded`, `RetentionCountUnindexable`, `RetentionBoundInvalid`, `HotWindowBelowMaxEvent`, `PartitionCapExceeded` |
| `404` | unknown to this node's engine | `StreamNotFound`, `CONSUMER_NOT_FOUND` |
| `409` | conflicts with what exists | `STREAM_ALREADY_EXISTS`, `CONSUMER_ALREADY_SUBSCRIBED`, `ReplicationRefused`, `ImmutableKeyChanged`, `EpochDiverged` (a cursor from a replaced owner lineage) |
| `410` | the cursor's offset was reclaimed by retention (a judgement call: the offset was valid) | `CursorExpired` |
| `503` | retry later or elsewhere | `PARTITION_NOT_LOCAL`, `PartitionHeldNotMaterialized`, `MaterializeBudgetExceeded`, `ReshufflePaced`, `STREAM_MEMORY_EXCEEDED`, `SEGMENT_TIER_FULL`, `SEALING_BEHIND`, `BUFFER_FULL`, `StreamConfigNotYetVisible`, the ownership and epoch refusals (`NotOwnerAppend`, `OwnerNotActivated`, `NotCurrentOwner`, `StaleEpochAppend`, `PresentedEpochNotAdmitted`, `StaleEpochRead`, `OwnerCatchupPending`, `LinearizableRoundTimeout`, `ReplicaQuarantined`, `ReplicaNotVerified`, `RepairNotAuthorized`, `RepairWitnessFailed`), the closed and stalled signals, `CONSENSUS_PATH_UNAVAILABLE` |
| `500` | engine integrity or an internal signal | `WalReplayMismatch`, `WalHeadLost`, `STREAM_CONFIG_COMMIT_FAILED`, `RingIndexCorrupted`, `EventProcessingFailed`, `SeedRejected`, `ProvenanceRegression`, `ProvenanceMismatch`, `ReplicaOffsetGap`, `ReplicaEntryConflict`, `UNREADABLE_CONSISTENCY_MODE`, `BUFFER_EMPTY`, `RUN_DOES_NOT_FIT`, `DivergenceNotEstablished`, `TruncateBelowRetained` |

On `STREAM_PARTITION`, `STREAM_GET`, `STREAM_CONSUMERS`, `STREAM_READ` and `STREAMS_EVENTS` the `404` comes from the catalog alone (registry entry or committed stream config), decided before the engine is asked (#1753, #1963). An engine `StreamNotFound` for a stream the catalog knows means this node has not materialized it yet and answers `503`, retry; a partition the stream does not declare is `400` at whichever node answers.

The publish routes keep their own refusals (#524). A refusal that travels from a remote owner as its message only arrives as an untyped cause and stays `500`.

The `aether` CLI honors `--format json` on error paths: with `--format json` a failure is
emitted to stderr as a structured `{"error":"<message>"}` object; otherwise the human-readable
`Error: <message>` form is used.

## Schema Management

Manage datasource schema migrations across the cluster.

### Migration ownership and the activation gate

Every schema record names the blueprint that **owns** it — the blueprint whose artifact declared
the migration set. Ownership is what scopes the deployment-side activation gate:

> A slice is withheld from activation **if and only if its own blueprint owns a datasource whose
> migration is in `PENDING`, `MIGRATING` or `FAILED`**. A failed or in-flight migration owned by
> any *other* blueprint does not affect it.

`COMPLETED` is the only status that releases activation. Ownership is compared on the blueprint's
artifact base (`group:artifact`, version stripped), so a blueprint that advances from `1.0.0` to
`1.0.1` still owns the records its earlier version wrote.

**Known limit — this scopes by ownership, not by usage.** The gate matches records to slices via
the *migrator*, not via the readers. A blueprint that reads or writes a datasource **without
declaring migrations for it** is never held when that datasource's owner fails. Do not read this
gate as protecting every consumer of a datasource; it protects the migrator's own slices.

Three further conditions are resolved from deployment state, and a slice for which they cannot be
resolved is reported ready rather than held: the gate applies only when the slice's blueprint is
present in the leader's blueprint map, has `schema_required` set, and carries an owner. No record
can be attributed to a blueprint that carries no owner, so holding it would be an unclearable hold.

Datasource names are **cluster-global** — the default `schema/V001__*.sql` layout yields the name
`database` for every blueprint, and all of them resolve it against the same node-global config
section. That is why a publish claiming a datasource another blueprint already migrates is refused
at deploy time (see [`POST /api/v1/blueprints/deploy`](#post-apiv1blueprintsdeploy)) rather than
namespaced per blueprint.

Recovery from a `FAILED` **or `PENDING`** hold: `POST /api/v1/schema/retry/{datasource}` (`FAILED`
or `PENDING` -> `PENDING` -> `COMPLETED`; #724 widened the guard to accept a datasource already
`PENDING` — a migration that never dispatched has no other lever short of retry or a redeploy),
`POST /api/v1/schema/baseline/{datasource}?version=N` (-> `COMPLETED`), or redeploy the owning
blueprint. The leader also emits a `SCHEMA_ACTIVATION_BLOCKED` audit entry naming the datasource,
the owning blueprint, and the held slices when it observes a `FAILED` record. The currently held
slices for any blocking record are also visible on demand via `heldSlices` on
[`GET /api/v1/schema/status/{datasource}`](#get-apiv1schemastatusdatasource) (#760) — no need to wait
for the audit entry or read DEBUG logs. **Log cadence:** the node log emits one `WARN` when a
slice first enters (or its blocking record changes) a schema hold and one `WARN` when the hold
clears; re-observations of an unchanged hold log at `DEBUG`, so a long-running hold does not
repeat the `WARN` on every re-evaluation tick.

### GET /api/v1/schema/status

Returns schema migration status for all datasources.

**Response:**
```json
{
  "datasources": [
    {
      "datasource": "orders_db",
      "currentVersion": 3,
      "lastMigration": "V003__add_index.sql",
      "status": "COMPLETED",
      "owningBlueprint": "org.example:my-app:1.0.0",
      "heldSlices": []
    }
  ]
}
```

| Field | Type | Description |
|-------|------|-------------|
| `datasource` | string | Datasource name (cluster-global) |
| `currentVersion` | int | Highest version recorded for this datasource |
| `lastMigration` | string | Filename of the last migration recorded |
| `status` | string | `PENDING`, `MIGRATING`, `COMPLETED`, `FAILED` |
| `owningBlueprint` | string | Blueprint id (`group:artifact:version`) that declared the migrations. Whose slices this record holds while `status` is not `COMPLETED` |
| `heldSlices` | string[] | Slices owned by this record's blueprint that are currently sitting in `LOADED` state and being held back from `ACTIVE` by a blocking `status` (#760). Requires BOTH a blocking status (`PENDING`, `MIGRATING`, or `FAILED`) AND at least one owned slice in `LOADED`; empty when `status` is `COMPLETED`, and equally empty under a blocking status if no owned slice is currently `LOADED` (e.g. already `ACTIVE`, or not yet loaded) `[mechanism: SchemaHold.blocksSliceActivation]` |

### GET /api/v1/schema/status/{datasource}

Returns schema status for a specific datasource.

**Response:**
```json
{
  "datasource": "orders_db",
  "currentVersion": 3,
  "lastMigration": "V003__add_index.sql",
  "status": "COMPLETED",
  "owningBlueprint": "org.example:my-app:1.0.0",
  "heldSlices": []
}
```

While a migration is blocking activation, `heldSlices` names the affected slices directly:

```json
{
  "datasource": "orders_db",
  "currentVersion": 2,
  "lastMigration": "V002__add_column.sql",
  "status": "FAILED",
  "owningBlueprint": "org.example:my-app:1.0.0",
  "heldSlices": ["order-writer", "order-reader"]
}
```

Answers `404 Not Found` when the datasource has no schema record.

### GET /api/v1/schema/history/{datasource}

Returns migration history for a datasource (placeholder -- currently returns the same body as
`GET /api/v1/schema/status/{datasource}`, including `owningBlueprint`).

### POST /api/v1/schema/migrate/{datasource}

Triggers manual schema migration for a datasource. Sets status to `MIGRATING`. Preserves the
existing record's artifact coordinates and owning blueprint.

**Refused with `409 Conflict` (#760 review BLOCKING 1)** when the record is `COMPLETED` **and**
the owning blueprint has at least one slice instance already `ACTIVE`. Re-arming a COMPLETED
record to `MIGRATING` has no orchestrator effect by itself — only a `PENDING` record's KV `Put`
dispatches an actual migration run — but `MIGRATING` is itself a blocking status with no automatic
clearing path, so the next slice instance to reach `LOADED` (scale-up, rolling redeploy, a
rejoining node) would be held indefinitely on a record the operator just re-armed. A COMPLETED
record with **zero** live ACTIVE slices is unaffected and still goes through. Recovery: `baseline`
or `undo` first if a genuine re-migration is intended.

**Also refused with `409 Conflict` (#760/#724 review round 2 item l)** when the record is already
`PENDING`: a fresh `PENDING` `Put` is what dispatches a migration run, so re-arming an already-`PENDING`
record to `MIGRATING` has no dispatch effect of its own — it neither adds nor replaces any in-flight
tracking (a `PENDING` record can otherwise sit with zero in-flight tracking at all, which is exactly
the stuck state #724 fixed) — and would strand the record with no automatic clearing path. Recovery:
`POST /api/v1/schema/retry/{datasource}` accepts `PENDING` immediately: `writeRetryStatus` re-triggers
dispatch, not only once the record has since failed — the `409` body's "or use retry if it has since
failed" below describes the common case, not a precondition retry actually enforces. Dispatch itself
requires this node's deployment FSM to be the elected leader and `Active` (the record write that
`writeRetryStatus` makes is only ever consumed by that state's handler); given that, it still
no-ops when either guard `SchemaOrchestratorService.acquireLock` checks is already held — the local
per-JVM fence (`inFlightMigrations`) or the cross-node consensus lock — so a retry racing an
in-progress attempt for the same datasource returns `LOCK_HELD` rather than starting a second run.
`migrate` itself does not re-trigger dispatch `[mechanism: SchemaRoutes.guardReactivation switches on
the observed status before any orchestrator effect and returns SchemaAlreadyPending for PENDING
without writing MIGRATING]`.

The write replaces only the record the request read. If it changed meanwhile the answer is `409 Conflict`
(`SchemaRecordMoved`) and the stored record stands; with no committed core leader it is `503 Service
Unavailable` (`SchemaRecordNotWritten`).

**Response (success):**
```json
{
  "success": true,
  "message": "Migration triggered for orders_db"
}
```

**Response (409 — blueprint already serving):**
```json
{
  "status": 409,
  "detail": "Schema for datasource 'orders_db' is already COMPLETED and serving 3 active slice instances — re-triggering migration would hold the next slice to activate with no automatic recovery; baseline or undo first if a re-migration is genuinely intended"
}
```

**Response (409 — already PENDING):**
```json
{
  "status": 409,
  "detail": "Schema for datasource 'orders_db' already has a migration PENDING — re-arming to MIGRATING has no dispatch effect of its own and would strand the record with no automatic clearing path; wait for the pending migration to dispatch, or use retry if it has since failed"
}
```

### POST /api/v1/schema/undo/{datasource}?targetVersion=N

Delegates to the schema orchestrator's real `undoTo` operation, which runs the target version's
`U<version>__*.sql` undo script against the datasource. (#543: the prior implementation wrote a
bare `PENDING` status and reported success without ever invoking the orchestrator — since
`PENDING` is a **blocking** status, every "undo" silently withheld the owning blueprint's slices
from activation instead of undoing anything.)

Requires this node to be the cluster leader. A non-leader node refuses outright with
`409 Conflict` rather than attempting the write and rolling back, because the orchestrator's
single-flight fence is in-process only and does not protect a schema row from a second node
mutating it concurrently — see the leader-binding row in the status-code table below.

On success the response reflects a re-read of what the orchestrator actually did: status is
`COMPLETED` (undo is a completed operation on the artifact, never `PENDING`), and the reported
version is the artifact's real current version afterward, not the version requested. Preserves the
existing record's artifact coordinates and owning blueprint.

A schema record that changed while the undo ran (a deploy armed a migration) is not overwritten: `409 Conflict` (`SchemaRecordMoved`). If the record cannot be written because no core leader is committed, the answer is `503 Service Unavailable` (`SchemaRecordNotWritten`). Both messages say whether the undo scripts already ran.

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `targetVersion` | int | no | Version to undo to (defaults to `0` when absent; a non-integer value is a `400`) |

**Response:**
```json
{
  "success": true,
  "message": "Undo complete for 'orders_db' — now at version 2 (COMPLETED)"
}
```

A target version with no matching undo script in the artifact, or one whose script content no
longer matches its recorded checksum, is rejected rather than silently no-op'd — see
`UndoNotAvailable` / `ChecksumMismatch` in the status-code table.

> **Guarded against a republish.** The deployment contract is declarative, so the declared version still wins on a publish, but a
> publish that declares a version above the one an undo left is refused with `409 Conflict` instead of silently re-applying the
> rows the undo removed (#834). To keep the undo, deploy a blueprint that declares the lower version. To accept the re-migration,
> repeat the publish with `force`. See [Republish over an undo or baseline](#republish-over-an-undo-or-baseline-409-conflict) for
> the exact rule. A record undone by a build older than #834 is not guarded.
> [verified: `BlueprintPublishOwnershipTest` `UndoneRepublishGuard`]

### POST /api/v1/schema/retry/{datasource}

Retries a schema migration by resetting status to `PENDING` and clearing the attempt counter. This
is the primary operator recovery from a `FAILED` activation hold, and (#724) also the only lever
for a datasource stuck `PENDING` with a migration that never dispatched — either way the migration
runs again, and reaching `COMPLETED` releases the owning blueprint's slices.

Works when the datasource is in `FAILED` **or `PENDING`** state; `MIGRATING` (a runner is already
in flight) and `COMPLETED` (nothing marked it failed) are refused with `409 Conflict` and
``Schema for datasource '<name>' is not in FAILED state (currently <STATUS>) — retry applies to FAILED or PENDING migrations only``
(the observed status is named, so the refusal explains itself without a second call).

The write replaces only the record the request read. If it changed meanwhile the answer is `409 Conflict`
(`SchemaRecordMoved`) and the stored record stands; with no committed core leader it is `503 Service
Unavailable` (`SchemaRecordNotWritten`).

**Response:**
```json
{
  "success": true,
  "message": "Retry initiated for orders_db"
}
```

### POST /api/v1/schema/baseline/{datasource}?version=N

Delegates to the schema orchestrator's real `baseline` operation, which records V001..V{N} as
applied without executing them. (#543: the prior implementation wrote a fabricated `COMPLETED`
status directly, with zero database interaction.)

Requires this node to be the cluster leader, for the same reason and with the same
`409 Conflict` refusal as `undo` above.

Sets status to `COMPLETED` on success, which releases any activation hold on the owning
blueprint's slices; the reported version is the orchestrator's own re-read, not the requested one.

The existing record's artifact coordinates and owning blueprint are **inherited**, not rewritten.
A datasource with **no existing schema record cannot be baselined** — the call fails with
`404 Not Found` and ``Schema status not found for datasource '<name>'`` rather than fabricating an
unowned record. Publish (or deploy) the owning blueprint first so the record exists.

A datasource with versioned migrations already applied past the requested baseline version cannot
be baselined either — that would silently disagree with the database's actual applied history;
undo to the target version instead, or baseline at (or above) the existing version — see
`BaselineConflict` in the status-code table.

`version` is optional and defaults to `1` when absent; a present-but-non-integer value is rejected
with `400 Bad Request`.

A datasource whose migration is **in flight** (status `PENDING` or `MIGRATING`, or `UNKNOWN` on a node
that cannot read the status) is refused with `409 Conflict` (`BaselineOverInFlightMigration`,
#217): baseline writes `COMPLETED`, and the orchestrator dispatches only `PENDING` records, so the
in-flight migration would silently never run. Wait for it to finish or fail, then baseline. To
baseline over it deliberately, pass `force=true`; the override is written to the audit log
(`SCHEMA_BASELINE_FORCED`). `force` does not bypass the leader binding or `BaselineConflict`. The status
is checked again under the orchestrator's migration fence, before the database is touched, and `COMPLETED`
replaces only the record that check admitted, with or without `force`. A record that changed after it (a
deploy armed a migration while the baseline ran) is not overwritten: `409 Conflict` (`SchemaRecordMoved`),
and the armed migration is dispatched again. If the record cannot be written because no core leader is
committed, the answer is `503 Service Unavailable` (`SchemaRecordNotWritten`). Both messages say whether
the database baseline already ran.
[verified: `aether/node/src/test/java/org/pragmatica/aether/api/routes/SchemaRoutesBaselineTest.java` `InFlightGuard` — route plus the real orchestrator over a fake schema manager, not a cluster run]

> **Likewise guarded against a republish**: a publish that declares a version above the one baseline left is refused with
> `409 Conflict` naming the baseline and the versions that would be applied from scratch, unless it carries `force`. A publish that
> declares only versions at or below the baseline version is not refused. See the undo section above and
> [Republish over an undo or baseline](#republish-over-an-undo-or-baseline-409-conflict).
> [verified: `BlueprintPublishOwnershipTest` `UndoneRepublishGuard.publishFromArtifact_isRefused_whenRecordWasBaselinedBelowTheDeclaredVersion`]

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `version` | int | no | Version to baseline at (defaults to `1` when absent; a non-integer value is a `400`) |
| `force` | boolean | no | `true` baselines even while a migration is `PENDING`/`MIGRATING`/`UNKNOWN` (audited); default `false` refuses with `409` |

**Response:**
```json
{
  "success": true,
  "message": "Baseline complete for 'orders_db' — now at version 3 (COMPLETED)"
}
```

> **Status-code contract — applies to every endpoint in this Schema Management group.** The schema
> failure causes implement `HttpStatusAware`, so the management error funnel renders each as an
> RFC 9457 ProblemDetail carrying its semantic status. Both the status code and the `detail` message
> are a stable contract; scripted clients may match on either.
>
> | Condition | Status | `detail` |
> |-----------|--------|----------|
> | Datasource has no schema record (every route that reads one) | `404 Not Found` | ``Schema status not found for datasource '<name>'`` |
> | `undo` or `baseline` issued against a non-leader node (#543) | `409 Conflict` | ``Schema <operation> for datasource '<name>' requires the leader node — current leader: <id>`` (leader suffix omitted when unknown) — retry against the named leader |
> | `retry` against a datasource that is not `FAILED` or `PENDING` | `409 Conflict` | ``Schema for datasource '<name>' is not in FAILED state (currently <STATUS>) — retry applies to FAILED or PENDING migrations only`` |
> | `migrate` against a COMPLETED record whose owning blueprint has ≥1 live ACTIVE slice | `409 Conflict` | ``Schema for datasource '<name>' is already COMPLETED and serving <N> active slice instance(s) — re-triggering migration would hold the next slice to activate with no automatic recovery; baseline or undo first if a re-migration is genuinely intended`` |
> | `migrate` against a record that is already `PENDING` | `409 Conflict` | ``Schema for datasource '<name>' already has a migration PENDING — re-arming to MIGRATING has no dispatch effect of its own and would strand the record with no automatic clearing path; wait for the pending migration to dispatch, or use retry if it has since failed`` |
> | `undo` against a target version with no matching `U<version>__*.sql` script in the artifact (#543) | `422 Unprocessable Entity` | ``Undo script not available for datasource '<name>' at version <version>`` — publish a blueprint revision carrying the missing script, or choose a target version the artifact can actually undo to |
> | `undo` against a version whose recorded checksum no longer matches the script content (#543) | `422 Unprocessable Entity` | ``Checksum mismatch for datasource '<name>' at version <version>: expected <expected> but found <actual>`` — the migration script was edited after being applied; restore its original content, or baseline past the drifted version |
> | `baseline` against a datasource with versioned migrations already applied past the requested version (#543) | `409 Conflict` | ``Baseline conflict for datasource '<name>': versioned migrations already applied up to version <existingVersion>`` — undo to the target version instead, or baseline at (or above) `<existingVersion>` |
> | A concurrent attempt already holds the in-process fence or the cluster-wide migration lock for the datasource (#543) | `409 Conflict` | ``Failed to acquire migration lock for datasource '<name>'`` — no operator action; retry once the in-flight attempt finishes and releases the lock |
> | The schema version record declares a migration set but carries no artifact coordinates (#543) | `422 Unprocessable Entity` | ``Migration artifact unresolved for datasource '<name>' at version <version>: <declaredMigration>`` — publish a blueprint revision recording the artifact coordinates, or re-run baseline against the datasource's actual state |
> | The resolved artifact holds no migration scripts for a datasource that declared them (#543) | `422 Unprocessable Entity` | ``Migration set unavailable for datasource '<name>' from artifact '<coords>' at version <version>`` — publish a blueprint revision whose artifact actually carries the declared migration scripts |
> | A resolved migration script's filename does not match the `V\|R\|U\|B<n>__*.sql` convention (#543) | `422 Unprocessable Entity` | ``Invalid migration filename '<filename>': <detail>`` — publish a blueprint revision with a correctly named script |
> | The physical database behind the datasource is already claimed by another blueprint's migrations (`aether_schema_owner`) | `409 Conflict` | ``Blueprint '<rejected>' rejected — the physical database behind datasource '<name>' is already migrated by blueprint '<currentOwner>' ... `` — point this blueprint's datasource config at a different physical database, or consolidate both blueprints' migrations into the owning one |
> | `undo`/`baseline` do not report completion before `SchemaPolicy#migrationTimeout` elapses (#543) | `504 Gateway Timeout` | ``Undo timed out for datasource '<name>' targeting version <version>`` / ``Baseline timed out for datasource '<name>' at version <version>`` — the fence and lock are released on timeout; a fresh call, `aether schema retry`, or a redeploy can re-attempt once whatever wedged the connector or script is cleared |
> | `?version=` / `?targetVersion=` present but not an integer | `400 Bad Request` | ``Invalid '<parameter>' parameter: '<value>' is not an integer`` |
>
> An **absent** `version`/`targetVersion` is not an error — it takes the documented default
> (`1` for baseline, `0` for undo). `undo` and `baseline` map every orchestrator failure above
> through `HttpStatusAware` (#543 replaced the prior behavior, under which neither route ever
> reached the orchestrator, so no orchestrator failure had ever surfaced through them before).
> **Two `SchemaError` variants — `MigrationFailed` and `DatasourceUnreachable` — are typed and
> `HttpStatusAware` (422 and 503 respectively) but have no construction site anywhere in this
> repository's current code, so they cannot yet surface through any route; a genuinely unmapped
> failure, or either of these two should one day be wired up, still answers `500`.
> [design intent — unverified]**
>
> **Two variants, `DatasourceOwnershipConflict` and `RepublishWouldReapply` (#834), are deliberately absent from this table** —
> they are publish-time blueprint-validation checks (the first compares datasource *names* across blueprints, the second compares
> the declared versions with a record left by `undo` or `baseline`; neither is one of these six routes' own failure modes) and are
> documented instead alongside blueprint publish. Its migration-time companion `PhysicalDatasourceOwnershipConflict` (which compares the
> underlying physical database and IS reachable from `migrate`/`undo`/`baseline` alike, via the
> shared ownership claim) is in the table above.

> **Fixed in #766 — `acquireLock`'s cross-node lock claim is a fenced compare-and-set.** Both
> `undo` and `baseline` share `SchemaOrchestratorService.acquireLock` with `migrate`. The lock
> (`SchemaMigrationLockKey`) carries a `lockVersion`; a claim writes committed+1 (or the first
> version) and the KV applier refuses a stale successor, so two concurrent dispatches cannot both
> hold it [mechanism: `SchemaMigrationLockValue implements VersionFenced`, `KVStore` stale-successor
> refusal]. Before #766 the claim was a read followed by a separate write, reproduced live on a
> 5-node Forge run (two dispatches within two seconds, the second failing on `aether_schema_history`'s
> duplicate-key constraint and marking the datasource `FAILED`; recovery was `aether schema retry`).
> **Still open — #806:** the lock TTL (5 min) is shorter than the migration timeout (15 min), so an
> expired lock can be taken over while its holder is still migrating, and `releaseLock` is an
> unfenced Remove; a holder that times out after a takeover can delete the taker's lock and re-claim.
> Until #806 lands, a migration, undo or baseline that runs longer than 5 minutes loses its lock while
> still running (concurrent dispatch itself is refused with `LockAcquisitionFailed` since #766).
>
> The leader check above `undo`/`baseline` is also check-then-act, undisclosed until now:
> `requireLeader` reads `node.isLeader()` once and lets the manager call proceed with no re-check,
> so leadership can change between that read and the call's completion. Same
> missing-compare-and-set shape as the lock race above, one layer up at the route's leader gate —
> tracked under #766 alongside the lock race rather than separately, since a real compare-and-set
> primitive is the natural fix for both.

---

## Stream Management

Endpoints for managing event streams. Streams must be created via stream configuration in blueprints.

> **Two route families, with three operations migrated.** Endpoints in this first group
> historically used flat `/api/v1/streams/{name}` addressing (single stream name, no version).
> **Stream Info**, **Partition Details**, and **Partition Replica State** were folded onto
> namespaced `(namespace, stream, version)` catalog addressing (management-api-versioning-spec.md
> §3.2, #742) -- their flat registrations are gone; the URLs below are the current catalog-form
> ones, kept in this section because the operation itself is unchanged. **Publish Event** and
> **Delete Stream** were folded the same way but with no in-place replacement here -- use
> **Publish** / **Delete Stream Version** under [Stream Namespaces](#stream-namespaces) instead.
> Every other endpoint below (List Streams, Create Stream, Read Events, Join/Leave/Status Consumer
> Group) remains on flat addressing, unaffected by this fold. The
> [Stream Namespaces](#stream-namespaces) group uses namespaced `(namespace, stream, version)`
> addressing throughout and is the surface the `aether stream` CLI drives. New integrations
> should prefer namespaced routes.

### List Streams

```
GET /api/v1/streams
```

**Auth:** ALL_AUTHENTICATED

**Response:**
```json
{
  "streams": [
    {
      "name": "events",
      "partitions": 4,
      "totalEvents": 1024,
      "totalBytes": 65536
    }
  ]
}
```

### Stream Info

```
GET /api/v1/streams/{namespace}/{stream}/{version}/info
```

**Auth:** ALL_AUTHENTICATED

**Response:**
```json
{
  "name": "events",
  "partitions": 4,
  "totalEvents": 1024,
  "totalBytes": 65536,
  "partitionDetails": [
    {
      "partition": 0,
      "headOffset": 255,
      "tailOffset": 0,
      "eventCount": 256
    }
  ]
}
```

- `totalEvents`: sum of the per-partition `eventCount` values, each reported by the partition's owner (the answering
  node's own ring only when that node IS the owner). Reflects visible events only.
- `partitionDetails[]`: `headOffset` is the owner's visible head and `eventCount` the span from `tailOffset` to it,
  as the partition OWNER reports them — never a replica ring on the answering node, which may not have
  backfilled yet. An empty partition reads `-1 / -1 / 0`.
- `totalBytes`: the answering node's allocation — NOT a stream total. Bytes are not forwarded from owners,
  so on a node that holds no ring for the stream this is small or zero while `totalEvents` is complete.
- `503`: a partition owner could not answer (unreachable, still materializing). Retry; the response never
  substitutes an empty partition, so a zero `totalEvents` is a measured zero.
- `404`: the catalog (registry entry or committed stream config) has no such stream. A node that holds none of the
  stream's partitions, or has not materialized it yet, answers like the holder (#1753, #1963): the partition count is the
  declared one, every partition is the owner's.
- **Lag window after a stream is created (same read as `.../consumers`).** `/info` and `.../consumers` read the same thing:
  each partition's bounds from its owner (`ownerBounds`, one ask per partition), after the same catalog lookup. They are not
  two views that can disagree; two requests in the window between creation and the owner's promotion are two samples of one
  moving state. A sample taken while the owner is not yet promoted (or its answer times out) is `503`; a later one reads the
  empty partition (`-1 / -1 / 0`). Neither is ever `404` for a stream the catalog holds. Retry on `503`. `[unverified: the
  probe of #3796 saw /info answer 503 while /consumers answered 200 a moment later; both sampled one owner at different
  instants, which the code supports but no test pins]`

### Partition Details

```
GET /api/v1/streams/{namespace}/{stream}/{version}/partitions/{partition}
```

**Auth:** ALL_AUTHENTICATED

**Response:**
```json
{
  "partition": 0,
  "headOffset": 255,
  "tailOffset": 0,
  "eventCount": 256
}
```

The bounds are the partition OWNER's, whichever node answers (#1753): a node that holds the stream metadata-only, or has not
materialized it, no longer answers `Stream partition is not owned by this node` or `404`. `404`: the catalog has no such
stream; `400`: the stream does not declare that partition; `503`: the owner could not answer.

### Partition Replica State

```
GET /api/v1/streams/{namespace}/{stream}/{version}/replicas/{partition}
```

**Auth:** ALL_AUTHENTICATED · **Routing:** partition HRW owner (forwarded)

Replication/backfill-health sensor for the stream-replication class (#260/#261/#333). Returns the partition's replica set as seen by the answering node's `ReplicaRegistry`, with the deterministic HRW owner resolved via the read path's owner resolver. Each replica entry carries its replication `state` (`SYNCING` / `CAUGHT_UP` / `LAGGING`), its acked `confirmedOffset`, and whether it `isHrwOwner`. To detect the #333 write-idle residual, compare a `CAUGHT_UP` replica's `confirmedOffset` against the response's `ownerHeadOffset`.

**Owner authority (read this):** the per-peer confirmed-watermark view is advanced by the owner's `DefaultReplicationManager.handleAck`, so the `ReplicaRegistry` is **authoritative only on the partition's HRW owner** — a non-owner mostly knows only itself. Since #1039 this route is therefore **owner-forwarded**: whichever node receives the request resolves the partition's HRW owner and forwards there, so a successful response carries `servedByOwner: true` and the complete replica set no matter which management port you ask. The answering node is named in the `X-Aether-Served-By` response header.

Before #1039 the route was delegate-routed (`STREAMING` task group), which landed it on an arbitrary streaming-capable node and discarded whether that node was the owner — so it answered `servedByOwner: false` with an empty `replicas` ring, indistinguishable from a genuinely empty partition. Measured on a live 5-node cluster: `servedByOwner: false` from 5 of 5 ports, the owner's own included, for a partition holding 20 events. [mechanism: the dispatch is pinned at three points, each as a DECISION and as an INVOCATION — the sending node's forwarder (`HttpForwarderPartitionOwnerTest`, which drives the public `forwardManagement` entry and asserts the resulting cluster send), the sending node's dispatch entry (`ManagementServerPartitionOwnerTest` for the decision, `ManagementServerForwardDispatchTest` for the fact that `dispatchManagementRequest` consults it), and the receiving node's owner re-check (`ForwardedOwnerGuardTest` for the decision, `ManagementForwardOwnerGuardWiringTest` for the fact that the receive path consults it). The decision/invocation split is stated because both invocation pins were absent until 2026-09-13, and a correct decision that is never called was this route's original defect. NO live-path confirmation exists yet — no multi-node run has observed `servedByOwner: true` from every port since the change, so treat the claim above as design intent until one does]

**The answer is checked twice, on both sides of the hop.** The node you address resolves the owner and forwards; the node that receives the forward re-resolves the owner from its OWN membership view and dispatches only if it resolves itself. So a `200` on this route comes from a node that considers itself the owner — `servedByOwner: false` is not reachable on the forwarded path. Skew between the two views produces a named `503`, never a confident wrong answer.

**Two failure modes are reported rather than faked:**
- `503` naming *no partition owner resolvable* — no HRW placement is computable at all (empty member view, or the bootstrap window before the first reconcile). Raised at either hop, since either node's view can be empty. The alternative, answering locally, would look exactly like an empty partition.
- `503` naming an *owner-forward loop* — two nodes' membership views disagree on the owner (A forwards to B while B resolves A, or resolves some third node C). B refuses instead of answering, and does **not** forward again: a second hop is what could cycle, and the sender has already made an owner decision, so B's disagreement IS the answer. Skew therefore terminates on a named cause in one round rather than decaying into a request-budget deadline. This endpoint is queried during failover, so skew is the normal case here. The previous hop named in the message is the peer identity the cluster transport already carries (`HttpForwardRequest.sender`), never a request header: no client-supplied header affects this endpoint's routing, and setting one has no effect.

For "what does *this* node see" — a per-node sweep during failover diagnosis — use the local variant below, which is unchanged and deliberately never forwarded.

### Partition Replica State (per-node local view)

```
GET /api/v1/streams/{name}/{partition}/replicas-local
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (answered by the receiving node, never delegated)

#490 per-node variant of the endpoint above, following the `/api/v1/cluster/membership` pattern: the node whose management port you query answers **from its own** `ReplicaRegistry` and owner resolver. Same response shape. Use it to (a) obtain the owner-authoritative view — query the `hrwOwner` node's port and expect `servedByOwner: true` — or (b) sweep every node's port to compare per-node replica views during failover diagnosis (each node reports what IT believes; divergent views are themselves the operator-meaningful signal). Snapshot read, no hot-path cost.

**Response (served by the owner — authoritative):**
```json
{
  "stream": "system:cluster-events:1.0.0",
  "partition": 0,
  "hrwOwner": "core-1",
  "servedByOwner": true,
  "ownerHeadOffset": 256,
  "earliestRetainedOffset": 0,
  "ownerActivationBlock": "",
  "replicas": [
    {"nodeId": "core-1", "state": "CAUGHT_UP", "confirmedOffset": 255, "isHrwOwner": true},
    {"nodeId": "core-3", "state": "CAUGHT_UP", "confirmedOffset": 255, "isHrwOwner": false},
    {"nodeId": "core-4", "state": "SYNCING",   "confirmedOffset": 240, "isHrwOwner": false}
  ]
}
```

| Field | Description |
|-------|-------------|
| `stream` | Partition manager's local stream name |
| `partition` | Partition number queried |
| `hrwOwner` | Resolved deterministic HRW owner node id (`""` during the bootstrap window before placement is known) |
| `servedByOwner` | Whether the answering node is itself the HRW owner — i.e. whether `replicas` is the complete authoritative view |
| `ownerHeadOffset` | The answering node's local next-expected offset (head + 1); on the owner this is the true tail used to spot a lagging `CAUGHT_UP` replica (#333) |
| `earliestRetainedOffset` | Earliest offset still retained locally (`-1` when the partition is absent/empty) |
| `ownerActivationBlock` | Why the answering node's owner promotion of the partition waits for an operator (#1555), `""` when it does not. Two causes: a live peer disagrees with the local log where both hold records (a divergent tail — neither lineage is served; pick the source with #1569's surface), or live members have not answered the promotion probe for longer than the alarm window (the partition waits for them or for an operator). A non-empty value is also raised once as a CRITICAL operator warning |
| `replicas[]` | Every registered replica for the partition, sorted by node id |
| `replicas[].state` | Replication state: `SYNCING` / `CAUGHT_UP` / `LAGGING` |
| `replicas[].confirmedOffset` | The replica's acked confirmed watermark |
| `replicas[].isHrwOwner` | Whether this replica is the resolved HRW owner |

### Entity Checkpoints

```
GET /api/v1/entity/checkpoints
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (never delegate-routed)

Per-node durable-entity checkpoint observability (#345 I3). Each node checkpoints only the partitions it
FOLDS, so a delegate's answer would describe a different node's work — query a specific node's management
port to see that node's view.

**Why this surface exists.** A checkpoint is the only thing that ever bounds an entity log: the retention
floor refuses to reclaim any segment at or above a partition's committed checkpoint, so until one is
written nothing is reclaimed at all. A checkpoint driver that silently stopped produces no immediate
symptom — writes succeed, reads succeed, failover still works — and surfaces hours later as unbounded disk
growth with nothing pointing at the cause. Before this endpoint the driver logged only FAILURES, so a
driver that never ran and one that ran perfectly produced identical output.

**What to read.** `writes` is the positive signal: it must climb while a keyspace is taking writes. Flat
`writes` under load is the fault condition. `failures` and `checkpointedThrough` localise it — a partition
whose offset stops advancing while its siblings move is stuck on its own, not cluster-wide. A partition
this node has never folded is ABSENT from `checkpointedThrough` rather than reported as `0`: "nothing to
say about it" and "checkpointed through offset 0" are different claims. An empty `keyspaces` list means
this node hosts no durable-entity keyspace — a true answer, not an error.

**Checkpoint lag (#1302).** `checkpointLag` is, per partition this node folds, the log head offset minus the
COMMITTED checkpoint in consensus KV — the pointer the retention floor and every recovery use: how far a
recovery of that partition would have to replay. It is reported only for partitions this node OWNS, and is
ABSENT (never 0) for the rest: a replica's fold is a read-side cache whose checkpoints the cluster refuses,
and a released partition leaves the map. The baseline is never this node's own recorded save — a fenced
save still resolves success, so a local record can claim coverage the cluster never committed — which is
also why a takeover raises no spurious alert: the previous owner's committed checkpoint is the baseline
from the first tick. The node's largest value is published as the metric `entity.checkpoint.lag.max` and evaluated
by the threshold alert path, with a default threshold of WARNING 5,000 / CRITICAL 10,000 records
(`[alerts] entity_checkpoint_lag_warning` / `entity_checkpoint_lag_critical`, overridable per cluster with
`POST /api/v1/thresholds`). The alert names the node; this map names the partition.

Assembled ON REQUEST from counters the checkpoint tick already maintains; no hot-path accounting is added.

**Response:**
```json
{
  "keyspaces": [
    {
      "keyspace": "orders",
      "partitionCount": 8,
      "writes": 214,
      "failures": 0,
      "checkpointedThrough": {"0": 1841, "3": 990, "5": 1502},
      "checkpointLag": {"0": 59, "3": 12, "5": 0}
    }
  ]
}
```

### Entity Keyspaces (hosting view)

```
GET /api/v1/entity/keyspaces
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (any caught-up node answers identically)

Per-keyspace HOSTING view (#634-3): which nodes hold a committed per-node registration for each
durable-entity keyspace. **`hosts[]` IS the candidate set the leader mints entity-arc owners over**
(the 02w hosting-set fix): a keyspace's partition arcs are owned by nodes from this set and no
others — before the fix ownership was minted over ALL nodes, handing partitions to nodes that had
never registered the keyspace, and the defect was diagnosed from typed write refusals instead of one
GET. This endpoint is that missing surface.

Unlike `/api/v1/entity/checkpoints` above (per-node driver state), this view is assembled from the
committed registration records in **replicated KV**, so any caught-up node answers identically — no
need to sweep ports. An empty `keyspaces` list means no node in the cluster has registered a
durable-entity keyspace.

`partitionCountsDisagree: true` marks a rolling-redeploy window: hosts declared different partition
counts for the keyspace, and `partitionCount` reports the MAX declared — arcs span the max until the
configs re-converge (the merge mirrors the ownership reconciler's own, so what you read here is what
the leader acts on). Persistent disagreement outside a deploy window means a node is running a stale
slice version.

Assembled ON REQUEST from committed records the runtime already maintains; no hot-path accounting.

**Response:**
```json
{
  "keyspaces": [
    {
      "keyspace": "orders",
      "partitionCount": 8,
      "hosts": ["core-1", "core-2", "core-3"],
      "partitionCountsDisagree": false
    }
  ]
}
```

| Field | Description |
|-------|-------------|
| `keyspaces[]` | One row per registered durable-entity keyspace, sorted by keyspace name |
| `keyspace` | The entity keyspace (its stream is `entity:<keyspace>`) |
| `partitionCount` | Declared partition count — the max across hosts while a rolling redeploy is in flight |
| `hosts[]` | Node ids with a committed registration for the keyspace, sorted — the exact candidate set entity-arc owners are minted over |
| `partitionCountsDisagree` | `true` while hosts declare different partition counts (rolling-redeploy window; arcs span the max until configs re-converge) |

---

### Stream hydration

```
GET /api/v1/streams/hydration
```

**Auth:** ALL_AUTHENTICATED · **Routing:** STREAMING task group

Per-node hydration observability for the placement-aware-stream-hydration work (#265) — the §6 regression sensor. Assembled ON REQUEST from the answering node's `StreamPartitionManager` (the live `streams` map plus the off-heap budget counters; no hot-path accounting is added). PER-NODE: `totalAllocatedBytes` / `maxTotalBytes` are that node's off-heap budget, `overBudget` its follower over-subscribe condition (`totalAllocatedBytes > maxTotalBytes` — false in steady state since increment 3 removed over-subscription), and `deferredPartitions` the node-wide count of held-but-not-yet-materialized partitions (the budget-defer sensor). Each `streams[]` row reports `partitionsDeclared` (configured partition count), `ringsMaterialized` (rings actually built on this node), `partitionsDeferred` (held partitions not yet materialized — budget-deferred per §6 or pre-membership), `floorBytesAllocated` (per-partition floor × materialized ring count), and the placement-role tally `ownerPartitions` / `replicaPartitions` / `nonePartitions` for this node.

Materialization is placement-gated (increment 2): `ringsMaterialized` drops below `partitionsDeclared` on non-replicas, and `replicaPartitions` / `nonePartitions` are non-zero on a node that is not OWNER of every partition. Per §6 (increment 3) a follower that cannot admit a held partition's floor NO LONGER over-subscribes — it holds the partition metadata-only and reports it under `partitionsDeferred` until budget frees, at which point the deferred-retry hook materializes it. This surface is how that memory win and any budget pressure are observed.

**Partition caps (increment 4, §7).** The response root also carries the derived partition-cap values: `perStreamCeiling` (the absolute per-stream partition ceiling, `1024`, enforced at create/build and re-checked pre-commit), `clusterAggregateGuard` (`100 × nodes × maxDeclaredReplicas` — the Kafka-style guard bounding aggregate ring memory, `-1` when the cluster size is unknown on a non-cluster manager), `currentAggregatePartitionSlots` (the current cluster ring-slot total `Σ partitions × replicas`), `aggregateHeadroom` (`guard − current`, `-1` when unenforced), and `configOverCeilingStreams` (count of streams whose committed config declares more partitions than the ceiling). Each `streams[].overCeiling` flags that per stream. A create breaching the ceiling or the aggregate guard is rejected PRE-COMMIT on the committing node; a follower observing an over-ceiling committed config never rejects it — it emits a `CommittedConfigOverCeiling` event and sets these flags, and materialization proceeds under the budget backstop.

**Reshuffle lifecycle (increment 5, §5/§14.2).** The response root also carries the reshuffle-lifecycle sensors: `releaseCandidates` (materialized partitions currently DEBOUNCING toward release because their placement role went NONE — a role regained within the ~10s / 2-tick window cancels the candidacy at zero cost), `releasedPartitionsSinceBoot` (running count of partition rings released on confirmed role loss, freeing ring memory + budget while KEEPING the WAL on disk), and `materializeQueueDepth` (partitions queued behind the `reshuffle_concurrency = 2` slot limit, system streams first). A release fires only once the local replica view shows ≥ the effective (clamped) RF other replicas CAUGHT_UP AND the committed ownership record names a different owner. `system:*` streams bypass the budget reject (they oversubscribe with a named event and drain first) — cluster-critical streams are never starved behind app-stream pressure.

**Response:**
```json
{
  "totalAllocatedBytes": 10641408,
  "maxTotalBytes": 134217728,
  "overBudget": false,
  "deferredPartitions": 0,
  "perStreamCeiling": 1024,
  "clusterAggregateGuard": 500,
  "currentAggregatePartitionSlots": 5,
  "aggregateHeadroom": 495,
  "configOverCeilingStreams": 0,
  "releaseCandidates": 0,
  "releasedPartitionsSinceBoot": 0,
  "materializeQueueDepth": 0,
  "streams": [
    {"stream": "orders", "partitionsDeclared": 4, "ringsMaterialized": 4, "partitionsDeferred": 0, "floorBytesAllocated": 5320704, "overCeiling": false, "ownerPartitions": 4, "replicaPartitions": 0, "nonePartitions": 0},
    {"stream": "system:cluster-events:1.0.0", "partitionsDeclared": 1, "ringsMaterialized": 1, "partitionsDeferred": 0, "floorBytesAllocated": 2660352, "overCeiling": false, "ownerPartitions": 1, "replicaPartitions": 0, "nonePartitions": 0}
  ]
}
```

| Field | Description |
|-------|-------------|
| `totalAllocatedBytes` | This node's live off-heap bytes reserved across all streams |
| `maxTotalBytes` | This node's off-heap budget ceiling |
| `overBudget` | Whether `totalAllocatedBytes > maxTotalBytes` (false in steady state since increment 3 removed over-subscription, §6) |
| `deferredPartitions` | Node-wide count of held partitions not yet materialized — the budget-defer sensor (§6) |
| `perStreamCeiling` | Absolute per-stream partition ceiling (§7) — a create/commit over this is rejected pre-commit (`1024`) |
| `clusterAggregateGuard` | Aggregate partition guard `100 × nodes × maxDeclaredReplicas` (`-1` when cluster size unknown) (§7) |
| `currentAggregatePartitionSlots` | Current cluster ring-slot total `Σ partitions × replicas` across known streams (§7) |
| `aggregateHeadroom` | Remaining aggregate slots `guard − current` (`-1` when the guard is unenforced) (§7) |
| `configOverCeilingStreams` | Count of streams whose committed config declares more partitions than the ceiling (§7) |
| `releaseCandidates` | Materialized partitions currently debouncing toward release (placement role went NONE) (§5, increment 5) |
| `releasedPartitionsSinceBoot` | Running count of partition rings released on role loss (ring + budget freed, WAL kept) (§5) |
| `materializeQueueDepth` | Partitions queued behind the `reshuffle_concurrency = 2` slot limit (system first) (§14.2) |
| `streams[].stream` | Partition manager's local stream name |
| `streams[].partitionsDeclared` | Configured partition count for the stream |
| `streams[].ringsMaterialized` | Partition rings actually built on this node (below declared on non-replicas) |
| `streams[].partitionsDeferred` | Held partitions not yet materialized — budget-deferred (§6) or pre-membership |
| `streams[].floorBytesAllocated` | Per-partition floor × materialized ring count |
| `streams[].overCeiling` | Whether this committed config declares more partitions than the per-stream ceiling (§7) |
| `streams[].ownerPartitions` | Partitions this node OWNS under the current placement supplier |
| `streams[].replicaPartitions` | Partitions this node is a non-owner REPLICA of |
| `streams[].nonePartitions` | Partitions this node neither owns nor replicates |

### Declarative Stream Consumers

```
GET /api/v1/streams/declarative-consumers
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (per-node)

**CLI:** none. This route is reachable over HTTP only.

What this node knows about declarative `[streams.X]` consumers — slice methods annotated with a `@ResourceQualifier(type = StreamSubscriber.class)` qualifier, which the runtime invokes for every event on the partitions assigned to them (#488). The declaration itself is cluster-wide committed KV, so **every node answers with the same declarations**; what differs per node is which partitions that node has actually attached.

**Which node consumes which partition (#535).** Exactly one node is assigned per `(stream, partition, consumer group)`. Given the candidate set — nodes where the declaring artifact is `ACTIVE`, intersected with the live member view — the assignee is the partition's HRW owner when the owner is in that set, otherwise the HRW pick over the set itself. An assignee that is not the owner holds no ring for the partition and reads THROUGH the owner. Before #535 the rule was owner-gating alone, which meant a slice deployed at default replication frequently had no node that both owned a partition and hosted the consumer, and such partitions were consumed by nobody while every node truthfully reported `attachedSubscriptions: 0`.

`partitionAssignments` is computed identically on every node, so a single call to any node answers "who consumes partition 3, and does it read locally?" — reads are forwarded whenever `consumerNode` differs from `ownerNode`.

`eventTypePublishable` is absent when this node cannot know: the probe needs the slice's own codec registry, which only a node hosting the slice has, so reporting `false` there would fabricate a value. A deployment still activating produces the same empty candidate set as a slice that is nowhere, so the two are reported differently — "not being consumed YET" (normal, logged at INFO) versus the `unassignedPartitions` gap (logged at ERROR).

**Guarantee.** At-least-once delivery per partition, conditional on the slice being `ACTIVE` on at least one live node. Duplicates arise from redelivery after a handler failure under `RETRY`, from the reconcile-tick window during an ownership or placement change (old and new assignee may both deliver), and from resuming at the last checkpoint rather than the last delivered offset after an ungraceful move — the checkpoint trigger is 1000 events or the checkpoint interval (1 s default, 500 ms durable-topic groups) since the last commit, evaluated on delivery only (plus one catch-up commit after a rewound resume, and dead letters), so that bound holds while the partition keeps receiving events: a partition that went quiet resumes from its last commit, and one that went quiet inside its first interval after attach has none and replays from offset 0 (#1385; a quiet partition gets no timer-started commit, the trailing commit is not implemented) — a graceful detach flushes the exact cursor, including past a delivery in flight at the detach: the flush waits up to 1 s for that delivery's handler and cursor advance, and only an event whose handler has not completed within that bound is redelivered, with a WARNING naming its offset (#1403) `[verified: aether/aether-stream/src/test/java/org/pragmatica/aether/stream/DetachAwaitsInFlightAdvanceTest.java, in-process]`. Not effectively-once: there is no fencing token on delivery, and two transiently-divergent assignment views can both deliver and both write the cursor, last write winning.

**Redelivery contract on cursor commit failure (#654).** A cursor commit is a consensus write and can fail, or simply not settle before a graceful detach needs to proceed — detach bounds the final flush to 5 seconds and treats a commit that has not settled within that bound as failed for the shutdown, even if it later succeeds. On the consumer's next attach it resumes from its LAST COMMITTED offset [mechanism: `loadCursorAndStart` unconditionally fetches and applies the last committed offset before starting delivery] and redelivers every event since — consumers must be idempotent. On failover to another node the consumer resumes from the last CONSENSUS-PUBLISHED checkpoint, not the failed-over-from node's local one — that local cursor is unreadable from any other node, so a lost publish means redelivery from that older, cluster-visible point, at least once (#488, #654 round 2). Every such failure — the local commit itself failing, or the local commit succeeding while the consensus checkpoint publish is the one that fails or does not settle — is counted in `cursorCommitFailureCount` and, while the consumer stays attached, the detail is visible on that partition's `lastCursorCommitFailure`, prefixed `local commit:` or `checkpoint publish:` so an operator never mistakes one for the other. Operator recovery: none needed for an isolated failure at one shutdown — that is ordinary at-least-once behavior; a sustained rise in `cursorCommitFailureCount` across restarts, rather than an isolated one, is the signal worth investigating (consensus write path health) [design intent — unverified].

**Cross-artifact group collision (#545).** `SubscriptionKey`/`ConsumerKey` are `(stream, partition, consumer group)` — deliberately WITHOUT the artifact, because that is the correct identity for "which physical consumer serializes reads for this group." Two DIFFERENT artifacts declaring the same `(stream, consumer group)` therefore collide at that key: sharing one group across different artifacts is not supported in this release, and neither declaration consumes until the collision is resolved (rename the group, or remove one of the conflicting declarations). `diagnostic` on BOTH colliding entries names every artifact involved, the stream, and the group — this endpoint is the only place that names it. Two VERSIONS of the SAME artifact sharing a group is NOT this case — that is the intended blue-green upgrade collapse, and consumption continues uninterrupted through it. **`GET /api/v1/blueprints/status/{id}` carries no hint of this collision**: a slice can be fully `DEPLOYED` while its declarative consumer sits idle on one, since the collision is a stream-registration fact, not a slice-instance fact.

**Assigned here, consumable nowhere (#1389).** A node can be the COMMITTED assignee for partitions while the declaring slice is not loaded on it. Nothing there can consume them, so the group's only observable used to be growing lag. Two things now report it. `attachSkippedNoLocalSliceCount` counts entries into that state, and `diagnostic` on the affected consumer names the group, stream, partitions, this node and the missing slice; the same text is logged once at `WARN` per transition. It is a `WARN` and not an `ERROR` because the COMMON cause is a descale that the leader repairs — but it is not always transient, see below: every node-side unload path that transitions the deployment away from `ACTIVE` (`handleUnloading`, `performDeactivation`) makes this node stop being a candidate, and the leader rewrites the record on its next pass. The report is deliberately suppressed for that in-flight case — it fires only while this node is STILL the computed assignee, which is the state no leader pass will repair. **This state can be PERMANENT, and that is the case worth paging on.** The repair above is conditional on the deployment leaving `ACTIVE`. The quorum-loss `suspendSlice` path unregisters the slice from invocation WITHOUT transitioning the deployment, because no write can commit without quorum, so the map keeps reporting `ACTIVE` here, this node stays the computed assignee, and **no leader pass will reassign the partition** while that lasts. The quorum's return ends it: the reactivation either restores the slice or, since #1660, commits `FAILED`, which the leader unloads and redeploys. If that `FAILED` write fails on all of its retries while the quorum holds, the node logs `CRITICAL: Failed to write FAILED state` and the state persists; nothing clears it on its own. **Operator recovery:** confirm the slice's deployment state on this node; where the map says `ACTIVE` while nothing is loaded, redeploy or unload the slice here so the leader's candidate set drops this node. A count that keeps rising while `attachedSubscriptions` stays flat is the durable-group liveness gap [design intent — unverified: pinned by `StreamConsumerManagerTest$ParkedAssignment` at unit level; not reproduced on a live cluster].

**Response:**
```json
{
  "attachedSubscriptions": 2,
  "cursorCommitFailureCount": 0,
  "attachSkippedNoLocalSliceCount": 0,
  "consumers": [
    {
      "stream": "orders",
      "configSection": "streams.orders",
      "artifact": "com.example:order-slice:1.0.0",
      "method": "onOrderPlaced",
      "consumerGroup": "orders-onOrderPlaced",
      "batchMode": false,
      "eventType": "com.example.OrderPlaced",
      "sliceDeployedLocally": true,
      "eventTypePublishable": true,
      "assignedPartitions": [
        {"partition": 0, "committedOffset": 42, "stalled": false, "lastCursorCommitFailure": "", "deadLetterInFlight": false, "retryInFlight": false, "awaitingCursorFetch": false},
        {"partition": 2, "committedOffset": 17, "stalled": false, "lastCursorCommitFailure": "", "deadLetterInFlight": false, "retryInFlight": false, "awaitingCursorFetch": false}
      ],
      "partitionAssignments": [
        {"partition": 0, "consumerNode": "node-1", "ownerNode": "node-1"},
        {"partition": 1, "consumerNode": "node-3", "ownerNode": "node-2"},
        {"partition": 2, "consumerNode": "node-1", "ownerNode": "node-4"}
      ],
      "diagnostic": "consuming partitions [2] of stream orders whose owner is another node — reads for them are forwarded to the owner"
    }
  ]
}
```

> **Empty fields are omitted.** The serializer drops empty collections and absent optionals, so a healthy
> consumer carries no `unassignedPartitions` key at all rather than `[]`, and `eventTypePublishable` is
> absent (not `false`) on a node that cannot determine it. Check for the field's PRESENCE, not for an
> empty value.

| Field | Description |
|-------|-------------|
| `attachedSubscriptions` | Subscriptions actually attached ON THIS NODE — the number of partitions assigned here, not the stream's partition count |
| `cursorCommitFailureCount` | Node-wide count of cursor commits — final flush at detach, or periodic checkpoint — that failed or did not settle within their bound (#654). Monotonic for the life of the node's runtime; keeps counting a failure after the consumer that produced it detaches |
| `attachSkippedNoLocalSliceCount` | Node-wide count of times this node was named for partitions it could NOT consume because the declaring slice is not loaded here (#1389). Counted once per declaration entering that state, and once per attach that found the slice gone mid-pass — matching the `WARN` lines one for one, NOT a partition count. Monotonic for the life of the node's runtime |
| `consumers[].stream` | Stream the consumer is declared against |
| `consumers[].configSection` | The `[streams.X]` section in the slice's `resources.toml` |
| `consumers[].artifact` | Artifact declaring the consumer |
| `consumers[].method` | The slice method the runtime invokes |
| `consumers[].consumerGroup` | Derived consumer group owning the durable cursor |
| `consumers[].batchMode` | Whether the method takes `List<T>` (delivered as singleton batches in this release) |
| `consumers[].eventType` | Declared event type |
| `consumers[].sliceDeployedLocally` | Whether the declaring slice is loaded on THIS node |
| `consumers[].eventTypePublishable` | Whether the slice's own codec registry knows the event type (#526). **Absent when this node cannot know** — the probe needs the slice's codec, which only a node hosting the slice has |
| `consumers[].assignedPartitions` | Live subscriptions on this node: `partition`, `committedOffset` (next offset to read — one past the last delivered), `stalled`, `lastCursorCommitFailure` (this partition's most recent cursor commit failure detail while attached; empty when its last commit succeeded, #654; prefixed `local commit:` when the node-local write itself failed or `checkpoint publish:` when the local write succeeded but the consensus checkpoint publish was the one recovered, #654 round 2), `deadLetterInFlight` and `retryInFlight` (#1266: the partition's delivery loop is HELD behind an outstanding dead-letter append or a scheduled retry of the head event; a frozen `committedOffset` with both `false` is a quiet partition, not a held one. A dead-letter append that has not settled is bounded at 30s, then retried with backoff; the hold clears when the append lands), and `awaitingCursorFetch` (the consumer has not STARTED: its cursor fetch keeps failing and is being retried with backoff, so it delivers nothing while looking like a quiet partition) |
| `consumers[].unassignedPartitions` | **The loud gap:** partitions no node can consume because the slice is `ACTIVE` nowhere. Absent when there is no gap. It is NOT a gap for this node to lack the slice — since #535 the owner need not host it. During a deploy the same emptiness is reported as "not being consumed YET" in `diagnostic` rather than as a gap |
| `consumers[].partitionAssignments` | Full partition→node map: `consumerNode` (who consumes it), `ownerNode` (who owns it). Reads are forwarded whenever they differ. Either is `null` during the bootstrap window; `consumerNode` is also `null` when nothing can consume |
| `consumers[].diagnostic` | Operator-facing explanation of whichever condition applies — including a #545 cross-artifact group collision, which names every colliding artifact, the stream, and the group on BOTH entries; empty when the consumer is healthy and reading locally |

An empty `consumers` list means no slice in the cluster declares a `[streams.X]` consumer — the honest answer; rows are never fabricated.

### Durable Topic Groups

```
GET /api/v1/topics/{namespace}/{topic}/{version}/groups
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (per-node)

**CLI:** `aether topics groups <namespace:topic:version>`

The consumer groups over a durable topic's backing stream (`topic:<namespace:topic:version>`), one per durable subscriber method, identified the way the runtime identifies them: `artifactBase#method` (durable-pubsub-spec §6 — the version is stripped so a redeploy keeps its cursor). The projection facade's own `name` is NOT the group; only the runtime's identity appears here (#1333).

Three kinds of fact sit in one row, with three different scopes, so read each column for what it is:

- **Cluster facts, identical from every node:** `consumerNode` / `ownerNode` (the #535 assignment, computed locally and identically everywhere), and `committedCursor` / `committedEpoch` — the group's consensus-committed checkpoint read from KV. `committedEpoch` is the rewind epoch the checkpoint was committed under, `0/0` for a group never rewound; after a rebuild it equals the token the rebuild answered with.
- **This node's facts:** `heldHere`, `liveCursor`, `liveEpoch`, `lastCursorCommitFailure` — the consumer THIS node runs for the partition. Present only where `heldHere` is `true`. `committedCursor` can LAG `liveCursor`, or be ABSENT while `liveCursor` is not: checkpoints are requested from an ack on the 500 ms / 1000-event cadence, so a partition that goes quiet keeps its committed cursor at the last cadence-triggered commit — or has none, when every event landed within 500 ms of the attach — until the next event or a graceful detach `[verified: DurableProjectionRebuildForgeTest measured 3 committed against 7 live, and none against 7, on a quiet single-partition topic]`. The lag bounds redelivery after an ungraceful move; it is not a stall.
- **The hosted projection's facts:** `projection` (its name) and, per partition, `replayState` with `nextReplayOffset` / `replayThroughOffset` while `REBUILDING`. `replayState` is `UNKNOWN` on a node that hosts no projection for the group — the store's status lives inside the slice, and a node that does not run the slice cannot see it. Ask the node named in `consumerNode`. On a node other than `consumerNode`, `LIVE` says only that the group's committed cursor passed the captured head; it does not say this node's model is complete. Read the model on `consumerNode`, and after a partition move even there it may be incomplete (#3736).

`cursorReportFailures` counts, node-wide since boot, the committed-cursor reports a hosted projection refused or threw on; a non-zero value with a projection stuck `REBUILDING` is the first thing to look at. Reports come from local commits AND from accepted checkpoints of any node, so a refusal on the assignee can be counted twice.

**Response:**
```json
{
  "topic": "com.example:projection-events:1.0.0",
  "topicStream": "topic:com.example:projection-events:1.0.0",
  "node": "node-2",
  "cursorReportFailures": 0,
  "groups": [
    {
      "consumerGroup": "com.example:orders-slice#onProjectionEvent",
      "artifact": "com.example:orders-slice:1.0.0",
      "method": "onProjectionEvent",
      "sliceDeployedLocally": true,
      "projection": "order-totals",
      "partitions": [
        {"partition": 0, "consumerNode": "node-2", "ownerNode": "node-2", "committedCursor": 6, "committedEpoch": "1/1",
         "heldHere": true, "liveCursor": 6, "liveEpoch": "1/1", "lastCursorCommitFailure": "", "replayState": "LIVE"}
      ],
      "diagnostic": ""
    }
  ]
}
```

| Field | Description |
|-------|-------------|
| `groups[].consumerGroup` | The runtime's group id, `artifactBase#method` — what `rebuild` takes and what dead-letter entries are attributed to |
| `groups[].projection` | Name of the projection attached for this group ON THIS NODE; empty when this node hosts none |
| `groups[].partitions[].committedCursor` / `committedEpoch` | Consensus-committed checkpoint (next offset to read) and the rewind epoch it carries. Absent / `""` before the first checkpoint |
| `groups[].partitions[].heldHere`, `liveCursor`, `liveEpoch`, `lastCursorCommitFailure` | This node's consumer for the partition, when it runs one; `lastCursorCommitFailure` as on [Declarative Stream Consumers](#declarative-stream-consumers) |
| `groups[].partitions[].replayState` | `LIVE`, `REBUILDING`, or `UNKNOWN` (no projection for the group hosted here). While `REBUILDING`: `nextReplayOffset` (the next offset the store will admit) and `replayThroughOffset` (the captured head it goes LIVE past). Off `consumerNode`, `LIVE` means only that the group's cursor passed the captured head, not that this node's model is complete; read the model on `consumerNode`, where after a move it may still be incomplete (#3736) |
| `groups[].unassignedPartitions`, `diagnostic` | As on Declarative Stream Consumers |

### Rebuild Projection

```
POST /api/v1/topics/{namespace}/{topic}/{version}/rebuild/{group}
```

**Auth:** ALL_AUTHENTICATED · **Routing:** LOCAL (per-node) — POST to the node that consumes the group's partitions (`consumerNode` above); any other node answers `409`

**CLI:** `aether topics rebuild <namespace:topic:version> <group>`

`{group}` is the runtime's group id, `artifactBase#method`, with the `#` percent-encoded (`%23`) — bare, an HTTP client treats it as a URI fragment and never sends it. The CLI encodes it.

Rebuilds the read model behind one consumer group's projection (durable-pubsub-spec §10, #1333), in the facade's three ordered steps: **capture** what will be replayed (per partition, the earliest retained offset through the last visible one, read from the ring this node holds), **reset** the projection store to a new generation — model cleared, REBUILDING over the captured range, in one step — then **rewind** the group's committed cursor to the start of each partition's range under a fresh rewind epoch. The rewind token is minted from the group's COMMITTED checkpoints — strictly newer than every epoch found, never a store-local counter, so a fresh store after a restart or an assignee move still mints past what the cluster holds. The rewind is a fenced KV put: `StreamCursorCheckpointValue` carries the epoch, the rewind record MINTS it (refused by the applier unless strictly newer — two rebuilds racing on the same committed state cannot both succeed; the loser's request fails), and the applier refuses any later checkpoint stamped with an older one, so a consumer still committing its pre-rewind position cannot undo the rewind `[mechanism: EpochBearing fence in KVStore.staleEpochWrite; pinned by DurableProjectionRebuildTest zombieCheckpoint_atTheOldEpoch_isRefusedByTheApplier]`. The rewound consumer is restarted by the node that runs it (on the committed checkpoint's notification, and on every 5 s reconcile pass) and resumes at the rewound position under the new epoch; every cursor it commits from then on is reported to the projection stamped with that epoch, which is what lets the store skip a replay offset that was dead-lettered and take the partition LIVE once the cursor passes the captured head.

**Response** — the new generation, the rewind token (equal to the `committedEpoch` the groups route will show) and the captured range per partition:
```json
{
  "topicStream": "topic:com.example:projection-events:1.0.0",
  "consumerGroup": "com.example:orders-slice#onProjectionEvent",
  "projection": "order-totals",
  "generation": 1,
  "token": {"generation": 1, "rewind": 1},
  "partitions": {"0": {"nextOffset": 0, "throughOffset": 5}},
  "state": "REBUILDING"
}
```

A partition with nothing visible is absent from `partitions` and LIVE from the start. `state` is `LIVE` when the captured range was empty everywhere. After a clean replay the rewound consumer checkpoints its catch-up at the head, so `committedCursor` reaches the rebuilt head without a further event.

**Refusals.** `409` when no projection for the group is attached on this node, or when this node consumes none of the group's partitions (a slice-hosting node that is not the assignee holds a projection store that never sees deliveries; rebuilding it would rewind the consuming node into a store that is not rebuilding) — the message names the node consuming each partition; also `409` when a projection on the topic exists here but cannot be attributed to the group (the slice has two durable subscribers on the topic and attached without naming the method — name it with `ProjectionRuntime.attach(projection, "method")`). A capture that cannot be answered from this node's rings, and a rewind whose put the applier refused (the projection store's generation is behind the cluster's — an in-memory store after a node restart), surface as their own causes, and nothing is touched in the first case: the capture precedes the reset by construction.

**What it does not do.** It does not redrive the dead-letter queue: a replay offset that dead-letters again is skipped on the committed cursor and stays absent from the rebuilt model until redriven (§9 redrive is a separate surface). It does not rebuild on more than one node: a projection whose store is per node (the in-memory backing) is coherent only for a single-assignee group `[design intent — unverified for a shared ProjectionStore backing, which does not exist yet]`.

### Create Stream

```
POST /api/v1/streams
```

**Auth:** OPERATOR_AND_ABOVE

Creates the stream `name` — a catalog address `namespace:stream:version` — with an optional partition
count, and registers it in the stream catalog. Since #968 this is the body-carried form of
[`POST /api/v1/streams/{namespace}/{stream}/{version}`](#create-stream-version): both write the same two stores, and
`"created"` is answered only after **both** the stream config and the catalog entry have committed
through consensus. The created stream is then visible in `GET /api/v1/streams` and
`GET /api/v1/streams/namespaces` on every node. (Before #968 this route only materialized the stream's
ring buffers and answered `"created"` for a stream no catalog read could find.)

The body carries no replication factors: a stream created here takes the committed cluster
`[replication]` defaults (#1564; built-in `replication_factor` 3, `confirmation_factor` 2), so a publish
to it needs one registered peer. See `bootstrap-config.md` and `guarantees.md` §4a.

Outcomes, by status:

| Outcome | Status | Body |
|---|---|---|
| Created — config and catalog entry both committed | `200` | `{"name", "partitions", "status": "created"}` |
| Already in the catalog (idempotent repeat, naming no partition count or the existing one) | `200` | `{"name", "partitions": <the existing count>, "status": "exists"}` |
| `partitions` differs from the existing stream's, whether the catalog holds it or only the engine does (a publish created it) | `409` | names `partitions` and both counts; nothing is registered. A body without `partitions` takes the existing count |
| `name` missing | `400` | `Missing stream name` |
| `name` is not a catalog address (a bare name such as `my-stream`) | `400` | names the `namespace:stream:version` form to retype — a bare name has no catalog address, so nothing could list, read or delete the stream it would mint |
| `name` carries a reserved stream-kind prefix (`system:`, `topic:`, `entity:`) | `400` | `ReservedStreamName`, naming the prefix; nothing is created — see [Reserved stream-name prefixes](#reserved-stream-name-prefixes-400). Runs before the existence check, so a reserved name is never answered `"exists"`. |
| `name` is an enumerated system stream (catalog spelling; the bare name is an ordinary name and not refused as one) | `405` | [`system:*` write gate](#system-write-gate-405) |
| Stream config commit failed or timed out (10 s) | `500` | the cause; nothing is registered |
| Catalog entry commit failed or timed out (10 s) | `500` | the cause; the ring stays materialized, and a retry registers it rather than failing on the half-done first attempt |

A stream declared by a blueprint follows the same rule for its partition count. After a create whose first commit
failed, a redeclaration with another count keeps the first count and logs a warning; destroy the stream and create it
again to change it.

**Request:**
```json
{
  "name": "com.example.app:orders:1.0.0",
  "partitions": 4
}
```

**Response:**
```json
{
  "name": "com.example.app:orders:1.0.0",
  "partitions": 4,
  "status": "created"
}
```

### Publish Event

Folded into the namespaced route family -- see [Publish](#publish) under
[Stream Namespaces](#stream-namespaces). The flat `POST /api/v1/streams/{name}/publish`
registration has been removed; nothing serves that path any more.

### Read Events

```
GET /api/v1/streams/{namespace}/{stream}/{version}/read/{partition}?from={offset}&max={count}
```

**Auth:** ALL_AUTHENTICATED

**Query Parameters:**
- `from` (optional, default 0) -- Starting offset
- `max` (optional, default 100) -- Maximum number of events to return
- `readPreference` (optional) -- Replica read preference hint

**Statuses:** `404` the catalog has no such stream; `400` the stream does not declare `{partition}` (a negative number, or the
declared count or more), as on `.../partitions/{partition}`; `503` the owner could not answer (retry). The declared-partition
check runs when a partition count is known (committed config, else the answering node's ring); in the window where a stream is
registered but its config is not yet committed and the node has no ring, the read goes to the owner unchecked.

**CLI:**
```bash
aether stream read <namespace:stream:version> <partition> [--since <offset>] [--limit <count>]
```

**Response:**
```json
{
  "events": [
    {
      "offset": 0,
      "data": "<base64-encoded-payload>",
      "timestamp": 1711234567890
    }
  ]
}
```

### Delete Stream

Folded into the namespaced route family -- see
[Delete Stream Version](#delete-stream-version) under [Stream Namespaces](#stream-namespaces).
The flat `DELETE /api/v1/streams/{name}` registration has been removed; nothing serves that path
any more.

### Join Consumer Group

```
POST /api/v1/streams/groups/join
```

**Auth:** OPERATOR_AND_ABOVE

Registers a consumer in a consumer group on the given stream. Idempotent — re-joining the same
`(groupId, consumerId)` pair refreshes the binding.

**What this does and does not do (#2201).** Join and leave maintain the group's member list and rewrite one
assignment record per partition (`ConsumerGroupKey`, round-robin over the members, written by the leader's
`ConsumerGroupCoordinator`). Nothing in the stream read path consults those records
(`ConsumerGroupRegistry.partitionsFor` and `assignmentsFor` have no production caller), so a join or leave does
not change which events any consumer receives. Declarative `[streams.X]` consumers do not use this API at all
(see "Which node consumes which partition" below). The response lists the group's members (`consumerId`,
`nodeId`), not partitions.

**Request:**
```json
{
  "groupId": "orders-workers",
  "streamName": "orders",
  "partitionCount": 4,
  "consumerId": "worker-1"
}
```

**CLI:** none. This route is reachable over HTTP only.

**Response:**
```json
{
  "groupId": "orders-workers",
  "streams": {
    "orders": [
      {"consumerId": "worker-1", "nodeId": "<node-id>"}
    ]
  }
}
```

### Leave Consumer Group

```
POST /api/v1/streams/groups/leave
```

**Auth:** OPERATOR_AND_ABOVE

Removes a consumer from a consumer group on the given stream. Idempotent — leaving an
already-absent consumer is a no-op.

**Request:**
```json
{
  "groupId": "orders-workers",
  "streamName": "orders",
  "consumerId": "worker-1"
}
```

**CLI:** none. This route is reachable over HTTP only.

**Response:** Same envelope as join — the post-departure `GroupStatusResponse`.

### Consumer Group Status

```
GET /api/v1/streams/groups/{id}
```

**Auth:** ALL_AUTHENTICATED

Returns the per-stream members of the given group (`consumerId` and the `nodeId` that registered it). The
response covers every stream the group is bound to. It does not list partitions: see the note under Join Consumer Group.

**CLI:** none. This route is reachable over HTTP only.

**Response:**
```json
{
  "groupId": "orders-workers",
  "streams": {
    "orders": [
      {"consumerId": "worker-1", "nodeId": "<node-id>"},
      {"consumerId": "worker-2", "nodeId": "<node-id>"}
    ]
  }
}
```

### Stream Consumers

```
GET /api/v1/streams/{namespace}/{stream}/{version}/consumers
```

**Auth:** VIEWER. Per-partition offsets of one stream version, as each partition's OWNER reports them (#1753, #1963), so
the answer does not depend on which node receives the request. The address is validated first (a malformed address is
`400`); a stream the catalog does not have is `404`; an owner that cannot answer is `503`. Served by `StreamApiRoutes`
since #1753 (the route and its path are unchanged). In the window right after a stream is created it can answer `503` or an
empty partition for the same reason `/info` does (see the lag-window note under [Stream Info](#stream-info)); both read the
owner's bounds.

**Response:** `{"name": "<namespace:stream:version>", "partitions": [{"partition": 0, "headOffset": 0, "tailOffset": 41, "eventCount": 42}]}`

### Raw Engine-Key Reads (reserved-kind streams)

```
GET /api/v1/engine-streams/{engineKey}/events?fromOffset={n}&maxEvents={k}
GET /api/v1/engine-streams/{engineKey}/consumers
```

**Auth:** VIEWER. The streams the runtime provisions under a reserved kind prefix (`topic:<ns>:<topic>:<ver>` for durable topics,
`entity:...`) have a four-part engine key, which the `{namespace}/{stream}/{version}` form of the routes above cannot
carry (#1399). These two routes take the key raw, as ONE path segment, and answer as `.../events` and `.../consumers` do: the same catalog lookup (a key the catalog
does not hold is `404`) and the same `503` when the owner cannot answer, on whichever node receives the request.
`/events` returns the window the partition owner's ring serves for `fromOffset` and `maxEvents` (`maxEvents` is clamped to
1000 per page; `hasMore` says whether more follow), and `/consumers` the owner's `(head, tail, count)` per partition. The
event response's `address` is the engine key. Any engine key the catalog holds is accepted, including a three-part catalog
address. Read-only: there is no raw-key write route, and a write verb on these paths is `405` with `Allow: GET`.

**CLI:** none. These routes are reachable over HTTP only; the `aether stream` commands address a stream by its full catalog address.

---

## Stream Namespaces

Namespaced stream routes address a stream by its fully-qualified `(namespace, stream, version)`
triple. They back the `aether stream` CLI command group and the stream-namespaces registry. The
namespace partitions the global stream key space; `system` is reserved for framework-internal
streams (see the **`system:*` write gate** below).

All routes below are members of the `STREAMING` task group and are forwarded to the owning node.
Path parameters appear in route order as `{namespace}/{stream}/{version}` (version is the
`MAJOR.MINOR.PATCH` schema version).

### List Registered Streams (namespaced)

```
GET /api/v1/streams[?namespace={ns}&limit={n}&cursor={c}]
```

Snapshot of all registered stream versions across the namespace registry
(`{"streams": [{namespace, stream, version, refCount, registeredAtEpochMs}]}`). The optional
`namespace` query parameter filters to a single namespace and `limit` caps the number of entries
returned. `cursor` is accepted but not applied: the route returns the (capped) snapshot, not pages.

### List Versions

```
GET /api/v1/streams/{namespace}/{stream}
```

Lists all registered versions of a given `(namespace, stream)`
(`{"namespace", "stream", "versions": [{namespace, stream, version, refCount, registeredAtEpochMs}]}`).
An unregistered `(namespace, stream)` answers `404`.

### Latest Version

```
GET /api/v1/streams/{namespace}/{stream}/latest
```

Resolves the highest registered version for a `(namespace, stream)`; the response has the shape of
[Stream Metadata](#stream-metadata).

### Stream Metadata

```
GET /api/v1/streams/{namespace}/{stream}/{version}
```

Returns the registry entry for an exact stream version (config, partitions, retention, reference
count, `registeredBy`, `registeredAtEpochMs`).

### Read Events (tail polling)

```
GET /api/v1/streams/{namespace}/{stream}/{version}/events?fromOffset={n}&maxEvents={k}
```

Paginated event read used by `aether stream tail`. Returns a page of events plus `nextOffset`
and `hasMore`. `maxEvents` is server-capped (1000). A streaming `tail` subscription
(SSE/WebSocket) over `/api/v1/streams/{namespace}/{stream}/{version}/tail` is **deferred to issue #212**; polling `/events` is
the supported tail mechanism today.

### Tail (reserved)

```
GET /api/v1/streams/{namespace}/{stream}/{version}/tail
```

Reserved for the deferred SSE/WebSocket subscription (#212); the route is registered and answers
`501 Not Implemented`, with a message that names the polling `/events` form. Operators tail via polling
`/api/v1/streams/{namespace}/{stream}/{version}/events` in the interim.

### Create Stream Version

```
POST /api/v1/streams/{namespace}/{stream}/{version}
```

**Auth:** OPERATOR_AND_ABOVE. Materializes the stream under the address's engine key and registers
an `OPERATOR` catalog entry (`aether stream create`). Idempotent: an already-registered address
reports `"exists"`. Optional body `{"partitions": <int>}`: a count other than the existing stream's is refused with
`409 Conflict` naming both, also when the engine holds the stream and the catalog does not yet (a publish created it), and
nothing is registered; a body without it takes the existing count. An address whose engine key carries a
reserved stream-kind prefix — a `topic` or `entity` namespace — is refused with `400 Bad Request`
before anything is materialized or registered; see
[Reserved stream-name prefixes](#reserved-stream-name-prefixes-400). A `system`-namespace address
reduces to its bare name (the flat operator-stream spelling) and is not reserved.

`"created"` is answered only after both the stream config and the catalog entry have committed
through consensus (#968: the catalog put used to be fired without awaiting it, so a refused or
timed-out commit still answered `"created"`). A catalog commit that fails or times out (10 s) is a
`500` carrying the cause; the ring stays materialized and a retry registers it.

### Publish

```
POST /api/v1/streams/{namespace}/{stream}/{version}/publish
POST /api/v1/streams/{namespace}/{stream}/{version}/publish-batch
```

**Auth:** OPERATOR_AND_ABOVE. Publishes one event (or a batch). **Writes to `system:*` streams
are rejected with `405 Method Not Allowed`** — see below.

Body: `{"data": "<base64>", "partition": <int>}`. `partition` is optional; omitted, it defaults
to **partition 0** (unchanged pre-#524 behavior). **This path does no key-based routing** — unlike
an app publish (#507), which extracts `@PartitionKey` from a typed event, Management-API publish
writes untyped bytes with no event class to read a key from, so an explicit `partition` here is
the operator naming a target directly. A `partition` outside `[0, partitionCount)` for the stream
is rejected with `400 Bad Request`, naming the valid range — never a silent write to partition 0,
never `500`. `[mechanism: ManagementServerError.InvalidPartition, ProblemResponses HttpStatusAware
dispatch]` That `400` is the single publish; the batch form reports the same condition per item as
`NOT_ATTEMPTED` inside a `207` — see below.

A publish refused before the append because fewer than `confirmation_factor − 1` peers are registered
for the partition — typically the FIRST publish to a stream that publish auto-creates, whose replica set
registers only after its config commits (the default `confirmation_factor` is 2 since #1564) — answers
**`503 Service Unavailable`** (`PublishRetryable`, naming the stream). Nothing was written; retry. This holds on the
partition's owner and on a non-owner that forwards the publish: the owner answers the forward as retryable, so the
forwarder bounded-retries and then answers 503 too. The batch form reports the item `OUTCOME_UNKNOWN` with the cause —
conservative, since nothing was written, but a batch item does not distinguish a refusal before the append from an
unknown outcome after it; a retry with the same message ID is safe either way.
The same `503` answers the other owner-side refusals that precede any append (#1944): the node has not applied the
stream's committed config yet (`Stream config not yet visible on this node: <stream>`, typically a freshly started or
replaced node), the owner has not finished promotion, or this node is not the committed owner. All three clear within
seconds; retry. The mapping is an allow-list of pre-append refusals, not every transient cause: a timeout can follow a
write and keeps its own status. No `Retry-After` header is set on this path.
`[mechanism: ManagementServerError.PublishRetryable, StreamForwardHandler retryable floor refusal; pinned by
StreamApiRoutesPublishPartitionTest, StreamForwardHandlerTest, #1944 pins in StreamApiRoutesPublishPartitionTest]`

When the stream's partition count cannot be determined — the auto-create guard could not
materialize the stream locally (capacity exhausted, or `STRONG` consistency requiring AHSE
storage) — the request is rejected with `409 Conflict`, naming the stream and the underlying
cause, rather than validated against a guessed count. `[mechanism: ManagementServerError.StreamUnavailable,
ProblemResponses HttpStatusAware dispatch]` The batch form answers the same way: a stream-level `409` (or a
reserved-name `400`) is the batch's own status, checked once before any item is written; per-item
`NOT_ATTEMPTED` is partition-level only — see below.

The auto-create never fabricates a stream under a reserved stream-kind prefix: a publish to a `topic`
or `entity` namespace address with no committed config is refused with `400 Bad Request`
(`ReservedStreamName`) instead. A committed config under such a name belongs to the real resource and
is adopted as usual. `[mechanism: ReservedStreamNames.requireUnreserved on the management-default
branch only]`

**A non-empty `publish-batch` ensures the stream once, before any item is written.** A stream-level
failure (a reserved name `400`, or an unavailable stream `409`) fails the whole batch with its own
status and writes nothing. An empty batch publishes nothing and creates no stream. `[mechanism:
publishMany runs ensureStreamExists before the per-item fan-out, and only when there are items]`

**Batch publish is not atomic, and the response says per item what happened (#1342, #1354).** `publish-batch`
validates and writes each item independently and concurrently. **The status says whether every event landed: `200`
only when every item is `PUBLISHED`; anything else is `207 Multi-Status`, with the same body.** The top-level
`published` / `notPublished` counts and one outcome per item, in request order, come back for every batch that
ran, partial included. "Ran" means the route processed the batch past the stream-level check above: a batch in
which NO item passed the PARTITION-level admission answers `207` with `published: 0` and every item
`NOT_ATTEMPTED`; a stream-level refusal is the batch's own status (CTO ruling, #1342 × #1299; before #1342 the
all-rejected case answered `500`).

| Batch outcome | Status |
|---|---|
| every item `PUBLISHED` | `200` |
| an empty batch (no item, none unpublished; nothing is written or created) | `200` |
| at least one item `NOT_ATTEMPTED` or `OUTCOME_UNKNOWN`, partial or `published: 0` | `207` |
| stream-level refusal: a reserved name | `400` |
| stream-level refusal: an unavailable stream | `409` |

```json
{"address":"acme:orders:1.0.0","published":1,"notPublished":1,
 "outcomes":[{"index":0,"status":"PUBLISHED","offset":41},
             {"index":1,"status":"NOT_ATTEMPTED","cause":"Partition 4 is out of range; this stream has partitions [0, 4)"}]}
```

- `PUBLISHED`: durably in the log at `offset`.
- `NOT_ATTEMPTED`: rejected before any write for a partition-level reason (out of range) — not in the log,
  safe to retry.
- `OUTCOME_UNKNOWN`: the write was refused or timed out, before or after the local append (#1236) — the
  caller cannot tell which, so it may be in the log; retrying it can duplicate.

A client that matched exactly `200` must also accept `207`, and must read `notPublished` and the per-item outcomes
to learn which events to retry. Before #1354 every batch the route ran answered `200`, so a partial batch looked
like success to a client that read only the status; before #1342 the response on a partial batch was the first
failure alone, and the offsets of the items that had landed were discarded. The status is derived in ONE place,
`PublishBatchResponse.httpStatus`, as a function of the item statuses; `ManagementRouter` writes the status a
`StatusBearingResponse` value declares and `200` for every other success, so no route call site picks a status.
An empty batch answering `200` is a reading of "not fully `PUBLISHED`", not a stated ruling.
`[mechanism: publishMany fires every item concurrently via Promise.allOf with no short-circuit; each item's Result
becomes its own PublishItemOutcome; PublishBatchResponse.httpStatus allMatch PUBLISHED -> 200 else 207]`
`[verified: StreamApiRoutesPublishBatchTest — the real route through ManagementRouter, asserting the written status
and JSON for a partial batch of three, a batch with none published, an OUTCOME_UNKNOWN-only batch, a full batch and
an empty batch]`

### Delete Stream Version

```
DELETE /api/v1/streams/{namespace}/{stream}/{version}
```

**Auth:** OPERATOR_AND_ABOVE. Force-purges a specific stream version. Rejected for `system:*`.
Same path as [Stream Metadata](#stream-metadata) — `GET` reads, `DELETE` purges; no separate verb
segment disambiguates them.

### Consumer Groups (namespaced)

```
GET    /api/v1/streams/{namespace}/{stream}/{version}/groups            # list groups
POST   /api/v1/streams/{namespace}/{stream}/{version}/groups            # create a durable group
DELETE /api/v1/streams/{namespace}/{stream}/{version}/groups/{group}    # delete a group
```

Create and delete are **OPERATOR_AND_ABOVE** and are subject to the `system:*` write gate.
Create takes the body `{"groupId": "<id>", "initialPosition": "<position>"}` and answers
`{"address", "groupId", "status": "created"}`; only `groupId` is read, `initialPosition` is accepted
and not applied. Delete answers `{"address", "groupId", "status": "deleted"}` after removing the
group's consumers on that stream version, or `404` for an unknown group. Deleting a group releases
its reference on the stream version. The list route answers `{"address", "groups": []}` for a valid address: it
does not enumerate groups today (use [Consumer Group Status](#consumer-group-status) or
`GET /api/v1/streams/{namespace}/{stream}/{version}/consumers`).

### Namespace Registry Lookup

```
GET /api/v1/streams/namespaces
GET /api/v1/streams/namespaces/{address}
```

Read-only views served **locally on every node** (target `LOCAL`) — non-governor nodes answer
these from replicated registry state (see [Stream metadata registries](#stream-metadata-registries)).
The first returns all registry entries (`{"entries": [...]}`); the second is an exact lookup by the
full `namespace:stream:version` address as ONE path segment (`{"entry": {...}}`), returning `404` when the address is
not registered. Each entry carries `namespace`, `stream`, `version`, `registeredBy`,
`registeredAtEpochMs`, and `refCount`.

### `system:*` write gate (405)

Mutating HTTP requests (`POST`/`PUT`/`PATCH`/`DELETE`) that target a stream in the `system`
namespace are rejected with **`405 Method Not Allowed`, regardless of role** — even when
management security is disabled. The check runs ahead of the role/auth pipeline in
`ManagementServer`, so it short-circuits before role evaluation.

Each identity-bearing write route — the catalog-form
`STREAMS_PUBLISH`/`STREAMS_PUBLISH_BATCH`/`STREAMS_DELETE`/`STREAMS_GROUP_CREATE`/`STREAMS_GROUP_DELETE`
(`STREAMS_PUBLISH_BATCH` joined the set with #742; until then the batch form wrote where the single
form was refused) —
resolves its target through the same `ManagementRoute` route-match the real dispatch path uses
(never a raw path-segment scan), reduces the match to an engine key, and rejects when that key
names one of `SystemStreams.ALL`. A route match whose params fail to resolve to a valid identity
(e.g. a malformed version) fails closed — denied, not passed through.

`STREAM_CREATE` is excluded from this **pre-auth, path-based** gate: its target name is a JSON
body field (`StreamCreateRequest`), not a path param, so the gate — which resolves identity from
route-match + path params only, by design (no parallel body parser) — structurally cannot see it.
CREATE is protected instead by a **separate, post-auth, handler-level guard**: `StreamRoutes`
rejects a reserved system-stream name unconditionally, as the first statement of the sole method
that ever mints a stream, before any state change. This closes the window `createStreamWithConfig`'s
idempotent create-if-absent behavior does not cover on its own — a create racing ahead of
`SystemStreamBootstrap` registering `SystemStreams.ALL` at cluster startup would otherwise find no
existing stream and mint a caller-controlled config under the reserved name. Being honest about the
mechanism: this protection runs **after** authentication, not before it — auth level does not
change the outcome (an authenticated caller with full privileges naming a framework stream in the
body is rejected the same as anyone else), but it is not the same short-circuit-before-role-check
guarantee the path-based gate above gives the other write routes.

`CONSUMER_GROUP_JOIN`/`CONSUMER_GROUP_LEAVE` carry their target
stream name in the request body rather than the path, so this path-only gate cannot see them. Since
#742 they are protected the same way `STREAM_CREATE` is: a post-auth, handler-level guard in
`StreamRoutes#joinGroup`/`#leaveGroup` that refuses a reserved system stream name before the
coordinator is called (`405 Cannot join or leave a consumer group on a reserved system stream` — the
same status this gate answers with). The body name is canonicalized the way this gate canonicalizes
a path — the catalog spelling `system:cluster-events:1.0.0` is the engine key, and the
predicate runs on it — so the catalog spelling is refused; the bare name `cluster-events` is an ordinary
stream name and is not (#1338); a missing name is
`Missing stream name`. The evidence question that ticket was filed on was answered: joining/leaving
does mutate state — both call `rebalance`, which proposes replicated KV assignment records under the
named stream.

Reads of `system:*` streams (e.g. `system:cluster-events:1.0.0`) are unaffected; only writes are gated.
The compile-time SPI split already blocks application code from producing into system streams;
this is the HTTP-path guard. Since #1338 the refusal is also applied where a write is appended (the stream
write router and the owner's append), with `405` and `SystemStreamWriteRefused`, so a slice that binds a
system stream through a blueprint `External` source gets a read-only stream, and a forwarded write to a
system stream is refused at the owner unless the frame carries the sending node's system-writer claim.

### Reserved stream-name prefixes (400)

A stream's kind is carried by its engine-name prefix, and runtime rules key off it:

- `system:` — system streams, named from their `system`-namespace address;
- `topic:` — durable topics and their DLQs (`DurableTopicNames`);
- `entity:` — entity keyspace logs (`EntityPartitionArc`).

Only internal provisioning creates streams under these prefixes. Every Management-API path that could
mint a stream refuses such an engine name with **`400 Bad Request`** and a
`ReservedStreamName` problem naming the stream and the prefix. Nothing is created or registered. The
paths are:

- `POST /api/v1/streams` (body name);
- `POST /api/v1/streams/{namespace}/{stream}/{version}` (engine key);
- the publish auto-create fallback, for both `publish` and `publish-batch`.

On the two create routes the refusal runs **before** the existence check. An existing reserved name is
refused, never answered with `"exists"`, so the API is not an oracle for which internally provisioned
streams exist.

Blueprints are covered as well. A `[streams.X]` section whose `source` names a `topic` or `entity`
namespace address would otherwise make the slice's stream factories mint that stream. The blueprint
validator rejects such a section under rule `source-reserved-kind`, so the stream is never minted, and
since #1336 the deploy refuses the blueprint with `422` naming that rule and section — the same typed
refusal as the routes above, instead of the earlier silent empty-bindings publish. A
`system`-namespace source is exempt: it is a read-only reference to a stream the runtime already provisioned (#1338).
System streams are read-only to blueprints, slices and the Management API: a write to a `system:` stream from
anything but the node's own system publisher is refused with `405` (`SystemStreamWriteRefused`), and a catalog
create in the `system` namespace is refused as a reserved kind. A `system` source declared with a writing role (`producer`, `both`) is refused at deploy under rule
`source-system-not-consumer`.

Without the refusal, a stream minted ahead of the real resource would plant an operator-chosen config
(partitions, replication factors, retention) that the resource later finds already in place. For
`entity:`, the name can even exactly match a real keyspace log, because keyspace names may contain `:`.
`[mechanism: the prefixes are declared once as StreamEngineKey.RESERVED_KIND_PREFIXES and pinned against
their canonical owners; ReservedStreamNames.requireUnreserved runs before each Management-API mint, and
the blueprint parser refuses a reserved External source]`

Reads are unaffected. The `405` refusal of the enumerated system streams
([`system:*` write gate](#system-write-gate-405)) still applies first.

### Stream metadata registries

Stream metadata is held in **two complementary, consensus-replicated registries** (issue #215):

- **`StreamConfigKey`** (`stream-config/{stream}`) — a flat per-stream record of config,
  retention, and partition count. Each node hydrates it locally via `onStreamConfigPut` as the
  consensus log is applied, so the live stream stack can read config without a registry round-trip.
- **`StreamRegistryKey`** (`stream-registry/{namespace}/{stream}/{version}`) — the namespaced
  registry entry carrying the consensus-mediated reference count and registration metadata, read
  directly from the replicated KV store.

Because both registries are replicated through consensus, **non-governor nodes serve stream
metadata (and the `/api/v1/streams/namespaces` views) from local replicated state** rather than
forwarding to the governor — the #215 fix that gave every node a durable, consistent view of the
stream registry.

---

All errors return JSON with an `error` field:

```json
{
  "error": "Invalid artifact format"
}
```

Common HTTP status codes:
- `400 Bad Request` -- Invalid request format or missing required fields
- `401 Unauthorized` -- Missing or invalid API key (when authentication is configured); carries `WWW-Authenticate`, with `error="invalid_token"` for an invalid key
- `403 Forbidden` -- Valid API key whose role lacks permission
- `404 Not Found` -- Resource not found
- `500 Internal Server Error` -- Server error

---

## App HTTP Security

The app HTTP server (serving slice-generated endpoints) supports configurable authentication. Three security modes are available:

### Security Modes

| Mode | Header | Description |
|------|--------|-------------|
| `api-key` | `X-API-Key` | Reuses management API key infrastructure (**default** when `security_mode` is omitted — issue #290, "secure by default"; a fresh cluster with no provisioned key auto-generates one ADMIN key on first leadership and prints it once, see [SECURITY.md](../../../SECURITY.md#default-security-posture-management-api)) |
| `jwt` | `Authorization: Bearer <token>` | JWT with JWKS validation (RS256/ES256) |
| `none` | -- | No authentication — must be set explicitly; dev/eval only, never for anything reachable over an untrusted network |

**This setting is the default for the Management API.** Unless `[management] security_mode` is set, whatever mode is chosen here arms (or, for `none`, opens) the management plane too, and the two planes authorize on different axes (`roles` here, `authorization_role` there). See [Management security mode and the shared keys](#management-security-mode-and-the-shared-keys).

### Health Endpoint Bypass

Health endpoints always bypass authentication regardless of security mode:
- `GET /health/live` -- Liveness probe
- `GET /health/ready` -- Readiness probe

### SecurityContext Propagation

When authentication succeeds, a `SecurityContext` is created and propagated to slice handlers via `SecurityContextHolder`. The context contains:
- **Principal** -- authenticated identity (API key name or JWT subject)
- **Roles** -- assigned roles (`ADMIN`, `SERVICE`, etc.)
- **Claims** -- additional metadata (JWT claims when using JWT mode)
- **AuthorizationRole** -- hierarchical role for RBAC (`ADMIN`, `OPERATOR`, `VIEWER`)

Slice handlers can access the security context to make authorization decisions.

### Configuration

#### Mode: API Key (Default)

Reuses the same `api-keys` configuration as the management API. Requests must include an
`X-API-Key` header. `security_mode` defaults to `api-key` when omitted (issue #290). If no key is
provisioned, the first elected leader generates one random ADMIN key on first startup and prints
it once, prominently, to its log -- capture it, since it is not retrievable afterward except by
rotating it via `/api/v1/cluster/keys`. It is not created again while the cluster has an ADMIN key record, see
[When no stored ADMIN key is valid](#when-no-stored-admin-key-is-valid).

```toml
[app-http]
enabled = true
port = 8070
# security_mode omitted -> defaults to "api-key"

# Simple key list (all keys get ADMIN authorization)
api_keys = ["my-secret-key-1", "my-secret-key-2"]
```

Or with rich key configuration including RBAC roles:

```toml
[app-http]
enabled = true
port = 8070
security_mode = "api-key"

[app-http.api-keys.my-admin-key]
name = "admin-service"
roles = ["admin"]
authorization_role = "ADMIN"

[app-http.api-keys.my-viewer-key]
name = "monitoring"
roles = ["service"]
authorization_role = "VIEWER"
```

#### Mode: JWT

Token-based authentication using JWKS (JSON Web Key Set) for public key validation. Supports RS256 and ES256 algorithms using JDK crypto (no external libraries).

```toml
[app-http]
enabled = true
port = 8070
security_mode = "jwt"
jwks_url = "https://auth.example.com/.well-known/jwks.json"
issuer = "https://auth.example.com/"
audience = "my-api"
role_claim = "role"
jwks_cache_ttl_seconds = 3600
```

#### Mode: None

On the application plane, `none` serves routes whose policy is unspecified or `public`, and refuses auth-requiring routes outright with `401 NO_VALIDATOR_CONFIGURED`; there is no system principal for a request to assume.

**`none` also opens the Management API completely unless `[management] security_mode` says otherwise.** With `[management] security_mode` absent the management plane inherits this mode (see [Management security mode and the shared keys](#management-security-mode-and-the-shared-keys)), so under `none` no validator is consulted on any management path: every operation (cluster changes, node shutdown, config, blueprint deploy), the websocket feeds, and `PUT /repository/...` artifact pushes (code the cluster will load) are served to any caller that can reach the management port. Setting `none` for a local app-HTTP development setup therefore opens cluster operations too, unless you also set `[management] security_mode = "api-key"`. Must be set explicitly (`security_mode = "none"`); it is never the default. Appropriate only for a single-node local/dev instance, never for anything reachable over an untrusted network -- see the
[Bootstrap Config Reference](bootstrap-config.md#a-security_mode--none--why-deveval-bootstrap-needs-it)
for why the dev/eval bootstrap path uses it and what it gives up.

```toml
[app-http]
enabled = true
port = 8070
security_mode = "none"
```

| Field | Required | Default | Description |
|-------|----------|---------|-------------|
| `jwks_url` | Yes | -- | JWKS endpoint URL for public key fetching. With `security_mode = "jwt"` and an enabled app-http server, a missing `jwks_url` fails config validation, so the node refuses to start with exit code 65 (#909, #2052); cluster bootstrap rejects it as PF-34 |
| `issuer` | No | _(skip validation)_ | Expected `iss` claim value |
| `audience` | No | _(skip validation)_ | Expected `aud` claim value |
| `role_claim` | No | `"role"` | JWT claim name for role extraction |
| `jwks_cache_ttl_seconds` | No | `3600` | JWKS key cache TTL in seconds |

### Request Size Limits

The app HTTP server enforces a configurable maximum request body size:

```toml
[app-http]
enabled = true
max_request_size = "5MB"
```

The `max_request_size` field accepts human-readable data size values:

| Format | Example | Bytes |
|--------|---------|-------|
| `KB` | `"512KB"` | 524,288 |
| `MB` | `"5MB"` | 5,242,880 |
| `GB` | `"1GB"` | 1,073,741,824 |

Default: `10MB` (10,485,760 bytes). This is the default body limit of every route that does not declare its own `max_size` (see [Per-route limits and upload routes](#per-route-limits-and-upload-routes)). Requests exceeding the limit receive `413 Request Entity Too Large`, over HTTP/1.1 and HTTP/3 alike. A plain integer is read as a byte count. A request forwarded to the node serving its route must also fit one cluster frame (32 MiB less a 64 KiB reserve); a larger one receives `413` with a detail saying it is too large to forward, and is not sent.

#### Read timeout and minimum body rate

```toml
[app-http]
read_timeout = "60s"     # Default: 60s. Zero disables the idle clock (see the abort-wait floor below).
min_body_rate = "1KB"    # Bytes per second. Default: 1KB. Zero disables.
```

Both bounds apply the same way over HTTP/1.1 and HTTP/3.

- `read_timeout` is an idle bound: a request that receives no body byte for this long is refused. Over HTTP/1.1, a connection that is silent for this long while no response is pending (a stalled body, an idle keep-alive connection) is closed. Over HTTP/3, a request stream whose body is silent this long receives `408 Request Timeout` and its input is reset. Upgraded WebSocket connections are exempt.
- A zero `read_timeout` disables the idle clock only. When the server ends a streamed request while the upload sink is still working on a chunk, it waits for that chunk for at most `read_timeout`, or 30 s when `read_timeout` is zero: the abort deadline keeps a 30 s floor, so a hung sink never holds the request's admission forever.
- `min_body_rate` bounds a client that trickles just inside the idle bound. After a 10 s grace from the start of the request, the body's bytes are averaged over each 10 s window. A body arriving below the rate is refused: over HTTP/1.1 the connection is closed, and over HTTP/3 the request receives `408` and its stream input is reset. A slow upload above the rate completes however long it takes.

#### Request trailers

Request trailers (an HTTP/1.1 chunked trailer section, or an HTTP/3 HEADERS frame after the body) are accepted but not delivered to the handler, over HTTP/1.1 and HTTP/3 alike: a request exposes only its headers and body. A request-trailers API is tracked as #2310.

#### Per-route limits and upload routes

The app listener decides what to do with a request from its HEADERS alone, before it reads any body byte, over HTTP/1.1 and HTTP/3 alike. It resolves the route, applies the route's security policy (authentication and the role check) and then the route's limits. A request that fails authentication, or is over a limit, is answered at once and its body is never read:

- **Auth before body.** An unauthenticated request to a protected route is answered `401` (`403` for a missing role) on its headers. A client that sent `Expect: 100-continue` is never told to continue. The connection is closed without reading the body.
- **Per-route body limit.** A route declares `max_size` in `routes.toml` (see below). A declared `Content-Length` over the limit is answered `413` on the headers. A body without one (chunked on HTTP/1.1, an HTTP/3 stream with no `content-length`) is answered `413` at the byte that crosses the limit. Either way the connection is closed within about a second, and the rest of the body is never read into memory. A route that declares no `max_size` takes `[app-http] max_request_size`.
- **The ceiling.** `[app-http.upload] max_size_ceiling` caps what any route may declare: the limit in force is the smaller of the route's `max_size` and the ceiling, and never more than one in-memory array can hold (2 GiB less 8 bytes). The ceiling defaults to 256 MiB until streaming storage exists, because every upload body is held in memory (see the known limits below). A `Content-Length` above the limit in force, including one above 2 GiB, is answered `413` on the headers, whatever the route declares.
- **Ingress that does not host the route.** The limits travel with the replicated route entry, so a node that forwards a request enforces them before it reads the body, with the strictest limits any serving node declared.

An **upload route** is one whose `consumes` is binary or multipart. It additionally takes concurrency caps and its own timing bounds:

```toml
[app-http.upload]
max_size_ceiling = "256MB"           # Default: 256MB until streaming storage. The largest max_size any route may declare.
max_concurrent = 64                  # Default: 64. Uploads in flight on this node.
max_concurrent_per_principal = 8     # Default: 8. Uploads in flight for one principal (API key name or JWT subject).
idle_timeout = "30s"                 # Default: 30s. A body that delivers no byte for this long is refused.
min_body_rate = "1KB"                # Default: 1KB per second, after a first 30 s, averaged over each following 30 s.
max_in_flight_size = "512MB"         # Default: a quarter of the JVM's maximum heap. Declared body bytes in flight on this node.
streaming_ingest = false             # Default: false. Write upload bodies to content storage as they arrive (see below).
unclaimed_ttl = "24h"                # Default: 24h. The expiry recorded on a stored upload; nothing acts on it yet.
```

| Condition | Answer |
|---|---|
| more than `max_concurrent`, or `max_concurrent_per_principal`, uploads in flight | `429 Too Many Requests` with `Retry-After: 5`, on the headers |
| the declared bytes of the uploads in flight would pass `max_in_flight_size` | `503 Service Unavailable` with `Retry-After: 5`, on the headers |
| the body is idle for `idle_timeout`, below `min_body_rate`, or past the route's `max_duration` (default 6 hours) | `408 Request Timeout`, then the connection is closed (over HTTP/3, the stream's input is reset) |

A slot is held from the request headers until the body has been received (or the request ends without it), so the caps bound the bodies being buffered at once. The byte budget is taken the same way: an upload reserves its `Content-Length` (the route's limit in force when it declares none; never more than the budget itself, so one upload larger than the budget runs alone) and returns it with its slot. The six size, count and duration keys above `streaming_ingest`, and `unclaimed_ttl`, must be positive; an unknown key in `[app-http.upload]` refuses the configuration. Routes that are not upload routes keep the general `read_timeout` and `min_body_rate` above.

Per-route keys, on an inline-table route in `routes.toml`:

```toml
[routes]
importCsv = { route = "POST /import", consumes = "multipart/form-data", max_size = "200MB", max_duration = "30m" }
```

| Key | Meaning |
|---|---|
| `max_size` | The request body limit: a size string (`"256MB"`, `"512KB"`) or an integer number of bytes, greater than zero; capped by `[app-http.upload] max_size_ceiling` |
| `max_duration` | The longest the whole body may take: a duration string (`"6h"`, `"90s"`), greater than zero. Upload routes only take effect; default 6 hours |
| `max_files` | The most file parts a multipart body may carry: a whole number greater than zero |
| `max_file_size` | The most bytes in one file part: a size string or an integer number of bytes, greater than zero |
| `max_fields` | The most text fields a multipart body may carry (every value of a repeated name counts): a whole number greater than zero |
| `max_field_size` | The most bytes in one text field value, as sent: a size string or an integer number of bytes, greater than zero |

The four part keys are checked on the aggregated body, which `max_size` has already bounded: a multipart request that breaks one is answered `413 Request Entity Too Large` before it reaches the slice, whether the slice runs on the accepting node or another. A part whose Content-Type is `multipart/*` is **nested**, whatever its Content-Disposition (a `filename` included) and whatever the subtype (`multipart/mixed`, which RFC 7578 deprecates, `alternative`, ...); any other part with a filename, or without one but with a Content-Type other than `text/plain`, is a file; every other part is a field. A nested part is refused with `400` on a route that declares part limits, because the decoder would return its inner parts as files and fields the scan does not count (when a body is both nested and over the part cap, the nested `400` answers if the nested part is among the first parts the scan reads, else the cap's `413`); a route with no part limits is unaffected. A part's size is the number of bytes between its header block and the next delimiter, the size on the wire (RFC 7578 allows no `Content-Transfer-Encoding`). The check reads the multipart framing only: the body is not decoded and no part content is copied, so it is decoded once, by whoever reads it. It runs on a bounded blocking executor, never on the event loop; when every worker is busy and its queue is full the request is answered `503` with `Retry-After`. A body with more parts than the decoder's cap (128, or `max_files + max_fields` when larger) on a route that declares part limits is answered `413` as well; the scan stops at the first part past the cap, so its memory and time are proportional to the cap, not to the number of parts the body claims. A request that is not `multipart/form-data`, or is not a closed multipart body, is left to the handler as before.

An unknown key on an inline-table route is a compile error, because the loader used to ignore it and a mistyped `max_size` left the route at the default limit. `resumable` and `unclaimed_ttl` are refused too: they need the streaming upload path, which is not in this release, and a limit that is declared but not enforced is worse than none.

When the node's own upload cap (`max_concurrent`) is reached, the first refused upload raises one operator event, `upload-node-cap-saturated` (WARNING, subject: the node), instead of one per refused request; the first upload to finish after it raises its recovery, `upload-node-cap-restored`. When the byte budget (`max_in_flight_size`) is reached, the first refused upload raises `upload-byte-budget-exhausted` (WARNING, subject: the node), once for the episode; its recovery, `upload-byte-budget-restored`, is raised by the first release that leaves at most half of the budget reserved. A refusal for one principal's cap (`max_concurrent_per_principal`), an over-size `413` and a `408` are client errors and raise no event. The header-read timeout is not an upload key: it stays under `[app-http] read_timeout`.

**Known limits until streaming storage (U2).** Upload routes still read the whole body into memory before the slice runs: the limits above bound that memory per request and per node, they do not stream it. Two costs follow, both measured on one host with 64 other connections sampled every 20 ms:

- Aggregating the body into one array holds the event loop that carries the upload's connection. Another connection on that loop saw a worst stall of 41-53 ms, 172-190 ms and 318-434 ms for bodies of 100, 300 and 500 MiB (three uploads each, on a quiet 16-core host). This is the remaining stall; the multipart part-limit check adds none of its own, because it runs off the loop.
- A multipart body of 500 MiB needed about 1.6 GiB of heap and 1 GiB of direct memory in the same measurement. Size `max_size`, `max_concurrent`, `max_in_flight_size` and the node's heap together; the 256 MiB ceiling and the byte budget keep the defaults inside a node's heap, they do not make a smaller heap safe.

**Streaming ingest (`streaming_ingest`, off by default).** With `streaming_ingest = true`, an upload route's body is no longer read into memory. The node that accepts the connection writes it, as it arrives, to the node's `content` storage, then dispatches the request with an empty body and a reference to what it stored (`HttpRequestContext.upload`): one object for a body that is not multipart, one object per file part of a `multipart/form-data` body, whose text fields travel with the reference. A request forwarded to the node that hosts the slice carries the reference, a few hundred bytes, not the body. The limits differ from the aggregated path as follows:

- The limit in force is the smaller of the route's `max_size` (or `max_request_size`) and `max_size_ceiling`; the 2 GiB in-memory bound does not apply. Raise `max_size_ceiling` to accept larger uploads.
- An upload reserves, from `max_in_flight_size`, the smaller of its `Content-Length` and five storage chunks (20 MiB at the default chunk size): the most it holds in memory while its writes are in flight. It returns them when its body has been stored and the request handed on, or when the upload fails.
- The part keys (`max_files`, `max_file_size`, `max_fields`, `max_field_size`) are enforced while the body streams; a breach is answered `413`. When a route does not declare `max_field_size`, the text fields of one body may total 1 MiB. A malformed multipart body (no `boundary`, an unreadable part header block, a nested `multipart/*` part, no closing delimiter) is answered `400`.
- A storage failure is answered `503` (`storage-unavailable`), or `507` when a storage tier is full. Any failure, including a client that goes away, aborts the object being written and deletes the objects already stored for that request.

**Nothing reclaims a stored upload yet.** A stored upload records an expiry of `unclaimed_ttl` after ingest, but nothing acts on it until cluster garbage collection exists: an object a slice never deletes stays in content storage, and its space is not given back. This is why `streaming_ingest` is off by default and should stay off where storage space matters. Turning it off again stops new stored uploads; it does not remove the ones already stored.

### Multipart File Upload

The app HTTP server supports multipart file uploads via Netty's `HttpPostRequestDecoder`. Multipart requests are subject to the route's `max_size` (default `max_request_size`) and the upload bounds above. Slice-generated routes with file upload parameters automatically handle multipart decoding.

A multipart route answers `415 Unsupported Media Type` when the request's Content-Type is not `multipart/form-data` (matched case-insensitively), and `400 Bad Request` when the body is malformed: no `boundary` parameter, no closing boundary delimiter (a truncated body), more than 128 parts (on a route that declares no part limits), or a part the decoder cannot read. The ProblemDetail `detail` is a fixed description, never decoder internals. A filename-less part with a Content-Type other than `text/plain` is delivered as a file with an empty filename. A repeated field name keeps every value: `MultipartRequest.fieldValues(name)` returns them in body order, and `field(name)` returns the first.

### Voter reconfiguration diagnostics

The node status response includes `voterReconfiguration`: `stage`, `installedEpoch`,
`installedVoters`, `targetVoters` (the requested roster, empty when none), `effectiveSlot` (the first
slot the installed epoch governs, R+1 for a Rabia §4 change agreed at slot R; absent for genesis and
when this node adopted the epoch from a snapshot), `awaitingCatchUp` (members the last applied change
added that this node has not yet seen voting past R) and `failure`. Stages: `UNAVAILABLE`,
`GENESIS_PENDING` (the complete genesis roster is still being discovered), `STABLE`, `REQUESTED` and
`CATCHING_UP`. A state-transfer refusal remains visible in `failure`; it is not reported as a
successful reconfiguration. Workers report their local engine state, not a cluster-wide guarantee.

Worker HTTP reads of `/api/v1/metrics`, `/api/v1/metrics/history` and `/api/v1/nodes/metrics`
are forwarded to a core; local diagnostics retain their explicitly local scope.
