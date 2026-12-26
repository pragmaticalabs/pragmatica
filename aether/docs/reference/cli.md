# Aether CLI Reference

## Overview

Aether provides three command-line tools:

| Tool | Purpose | Script |
|------|---------|--------|
| `aether` | Cluster management CLI | `script/aether.sh` |
| `aether-node` | Run a cluster node | `script/aether-node.sh` |
| `aether-forge` | Testing simulator | `script/aether-forge.sh` |

## Installation

### Build from Source

```bash
git clone https://github.com/pragmaticalabs/pragmatica.git
cd aether
mvn package -DskipTests
```

### Run Scripts

After building, use the scripts in the `script/` directory:

```bash
./script/aether.sh status
./script/aether-node.sh --port=8091
./script/aether-forge.sh
```

---

## aether: Cluster Management

Interactive CLI for managing Aether clusters.

### Usage

```bash
# Batch mode - execute single command
./script/aether.sh [options] <command>

# REPL mode - interactive shell
./script/aether.sh [options]
```

### Options

| Option | Description | Default |
|--------|-------------|---------|
| `-c, --connect, --endpoint <host:port>` | Node address to connect to | `AETHER_ENDPOINT`, else the active cluster context, else `localhost:8080` |
| `--config <path>` | Path to aether.toml config file; a blank value is a usage error | |
| `--api-key <key>` | API key for authenticated access. A key that begins with `-` can be read as an option here (also in the `--api-key=<key>` form); `AETHER_API_KEY` takes any key | `AETHER_API_KEY` env, else the active context's `api_key_env` |
| `-k, --tls-skip-verify` | Skip TLS certificate verification (insecure) | off |
| `--request-timeout <seconds>` | Per-request timeout; `0` disables. At the start of a REPL session it holds for every line that does not give its own | 130 |
| `--no-color` | No colour in help and usage errors (`NO_COLOR` does the same) | off |
| `-h, --help` | Show help | |
| `-V, --version` | Show version | |

**Endpoint precedence (#584, #3936).** Commands resolve their target the same way: an explicit
`--connect`/`--endpoint` (or `--config`, which yields `localhost:<management port>`) wins; then the
`AETHER_ENDPOINT` environment variable (`host:port` or a URL; a blank value counts as unset); then the
**active cluster context** in `~/.aether/clusters.toml` (`[current] context`, set by `cluster bootstrap`
and `cluster use`) is dialled with the credential its `api_key_env` names; only when no context is set
does the built-in `localhost:8080` default apply. Commands that take `--cluster <name>`
target that entry instead, `cluster destroy` targets a registry entry, and `cluster bootstrap` the cluster it
creates. `-c`/`--connect` beside `--cluster`, and a named address given to `cluster destroy` or `cluster rotate-key`
without one, are refused: see *One target* below. So with a context set, a local compose node needs `--connect localhost:8080` or
`AETHER_ENDPOINT=localhost:8080`. `deploy`, `blueprints deploy` and `artifacts deploy` print the endpoint and
which of these it came from on stderr, as `Endpoint: <url> (from <source>)`. A blank `--connect`/`--endpoint` or `--cluster` value (an empty
shell variable, `-c=`) is not an absent option: it is refused before anything is sent. **The credential follows the endpoint's source:** the
context's `api_key_env` is sent only when the context supplied the endpoint; `--connect` and
`AETHER_ENDPOINT` send only `--api-key`/`AETHER_API_KEY`; `--cluster X` sends X's stored key, or the explicit key when X has none. An explicit
`--api-key`/`AETHER_API_KEY` takes precedence over the context's key. A `--config` path that
does not exist warns and uses the localhost default, never the context. A registry that cannot be
read, a context naming no entry, or an entry without an endpoint each warn on stderr and fall back
to the localhost default; `--cluster` on an entry without an endpoint is refused by name.

**One target.** A command that takes `--cluster <name>` refuses `-c`/`--connect` beside it, whether it reads or
changes: two targets were given, no request is sent, and the message names both; remove one. The name wins over
`AETHER_ENDPOINT`. (`cluster bootstrap --cluster` names the cluster it creates and is outside this.) `cluster destroy`
and `cluster rotate-key` work on a registered cluster also when no name is given: without `--cluster` they use the
active context, and are refused when `AETHER_ENDPOINT` is set or `-c`/`--connect` is given: nothing is changed, no
request is sent, and the message names what was set and the context. An empty `AETHER_ENDPOINT` counts as not set.
`cluster rotate-key` and `cluster destroy` treat `--config` like `--connect` without a name: it is refused. With
`--cluster <name>` the file's `localhost:<management port>` must be the endpoint registered under that name (`127.0.0.1`
and `localhost` count as one), else it is refused, a name the registry does not hold included; if it is, the command runs
against that cluster. Other commands that take `--cluster` do not compare `--config`: the name wins.

### Authentication

When connecting to a secured cluster, provide an API key:

```bash
# Via command-line flag
aether --api-key mykey123 status

# Via environment variable
export AETHER_API_KEY=mykey123
aether status
```

A command line the parser refuses is reported by the position of the refused argument or the name of the option; for example, a mistyped command prints `Unknown option or argument (argument 1).`, followed by a suggestion.

The CLI will display user-friendly error messages for authentication and authorization failures:
- `Authentication required` (401) — API key not provided
- `Authentication required` (401) also covers an invalid API key (#2926)
- `Access denied` (403) — Insufficient role for the requested operation

### Authorization Roles

API keys can be assigned an authorization role that restricts which operations the CLI can perform. Roles are configured in `aether.toml`:

```toml
[app-http.api-keys.my-admin-key]
name = "cluster-admin"
roles = ["admin"]
authorization_role = "ADMIN"

[app-http.api-keys.my-viewer-key]
name = "monitoring"
roles = ["service"]
authorization_role = "VIEWER"
```

| Role | CLI Access |
|------|-----------|
| **ADMIN** | All commands |
| **OPERATOR** | Status, scaling, drain, deploy from artifact, schema, updates, config, alerts |
| **VIEWER** | Read-only commands: `status`, `nodes`, `slices`, `nodes slices`, `routes`, `nodes routes`, `metrics`, `events`, `health` |

When `authorization_role` is omitted, the key defaults to `VIEWER`; grant `OPERATOR` or `ADMIN` explicitly. See [Management API - Authorization](management-api.md#authorization-rbac) for the full permission mapping.

### Commands

#### status

Show cluster status:

```bash
aether status
```

Output:
```
Cluster Status:
  Leader: node-1
  Nodes: 3
  Healthy: true
```

#### warnings

Show the open FSM warnings of the connected core node, with the committed revision it answered at. Refuses (HTTP 503, non-zero exit) when the connected node is a worker, holds no quorum, has committed nothing yet, or has a revision label that is not exact; connect to another core or retry. See `GET /api/v1/warnings` in the Management API reference.

```bash
aether warnings
```

#### whoami

Show the authenticated principal, authorization role, and roles attached to the request. Useful for integration-test identity assertions and operator triage — confirms which API key (or anonymous viewer fallback) the management plane resolved for the caller.

```bash
aether whoami
```

Output (authenticated admin API key):
```json
{
  "principal": "api-key:ops-admin",
  "authorizationRole": "ADMIN",
  "roles": ["admin", "service"],
  "authenticated": true
}
```

Output (no API key supplied; anonymous viewer):
```json
{
  "principal": "anonymous",
  "authorizationRole": "VIEWER",
  "roles": [],
  "authenticated": false
}
```

Fields:
- `principal` — `api-key:<keyName>` / `user:<subject>` / `service:<name>` / `anonymous`.
- `authorizationRole` — `ADMIN`, `OPERATOR`, or `VIEWER`.
- `roles` — sorted, lower-case role values (e.g. `admin`, `service`, `user`).
- `authenticated` — `false` for the anonymous viewer fallback.

#### nodes

List cluster nodes:

```bash
aether nodes
```

Output:
```
Nodes:
  node-1 (leader)  localhost:8091  ACTIVE
  node-2           localhost:8092  ACTIVE
  node-3           localhost:8093  ACTIVE
```

#### nodes resolve

Resolve a single node to its cluster-transport `host:port` and probe its reachability. Wraps
`GET /api/v1/nodes/endpoint/{id}`. The address is printed regardless of reachability; the exit code
reports the probe result, so the command doubles as a connectivity check in scripts.

```bash
aether nodes resolve node-2
```

Arguments:

| Name | Description |
|------|-------------|
| `<nodeId>` | Node identifier to resolve |

Output:
```
node-2  10.0.0.8:7100  reachable
```

Exit code: `0` when the node is reachable, `1` when it is not (the address is still printed).
Use `--format value --field address` to extract just the `host:port` for piping.

#### nodes live

Show the unified live-node view — each known node's transport address, role, SWIM liveness, and
reported work-state in one table. Wraps `GET /api/v1/nodes/live` (served from any core node).

```bash
aether nodes live
```

Options:

| Flag | Description |
|------|-------------|
| `--only-alive` | Restrict output to nodes with `swimAlive=true`; recomputes `liveCount` and zeroes `zombieCount`. |

Output:
```
Live nodes (live: 2, zombie: 1):
  node-1  10.0.0.7:7100  CORE  alive    READY
  node-2  10.0.0.8:7100  CORE  alive    READY
  node-3  -              CORE  dead     READY
```

A node listed with `dead` SWIM state and no address is a **zombie** — present in a stale
reported-state map but absent from the SWIM membership view and consensus topology. Use
`--format json` for the full structured document.

#### slices

Show all slices across the cluster with per-node instances, target counts, and version:

```bash
aether slices
```

Options:

| Flag | Description |
|------|-------------|
| `--state <STATE>` | Filter to slices/instances in this state (case-insensitive, e.g. `ACTIVE`, `LOADED`). When supplied, the response restricts each slice's `instances[]` to entries whose state matches, and drops slices with no matching instances. |

Output:
```
Slices (cluster-wide):
  org.example:order-processor:1.0.0    target: 3  min: 1  version: 1.0.0
    node-1  ACTIVE
    node-2  ACTIVE
    node-3  ACTIVE
  org.example:inventory:1.0.0          target: 2  min: 1  version: 1.0.0
    node-1  ACTIVE
    node-2  ACTIVE
```

Filtered example — only ACTIVE instances:

```bash
aether slices --state ACTIVE
```

Multi-state union via `+`:

```bash
aether slices --state LOADED+ACTIVE
```

#### slices status

Show the aggregate slice state breakdown across the cluster — counts by lifecycle state, per-slice rollup. Wraps `GET /api/v1/slices/status`.

```bash
aether slices status
```

#### slices topology

Show the slice topology — the per-slice governor mapping across the cluster (which node currently owns each slice's governor assignment). Wraps `GET /api/v1/slices/topology`.

```bash
aether slices topology
```

#### slices config

Show the effective configuration view for a loaded slice with per-key layer attribution. Wraps `GET /api/v1/slices/config/{id}`.

```bash
aether slices config <artifact>
```

Arguments:

| Name | Description |
|------|-------------|
| `<artifact>` | Slice artifact coordinates (`group:artifact:version`) |

Each entry's `source` field reports which layer of the slice-composite (`slice.toml ⊕ KV-overlay ⊕ node.toml`) produced the resolved value — one of `slice.toml`, `KV`, or `node.toml`. Output is sorted alphabetically by key.

Example (JSON):

```bash
aether slices config org.example:my-slice:1.0.0 --format json
```

```json
{
  "sliceId": "org.example:my-slice:1.0.0",
  "entries": [
    {"key": "schedule.interval", "value": "30s", "source": "KV"},
    {"key": "topic.orders", "value": "orders.v1", "source": "slice.toml"}
  ]
}
```

#### nodes slices

Show slices loaded on the connected node (flat list of artifact names). Pass `[id]` for a specific node:

```bash
aether nodes slices
```

Output:
```
Slices (node):
  org.example:order-processor:1.0.0
  org.example:inventory:1.0.0
```

#### routes

Show HTTP routes across the cluster:

```bash
aether routes
```

Output:
```
Routes (cluster-wide):
  GET  /orders   [node-1, node-2]  security: none
  POST /orders   [node-1, node-2]  security: api-key
```

#### versions

Show the versioned slices deployed on the connected node and their API version registries (#198).
Lists each slice's `apiPrefix`, the header-mode detection knobs (`requireVersionHeader`,
`defaultVersion`), and per-version lifecycle metadata (`deprecated`, `sunset`, `defaultIfMissing`):

```bash
aether versions
```

Output:
```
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

#### nodes routes

Show HTTP routes on the connected node. Pass `[id]` for a specific node:

```bash
aether nodes routes
```

Output:
```
Routes (node):
  GET  /orders   [node-1, node-2]  security: none
  POST /orders   [node-1, node-2]  security: api-key
```

#### metrics

Show cluster metrics:

```bash
aether metrics
```

Output:
```
Metrics:
  CPU: 45% (node-1), 38% (node-2), 42% (node-3)
  Memory: 234MB/512MB, 189MB/512MB, 201MB/512MB

  Deployments (last 10):
    org.example:order:1.0.0  node-1  1234ms  SUCCESS
    org.example:order:1.0.0  node-2  1156ms  SUCCESS
```

Variants (wrap `/api/v1/metrics/*` REST routes):

```bash
# Prometheus-format scrape (text/plain exposition); includes aether_streams_wal_failstopped (partitions whose WAL fail-stopped)
aether metrics prometheus

# Transport-layer metrics (node-level QUIC message/backpressure counters)
aether metrics transport

# Comprehensive snapshot: minute-aggregated node stats + LIVE consensus-load block (#674)
aether metrics comprehensive

# Derived/computed: trends, saturation, cluster health score
aether metrics derived

# Historical metrics over a time range
aether metrics history                  # default range (1h)
aether metrics history --range 15m      # 5m | 15m | 1h | 2h
aether metrics history --since 5m       # --since is an alias for --range

# Per-subsystem timeout-fired counters (one entry per [timeouts.*] section)
aether metrics timeouts
```

#### events

Show cluster events:

```bash
# All events
aether events

# Events strictly after an instant (one exactly at it is not listed)
aether events --since 2024-01-15T10:30:00Z

# An offset works too; the CLI URL-encodes the value
aether events --since 2024-01-15T12:30:00+02:00

# One operator-warning class, by its details.code (exact match; an unknown code lists nothing)
aether events --code swim-kill-gate-held

# WARNING and CRITICAL events only (a minimum level; INFO, WARNING or CRITICAL, any case)
aether events --severity warning

# Both: the code AND at least this severity
aether events --code core-absence-fence --severity CRITICAL
```

`--since`, `--code` and `--severity` map to the `since`, `code` and `severity` query parameters of [`GET /api/v1/events`](management-api.md#get-apiv1events). A `--severity` value other than `INFO`, `WARNING` or `CRITICAL` is refused by the node with a 400, as is a `--since` value that is not an ISO-8601 instant with a zone.

Output:
```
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

#### health

Health check:

```bash
aether health
```

#### nodes health

Per-node readiness/liveness check. Defaults to the connected node; pass `[id]` to query a specific
node (the request is forwarded by the management plane to that node and the response carries that
node's per-component readiness breakdown). Use `--liveness` to query `/health/live` instead of the
default `/health/ready`.

```bash
# Readiness on the connected node
aether nodes health

# Readiness on a specific node
aether nodes health node-2

# Liveness on a specific node
aether nodes health node-2 --liveness
```

Output mirrors the JSON shape of `GET /health/ready` (or `/health/live` with `--liveness`).
#### scale

Scale a blueprint-deployed slice. The slice must be part of an active blueprint.

```bash
aether scale <artifact> -n <instances> [-p <placement>]

# Scale instances only
aether scale org.example:order:1.0.0 -n 5

# Scale with placement strategy
aether scale org.example:order:1.0.0 -n 5 -p WORKER_PREFERRED
```

| Option | Description |
|--------|-------------|
| `-n, --instances` | Target number of instances (required). At least 3 and at least the slice's `minAvailable`; fewer is refused with `400` (#1495) |
| `-p, --placement` | Placement strategy: `CORE_ONLY`, `WORKER_PREFERRED`, `WORKER_ONLY` (optional) |

> **Note:** Individual deploy/undeploy commands have been removed. Use `blueprint apply` and `blueprint delete` instead.

#### artifact

Artifact repository operations:

```bash
# Deploy JAR to repository
aether artifacts deploy <jar-path> -g <groupId> -a <artifactId> -v <version>

# Push blueprint and all its slices from local Maven repository to cluster
aether artifacts push <group:artifact:version>

# List artifacts
aether artifacts list

# List versions
aether artifacts versions <group:artifact>

# List versions as a structured JSON envelope (groupId / artifactId / versions[])
aether artifacts versions <group:artifact> --format json

# Show artifact metadata
aether artifacts info <group:artifact:version>

# Download an artifact file (writes to stdout or --out)
aether artifacts get <group:artifact:version> [--out=<file>] [--file=<filename>]

# Archive an artifact version (stops resolving, is delisted, keys are kept; `delete` is an alias).
# Allowed once the version has been stored for the minimum retention period (default 7 days).
aether artifacts archive <group:artifact:version>

# Show artifact storage metrics
aether artifacts metrics
```

The `push` command takes blueprint coordinates and automatically pushes the blueprint JAR
along with all referenced slice JARs. It reads `META-INF/blueprint.toml` from the blueprint
JAR (located at `~/.m2/repository/{group}/{artifact}/{version}/{artifact}-{version}-blueprint.jar`)
to discover slice references, then pushes each artifact to the cluster repository.

Examples:
```bash
# Deploy a JAR file directly
aether artifacts deploy target/my-slice.jar -g com.example -a my-slice -v 1.0.0

# Push blueprint + all slices from local Maven repository
aether artifacts push org.pragmatica.aether.example:url-shortener:1.0.0-rc1

# Example output:
# Pushing url-shortener blueprint (3 artifacts):
#   + org.pragmatica.aether.example:url-shortener:1.0.0-rc1:blueprint (65KB)
#   + org.pragmatica.aether.example:url-shortener-url-shortener:1.0.0-rc1 (34KB)
#   + org.pragmatica.aether.example:url-shortener-analytics:1.0.0-rc1 (32KB)
# All artifacts pushed successfully.

# View artifact details
aether artifacts info com.example:my-slice:1.0.0

# Download an artifact (default file: <artifactId>-<version>.jar)
aether artifacts get com.example:my-slice:1.0.0 --out=/tmp/my-slice.jar

# Stream artifact bytes to stdout (defaults to <artifactId>-<version>.jar)
aether artifacts get com.example:my-slice:1.0.0 > my-slice.jar

# Download a specific file from the artifact (e.g. sources jar)
aether artifacts get com.example:my-slice:1.0.0 --file=my-slice-1.0.0-sources.jar --out=src.jar

# Archive an artifact version that is no longer needed
aether artifacts archive com.example:my-slice:1.0.0
```

The built-in store writes each coordinate once. `deploy` and `push` of identical content again are a no-op
(`already-present`); different content for a stored coordinate is refused (`409`, naming what differs between the stored and the offered content) and a
`-SNAPSHOT` version is refused (`400`), so publish release versions. Archiving a version younger than the retention
period is refused (`409`); archived artifacts answer `410` on download. See
[Artifact Repository](../operators/artifact-repository.md).

#### blueprint

Blueprint management:

```bash
# Apply a blueprint file
aether blueprints apply <file.toml>

# List all deployed blueprints
aether blueprints list [--format table|json]

# Get blueprint details
aether blueprints get <blueprintId> [--format table|json]

# Show deployment status of a blueprint
aether blueprints status <blueprintId> [--format table|json]

# End the open deployment of a blueprint and roll it back
aether blueprints abort <blueprintId> --attempt <id>

# Validate a blueprint file without deploying
aether blueprints validate <file.toml>

# Delete a blueprint
aether blueprints delete <blueprintId> [-f|--force]

# Deploy a blueprint from an artifact in the cluster repository
aether blueprints deploy <coords> [--wait] [--timeout <seconds>] [--force]

# Publish a blueprint already present in the artifact repository
aether blueprints publish <coords> [--force]

# Upload a blueprint JAR file and deploy it
aether blueprints upload <file> -g <groupId> -a <artifactId> -v <version> [--force]
```

Example blueprint file (`order-system.toml`):
```toml
id = "org.example:order-system:1.0.0"

[[slices]]
artifact = "org.example:order-processor:1.0.0"
instances = 3

[[slices]]
artifact = "org.example:inventory:1.0.0"
instances = 3
```

Example workflow:
```bash
# Validate before deploying
aether blueprints validate order-system.toml

# Apply the blueprint
aether blueprints apply order-system.toml

# Check deployment status
aether blueprints status org.example:order-system:1.0.0

# Abort that deployment while it is open (the attempt id is the "Open attempt:" line of `status`)
aether blueprints abort org.example:order-system:1.0.0 --attempt <attempt-id>

# List all blueprints
aether blueprints list

# Get details for a specific blueprint
aether blueprints get org.example:order-system:1.0.0

# Delete a blueprint (with force to skip confirmation)
aether blueprints delete org.example:order-system:1.0.0 -f

# Deploy from artifact coordinates
aether blueprints deploy org.example:my-app:1.0.0

# Publish a blueprint already present in the repository (POST /api/v1/blueprints/publish)
aether blueprints publish org.example:my-app:1.0.0

# Upload a blueprint JAR and deploy it
aether blueprints upload my-app-1.0.0-blueprint.jar -g org.example -a my-app -v 1.0.0
```

**One open deployment per blueprint.** A blueprint has at most one open deployment, across all its versions. While it is open, `apply`,
`deploy`, `publish` and `upload` (at its deploy step, after the jar is stored) of that blueprint are refused with HTTP 409; the message names the open version, its attempt and when it
opened. `status` of the open version prints `Open attempt: <id>` below the table (other formats carry the `openAttempt` field).

`abort` rolls the open deployment back; see [What a rollback restores](management-api.md#what-a-rollback-restores). `--attempt` is
required. It requires the OPERATOR role or above.

| Output | Exit code |
|--------|-----------|
| `Aborted attempt <id> of <blueprintId>, restored version <blueprintId>` (the last part is absent when there was nothing to bring back) | `0` |
| `Already aborted: attempt <id> of <blueprintId>` | `0` |
| `Abort of attempt <id> of <blueprintId> is pending, not complete: waiting on ...` | `0` |
| `Failed to abort: ...`, unknown blueprint | `3` |
| `Failed to abort: ...`, any other refusal (stale attempt, nothing open, forbidden, no leader) | `1` |
| `--attempt` not given; nothing is sent | `2` |

Exit code `0` does not mean the rollback is finished: in a script, read the `status` field (`--format json`). Every status code and the
recovery for each is listed under [`POST /api/v1/blueprints/abort/{id}`](management-api.md#post-apiv1blueprintsabortid).

**Publish output — rejected bindings and warnings.** Under the default TABLE format `publish` prints
`Published blueprint: <coords>` and then one line per entry of the response's `rejectedStreamBindings`
(#1336) and one line per entry of its `warnings` (#1564), in response order:

```
Published blueprint: org.example:my-app:1.0.0
WARNING [streams.orders] [replication-factor-below-three]: stream 'orders' (replication_factor=2, confirmation_factor=2): replication_factor is below 3
```

A warning line reads `WARNING <field> [<rule>]: <message>`. The replication warnings are
`replication-factor-below-three` (an explicit `replication_factor` below 3 — LOUD),
`confirmation-equals-replication-factor` (losing any one replica refuses writes) and
`confirmation-factor-owner-only` (`confirmation_factor = 1`: the owner's death loses records it
acknowledged but had not replicated); see `guarantees.md` §4a. A warning never fails the command. With
`--quiet`, or any non-TABLE format, nothing extra is printed — JSON output already carries both keys.
`deploy` and `apply` print the whole response body, so the same keys appear there as JSON.

**Single-migrator gate.** `deploy` and `publish` (the artifact-based paths) are refused with
HTTP 409 when the artifact declares migrations for a datasource that a **different** blueprint
already migrates; a refused request writes nothing. Republishing the *same* blueprint at a newer
version is fine (ownership matches on `group:artifact`, version stripped), and a blueprint that
declares no migrations is unaffected: only duplicate migration *ownership* is refused. `apply`
(raw TOML) is not subject to the gate, because migrations are read from the artifact jar's
`schema/` directory. The check runs at deploy time on the node owning the deployment task group
(requests are forwarded there), and it is a read-then-write, not an atomic compare-and-swap: two
publishes issued *concurrently* for the same unclaimed datasource can both get through. Sequential
publishes are reliably refused. See [`aether schema status`](#schema) for who currently owns a
datasource.

#### deploy

Unified deployment management. Supports immediate, canary, blue-green, and rolling strategies through a single command.

**A plain publish has downtime.** `aether deploy` with no strategy flag does not keep the old version of a changed slice serving while the new one loads. See [What a plain publish does to traffic](../guides/deploy-guide.md#what-a-plain-publish-does-to-traffic).

**Rollouts do not split traffic by percentage yet.** Canary, blue-green and rolling run the old and new versions side by side, and the new version does real work before any `promote`. See [What a rollout does to traffic](../guides/deploy-guide.md#what-a-rollout-does-to-traffic).

```bash
# Immediate deployment (default)
aether deploy <group:artifact:version>

# Canary deployment: one stage; no percentage of traffic is split off
aether deploy <group:artifact:version> --canary [--traffic <percent>]   # 1 to 100, default 5

# Blue-green deployment: both versions run; no atomic switch
aether deploy <group:artifact:version> --blue-green

# Rolling deployment: both versions run; no gradual shift
aether deploy <group:artifact:version> --rolling

# Common options (rollout strategies):
#   -n, --instances <n>      Number of new version instances (default: 3; fewer is refused, #1495)
#   --error-rate <rate>      Max error rate threshold 0.0-1.0 (default: 0.01); stored, not evaluated
#   --latency <ms>           Max latency threshold in ms (default: 500); stored, not evaluated
#   --manual-approval        No effect: every promote is manual

# Wait for the end of an immediate deployment
aether deploy <group:artifact:version> --wait [--timeout <seconds>]   # default 300

# List active deployments
aether deploy list      # a deployment whose record cannot be read has the state UNREADABLE

# Show deployment status
aether deploy status <deploymentId>

# Advance the rollout's recorded routing value
aether deploy promote <deploymentId>

# Rollback to previous version
aether deploy rollback <deploymentId>

# Finalize deployment, keeping the new version
aether deploy complete <deploymentId>
```

| Subcommand | Description |
|------------|-------------|
| `<coords>` | Start immediate deployment |
| `<coords> --canary` | Start canary deployment |
| `<coords> --blue-green` | Start blue-green deployment |
| `<coords> --rolling` | Start rolling deployment |
| `list` | List active deployments |
| `status <id>` | Show deployment status |
| `promote <id>` | Advance the recorded routing value; `--traffic` is ignored, with a warning |
| `rollback <id>` | Rollback to previous version |
| `complete <id>` | Finalize, keeping the new version |

`--wait` applies to an immediate deployment. It polls the blueprint's deployment status and writes progress to stderr. After exit 1 or 7, `aether blueprints status <group:artifact:version>` shows the current state; after 1, fix the cause and deploy again; after 7 the deployment may still complete. While the deployment is still open, another publish of the blueprint is refused (409): wait for it to end, or end it with `aether blueprints abort`.

| Exit code with `--wait` | Meaning |
|-----------|---------|
| `0` | The node reports the deployment as `DEPLOYED` |
| `1` | The node recorded the deployment as failed or rolled back (the cause and the failing slices are printed), or the deploy response named no blueprint to poll |
| `2` | Usage: `--timeout` without `--wait`, `--wait` with `--canary`, `--blue-green` or `--rolling` (every promote is manual), or `--wait` without coordinates, or a `--timeout` of 0 or less. Nothing is sent |
| `7` | `--timeout` seconds passed first |

A deploy request the cluster refuses exits as it does without `--wait`. A status poll that fails is retried until `--timeout`.

A start, `promote`, `rollback` or `complete` that the cluster refuses (for example `409` because the deployment already ended, or because another command changed it first) writes nothing. The CLI sends each of these commands once and does not repeat a refused one; run `aether deploy list` before trying again. See [Refused deployment commands](management-api.md#refused-deployment-commands).

Example canary workflow:
```bash
# Start canary: v2.0.0 runs alongside the current version
aether deploy org.example:my-service:2.0.0 --canary -n 3

# Check the rollout
aether deploy status abc123

# Records the canary stage: 5 % new, or the --traffic value
aether deploy promote abc123

# Records 100 % new
aether deploy promote abc123

# Finalize
aether deploy complete abc123

# Or, instead of completing, roll back (nothing does this for you)
aether deploy rollback abc123
```

Example blue-green workflow:
```bash
# Deploy green version alongside current blue
aether deploy org.example:my-service:2.0.0 --blue-green -n 3

# Verify green is ready
aether deploy status bg-xyz

# Record green as 100 %
aether deploy promote bg-xyz

# Finalize, keeping green
aether deploy complete bg-xyz

# Or, instead of completing, restore blue
aether deploy rollback bg-xyz
```

Example rolling deployment workflow:
```bash
# Start rolling deployment: 3 instances of v2.0.0 alongside the current version
aether deploy org.example:order-processor:2.0.0 --rolling -n 3

# Record the new version as 100 % (one step)
aether deploy promote abc123

# Complete
aether deploy complete abc123

# Or, instead of completing, roll back
aether deploy rollback abc123
```

#### invocation-metrics

View per-method invocation metrics:

```bash
# List all metrics
aether invocation-metrics list

# Show slow invocations
aether invocation-metrics slow

# Show threshold strategy
aether invocation-metrics strategy              # Show current

# Note: Strategy changes via API are not currently supported at runtime.
# The following commands will return an error:
# aether invocation-metrics strategy fixed 100
# aether invocation-metrics strategy adaptive 10 1000
```

#### controller

Manage the cluster controller:

```bash
# Show current configuration
aether controller config

# Show controller status
aether controller status

# Show per-slice scaling decision snapshot (outcome, guard, load factor, instance arithmetic)
# plus cluster-average CPU as node-capacity context
aether controller decisions

# Force evaluation cycle
aether controller evaluate
```

#### alerts

Manage cluster alerts:

```bash
# List all alerts
aether alerts list

# Show active alerts only
aether alerts active

# Show alert history
aether alerts history

# Inject a synthetic alert (operator-driven; visible via 'aether alerts list')
aether alerts inject \
    --name test-alert \
    --severity WARNING \
    --message "synthetic alert from operator" \
    [--metric test.integration.counter] \
    [--value 42.0]
```

The `inject` subcommand inserts a synthetic alert entry directly, bypassing threshold evaluation. The entry is visible in `aether alerts list` immediately and is also written to alert history with status `INJECTED`. Used by integration tests and operator tooling when no threshold-driven path can produce the alert under test. `--name`, `--severity` (one of `INFO`, `WARNING`, `CRITICAL`), and `--message` are required; `--metric` and `--value` are optional context fields.

#### thresholds

Manage alert thresholds:

```bash
# List all thresholds
aether thresholds list

# Set a threshold
aether thresholds set cpu -w 0.7 -c 0.9

# Remove a threshold
aether thresholds remove cpu
```

#### traces

View distributed invocation traces:

```bash
# List recent traces
aether traces list [--limit N] [--method METHOD] [--status SUCCESS|FAILURE]

# Get traces for a specific request
aether traces get <requestId>

# Show trace statistics
aether traces stats

# Inject a synthetic trace entry (operator-driven; visible via 'aether traces list')
aether traces inject \
    --operation processOrder \
    [--duration-ms 123] \
    [--depth 2] \
    [--request-id req-abc-123] \
    [--trace-id trace-xyz-789]
```

The `inject` subcommand inserts a synthetic trace entry directly into the node-local trace store, bypassing the runtime invocation pipeline. The entry is visible in `aether traces list` immediately. Used by integration tests and operator tooling when no deterministic invocation path can produce a trace under test. `--operation` is required; `--duration-ms` defaults to `10`, `--depth` defaults to `0`. `--request-id` and `--trace-id` are independently optional — a UUID is generated when both are omitted; if only `--trace-id` is given, it fills the `requestId` slot.

#### observability

Manage runtime observability. Two related surfaces share one config store (#277): **depth**
(the logging-ladder threshold) and **config** (the per-injection-point facet snapshot).

```bash
# List all depth overrides
aether observability depth

# Set depth threshold for a method
aether observability depth-set <artifact#method> <threshold>

# Remove depth override
aether observability depth-remove <artifact#method>
```

`depth-set` **materializes** a method-scope config: on an unconfigured method it pins the
baseline-equivalent facets (logging + metrics + tracing on, spans off) with the new depth — so
setting a depth never darkens an injection point, it only changes the logging-ladder threshold.

Example:
```bash
# Set depth threshold to 3 for a specific method
aether observability depth-set org.example:order-processor:1.0.0#processOrder 3

# Check configured overrides
aether observability depth

# Remove override
aether observability depth-remove org.example:order-processor:1.0.0#processOrder
```

Per-injection-point facet control. Each injection point resolves to an effective state —
`baseline` (no config; ambient facets run), `configured` (only the toggled facets run), or
`darkened` (explicit all-off = identity). Scope hierarchy: method → artifact (`*` method) →
global (`*` artifact + `*` method) → baseline; nearest scope wins whole.

```bash
# List every injection point's effective state (baseline|configured|darkened) + invocation counts
aether observability config

# Show the effective state for one artifact/method (use * for the artifact or global scope)
aether observability config-get <artifact> <method>

# Set a config snapshot for a scope (absent facet flags = off; --depth default 1)
aether observability config-set <artifact|*> <method|*> [--logging] [--metrics] [--tracing] [--spans] [--depth N]

# Remove the config at a scope (falls back per hierarchy)
aether observability config-remove <artifact|*> <method|*>
```

Example:
```bash
# Enable logging + metrics for one method at depth 2
aether observability config-set org.example:order-processor processOrder --logging --metrics --depth 2

# Darken (identity) every injection point of an artifact
aether observability config-set org.example:order-processor '*'

# Darken the whole cluster (explicit all-off at the global scope)
aether observability config-set '*' '*'

# Fall back to baseline for one method
aether observability config-remove org.example:order-processor processOrder
```

#### config

Manage dynamic configuration overrides:

```bash
# Show all configuration (base + overrides merged)
aether config list

# Show only dynamic overrides from KV store
aether config overrides

# Set a cluster-wide override
aether config set database.pool.max_size 20

# Set a node-specific override
aether config set server.port 9090 --node node-2

# Remove a cluster-wide override (base value restored)
aether config remove database.pool.max_size

# Remove a node-specific override
aether config remove server.port --node node-2
```

#### logging

Manage runtime log levels:

```bash
# List all runtime-configured log level overrides
aether logging list

# Set log level for a specific logger
aether logging set <logger> <level>

# Reset logger to configuration default
aether logging reset <logger>
```

Available levels: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, `FATAL`, `OFF`

Example workflow:
```bash
# Enable debug logging for a package
aether logging set org.pragmatica.aether.node DEBUG

# Check active overrides
aether logging list

# Reset to default
aether logging reset org.pragmatica.aether.node
```

### REPL Mode

Start interactive mode by omitting the command:

```bash
./script/aether.sh --connect localhost:8080

Aether v0.20.0 - Connected to localhost:8080
Type 'help' for available commands, 'exit' to quit.

aether> status
Cluster Status:
  Leader: node-1
  Nodes: 3
  Healthy: true

aether> nodes
...

aether> exit
```

A session takes the connection options (`--connect`, `--config`, `--api-key`, `-k`), `--request-timeout` and `--no-color`.

Each line stands on its own: its `--api-key` and the cluster its `--cluster` names end with the line. A session
started without `--connect`/`--config`/`AETHER_ENDPOINT` follows the active cluster context, so the lines after `cluster use <name>`
or `cluster bootstrap` target that cluster with its key. A session started with `--connect`, `--config` or
`AETHER_ENDPOINT` stays on that endpoint, and one started with `--connect` refuses a line that names `--cluster`
(two targets; start the session without it to name a cluster per line). A line that carries `--config` is refused, whatever its command: the option is read only when a session is started. An explicit key (`--api-key` or `AETHER_API_KEY` given to the session) takes precedence: it is
sent by every line without its own `--api-key`, and follows `cluster use` to the new cluster. A `--cluster X`
line still uses X's saved key when X has one.

### Examples

```bash
# Check cluster status
./script/aether.sh status

# Connect to specific node
./script/aether.sh --connect node1.example.com:8080 status

# Scale a slice to 5 instances
./script/aether.sh scale org.example:my-slice:1.0.0 -n 5

# Apply a blueprint
./script/aether.sh blueprint apply order-system.toml

# Interactive mode
./script/aether.sh --connect localhost:8080
```

---

## aether-node: Cluster Node

Run an Aether cluster node.

### Usage

```bash
./script/aether-node.sh [options]
```

### Options

| Option | Description | Default |
|--------|-------------|---------|
| `--config=<path>` | Path to aether.toml config file | |
| `--node-id=<id>` | Node identifier | Random UUID |
| `--port=<port>` | Cluster port | 8090 |
| `--management-port=<port>` | Management API port | 8080 |
| `--peers=<list>` | Comma-separated peer addresses | Self only |

Command-line options override values from the config file.

### Environment Variables

| Variable | Description |
|----------|-------------|
| `NODE_ID` | Node identifier |
| `CLUSTER_PORT` | Cluster communication port |
| `MANAGEMENT_PORT` | Management API port |
| `CLUSTER_PEERS` | Comma-separated peer addresses |

### Peer Address Format

```
host:port           # Auto-generate node ID from address
nodeId:host:port    # Explicit node ID
```

### Examples

```bash
# Start single node (standalone)
./script/aether-node.sh

# Start node with specific ID and port
./script/aether-node.sh --node-id=node-1 --port=8091

# Start node and join cluster
./script/aether-node.sh \
  --node-id=node-2 \
  --port=8092 \
  --peers=localhost:8091,localhost:8092
```

### Starting a 3-Node Cluster

Run each command in a separate terminal:

```bash
# Terminal 1
./script/aether-node.sh \
  --node-id=node-1 \
  --port=8091 \
  --peers=localhost:8091,localhost:8092,localhost:8093

# Terminal 2
./script/aether-node.sh \
  --node-id=node-2 \
  --port=8092 \
  --peers=localhost:8091,localhost:8092,localhost:8093

# Terminal 3
./script/aether-node.sh \
  --node-id=node-3 \
  --port=8093 \
  --peers=localhost:8091,localhost:8092,localhost:8093
```

---

## aether-forge: Testing Simulator

Standalone cluster simulator with a REST API for load and chaos testing.

### Usage

```bash
./script/aether-forge.sh
```

### Environment Variables

| Variable | Description | Default |
|----------|-------------|---------|
| `FORGE_PORT` | Forge REST API port | 8888 |
| `CLUSTER_SIZE` | Number of simulated nodes (minimum 3) | 5 |
| `LOAD_RATE` | Initial requests per second | 1000 |

### Examples

```bash
# Start with defaults
./script/aether-forge.sh

# Custom cluster size
CLUSTER_SIZE=10 ./script/aether-forge.sh

# Custom load rate
LOAD_RATE=5000 ./script/aether-forge.sh

# Custom port
FORGE_PORT=9999 ./script/aether-forge.sh

# All options
FORGE_PORT=9999 CLUSTER_SIZE=10 LOAD_RATE=5000 ./script/aether-forge.sh
```

### REST API

Forge exposes a REST API on its port for load generation, chaos injection and status (there is no
web UI; the dashboard was removed in 1.0.0-rc5):

```bash
# Get cluster status
curl http://localhost:8888/api/nodes/status

# Get per-node metrics
curl http://localhost:8888/api/nodes/metrics

# Kill a node
curl -X POST http://localhost:8888/api/chaos/kill/node-3

# Set load rate
curl -X POST http://localhost:8888/api/load/rate/500
```

#### node lifecycle

Manage node lifecycle states:

```bash
# List all node lifecycle states
aether nodes lifecycle

# Filter the list to a single state (case-insensitive)
aether nodes lifecycle --state READY

# Multi-state union via `+`
aether nodes lifecycle --state READY+SYNCING

# Get lifecycle state for a specific node (--state ignored when [id] is supplied)
aether nodes lifecycle <nodeId>

# Drain a node (READY → DRAINING via the membership-v2 DRAIN-command heartbeat;
# the target self-drains, finishing in-flight requests, respecting the disruption budget
# and every hosted slice's minAvailable floor: a drain that would take a slice below it
# is refused with 409 naming the slice). Draining the current leader is refused with 409;
# the CLI prints the server's text: stop the leader's process from outside the cluster so a
# new leader is elected, then drain the node
aether nodes drain <nodeId>

# Override the slice minAvailable floor (the cluster raises an operator warning)
aether nodes drain <nodeId> --override-floor

# Shut down a node (self-drain then halt via the DRAIN-command heartbeat; CTM
# grace-terminate backstop reaps the container). Same floor, same --override-floor.
# Shutting down the current leader is refused with 409 (the server's text is printed).
aether nodes shutdown <nodeId>

# Check an already matching immutable role (CORE, WORKER or SPOT).
# A different role is refused; provision a new node with the required role.
aether nodes promote <nodeId> --role WORKER
aether nodes promote <nodeId> --role CORE
```

Example workflow:
```bash
# Check current lifecycle states
aether nodes lifecycle

# Drain a node before maintenance
aether nodes drain node-2

# Verify it's draining
aether nodes lifecycle node-2

# Initiate shutdown
aether nodes shutdown node-3

# Acknowledges node-4 only if it already has the immutable WORKER role
aether nodes promote node-4 --role WORKER
```

#### workers

Inspect worker nodes:

```bash
# List worker nodes and the community each belongs to
aether workers list
```

`workers list` reads the roster from committed consensus state (the per-community governor
announcements). Each row carries the worker's node id, its community, that community's governor, and
whether the worker IS the governor. Workers belonging to a dissolved community are omitted; a cluster
running no workers reports an empty list.

> **Removed in #525:** `aether workers health` and `aether workers endpoints`. Neither could ever be
> answered — workers publish only their community roster to consensus, so no per-worker health fact
> and no per-worker endpoint is replicated for the leader to report. The underlying routes remain
> declared and return an honest `501 Not Implemented`. Use `aether cluster membership` for per-node
> SWIM state and `aether routes` for the cluster HTTP route table.

#### scheduled-tasks

Manage scheduled tasks:

```bash
# List all scheduled tasks with active timer count
aether scheduled-tasks
aether scheduled-tasks list

# Get scheduled tasks filtered by config section
aether scheduled-tasks get <configSection>

# Pause a scheduled task
aether scheduled-tasks pause <configSection> <artifact> <method>

# Resume a paused scheduled task
aether scheduled-tasks resume <configSection> <artifact> <method>

# Manually trigger a scheduled task
aether scheduled-tasks trigger <configSection> <artifact> <method>

# Synchronously fire a task and advance its lastExecutionTime (dev-mode only)
aether scheduled-tasks inject \
    --section <configSection> \
    --artifact <artifact> \
    --method <method>

# Surface per-node execution attribution for a scheduled task (P-NEW-H)
aether scheduled-tasks executions-by-node <configSection> <artifact> <method>
```

The task entries printed by `list` and `get` carry `lastOutcome` (`SUCCESS`, `FAILURE`, `UNKNOWN`, or empty) and `completionTimeouts` and `lateResolutions` (monotonic counters): `UNKNOWN` is a remote fire whose response did not arrive within the scheduler's 10-minute completion bound, counted neither as an execution nor as a failure (see the scheduled-tasks state API in the management API reference).

Example:
```bash
# Show all scheduled tasks
aether scheduled-tasks list

# Get tasks for a specific schedule
aether scheduled-tasks get scheduling.cleanup

# Pause a task
aether scheduled-tasks pause scheduling.cleanup com.example:my-slice:1.0.0 cleanup

# Resume a paused task
aether scheduled-tasks resume scheduling.cleanup com.example:my-slice:1.0.0 cleanup

# Manually trigger a task
aether scheduled-tasks trigger scheduling.cleanup com.example:my-slice:1.0.0 cleanup

# Synchronously inject a task execution (dev-mode only — requires AETHER_INSECURE_DEV_MODE=true
# on the target node). Returns previousExecutionMs + currentExecutionMs so integration tests
# can assert strict monotonic advancement. Unblocks 08-resources scheduled-task assertions
# (RC1-blocker #16 in aether/docs/.internal/audits/integration-test-audit-2026-05-21.md §2.2).
aether scheduled-tasks inject \
    --section scheduling.cleanup \
    --artifact com.example:my-slice:1.0.0 \
    --method cleanup
```

> Dev-mode precondition: a node with operator-provided TLS certificates refuses to start in dev-mode, so `scheduled-tasks inject` is never reachable on a node configured with real TLS.

---

### backup

Removed (#676). The `backup` and `backups` command trees and `POST|GET /api/v1/backups` were wired to a
service whose only implementation was `disabled()`, so every call returned `backup-disabled` in every
configuration. Declared-state durability is `[backup]` git-backed persistence — see
[backup-recovery](../operators/runbooks/backup-recovery.md); it has no CLI or API surface and is
inspected with `git log` in the configured `path`.

---

### schema

Manage datasource schema migrations.

```bash
# Show schema status for all datasources
aether schema status

# Show schema status for a specific datasource
aether schema status <datasource>

# Show migration history for a datasource
aether schema history <datasource>

# Trigger manual migration
aether schema migrate <datasource>

# Undo migrations to a target version
aether schema undo <datasource> -v <version>

# Retry a failed migration
aether schema retry <datasource>

# Baseline a datasource at a version
aether schema baseline <datasource> -v <version> [--force]
```

| Subcommand | Description |
|------------|-------------|
| `status [datasource]` | Show schema status (all or specific) |
| `history <datasource>` | Show migration history |
| `migrate <datasource>` | Trigger manual migration (refused with `409` if the record is COMPLETED and already serving, or already PENDING) |
| `undo <datasource> -v N` | Undo to target version — leader-only (`409` on a follower); `422` if the version has no undo script or fails its checksum |
| `retry <datasource>` | Retry a failed migration (clears the activation hold) |
| `baseline <datasource> -v N [--force]` | Baseline at version — leader-only (`409` on a follower or on applied history past the target version); `409` while a migration is PENDING or MIGRATING unless `--force` (#217) |

#### `aether schema status` output

`status` and `history` render as a table under the default `--format table`, and honor
`--format json`, `--format csv`, and `--format value --field <path>` like every other query
command.

| Column | JSON field | Meaning |
|--------|-----------|---------|
| `DATASOURCE` | `datasource` | Datasource name (cluster-global, not per-blueprint) |
| `STATUS` | `status` | `PENDING`, `MIGRATING`, `COMPLETED`, `FAILED` |
| `HELD SLICES` | `heldSlices` | Slice artifacts withheld from activation by this record (#760) — always empty for `COMPLETED` |
| `VERSION` | `currentVersion` | Highest version recorded |
| `LAST MIGRATION` | `lastMigration` | Filename of the last migration recorded |
| `OWNING BLUEPRINT` | `owningBlueprint` | Blueprint that declared the migrations — **whose slices this record holds** while `status` is not `COMPLETED` |

```bash
# Just the owning blueprint of one datasource
aether schema status orders_db --format value --field owningBlueprint

# Machine-readable sweep of every datasource
aether schema status --format csv
```

#### Recovering from a FAILED activation hold

A slice is withheld from activation **if and only if its own blueprint owns a datasource whose
migration is in `PENDING`, `MIGRATING` or `FAILED`**. A failed or in-flight migration owned by any
*other* blueprint does not affect it. `COMPLETED` is the only status that releases activation.

So when a blueprint's slices sit in `LOADED` and never activate, the `OWNING BLUEPRINT` column is
the diagnostic: find the row whose owner is the stuck blueprint and whose status is not
`COMPLETED`. Rows owned by other blueprints are irrelevant no matter how broken they look.

```bash
# 1. Find the record that is holding this blueprint
aether schema status

# 2. Recover — pick ONE:
aether schema retry orders_db              # FAILED -> PENDING -> COMPLETED (re-runs the migration)
aether schema baseline orders_db -v 3      # -> COMPLETED (marks V001..V003 applied WITHOUT running them)
aether blueprints deploy org.example:my-app:1.0.1   # redeploy the owning blueprint

# 3. Confirm the hold is gone
aether schema status orders_db
```

`retry` applies to a record in `FAILED` **or `PENDING`** (#724 widened the guard — a migration
that never dispatched has no other lever short of retry or a redeploy); against `MIGRATING` or
`COMPLETED` it fails with `409 Conflict` and ``Schema for datasource '<name>' is not in FAILED
state (currently <STATUS>) — retry applies to FAILED or PENDING migrations only``, naming the
status it actually observed. `baseline` requires an
existing record — it inherits that record's owning blueprint rather than inventing one, so
baselining a datasource that has never been published fails with `404 Not Found` and
``Schema status not found for datasource '<name>'``.

`undo` and `baseline` both require this node to be the cluster leader (#543) — a non-leader node
refuses immediately with `409 Conflict` and ``Schema <operation> for datasource '<name>' requires
the leader node — current leader: <id>`` (leader suffix omitted when unknown), rather than
attempting the write and rolling back; the orchestrator's own single-flight fence is in-process
only and does not protect a schema row from a second node mutating it concurrently. Both then
delegate to the schema orchestrator's real `undoTo` / `baseline` operation and report its own
re-read of the outcome — status is always `COMPLETED` on success, never a bare `PENDING` (the prior
`undo` implementation wrote `PENDING` and reported success without ever running the undo script,
which silently held the owning blueprint's slices instead of undoing anything). `undo` against a
target version with no matching `U<version>__*.sql` script, or one whose checksum no longer
matches the script content, fails with `422 Unprocessable Entity` rather than a generic `500`.
`baseline` against a datasource with versioned migrations already applied past the requested
version fails with `409 Conflict` (``Baseline conflict for datasource '<name>': versioned
migrations already applied up to version <existingVersion>``) — undo to the target version instead,
or baseline at (or above) the existing version.

A republish does not silently undo an `undo` or a `baseline` (#834). The declared version still wins on a publish, but
`aether blueprints deploy`, `publish` and `upload` refuse with `409 Conflict` when the blueprint declares a version above the one
the operator left. The message names the datasource, the intervention (`undo` or `baseline`), the version left, and the versions
that would be applied again. To keep the undo, deploy a blueprint that declares the lower version. To accept the re-migration,
repeat the command with `--force`. Declaring only versions at or below the one left is not refused. A record undone or baselined
by a build older than #834 is not guarded. [verified: `BlueprintPublishOwnershipTest` `UndoneRepublishGuard`; `BlueprintForceOptionTest` for the flag]

`migrate` similarly refuses (#760 review BLOCKING 1) when the record is `COMPLETED` **and** the
owning blueprint has at least one slice instance already `ACTIVE` — re-arming to `MIGRATING` would
hold the next slice reaching `LOADED` (scale-up, rolling redeploy, a rejoining node) with no
automatic recovery, since only a `PENDING` record's Put actually dispatches a migration run. The
409 names the datasource and how many active instances it is serving; `baseline` or `undo` first
if a genuine re-migration is intended. A COMPLETED record with zero live ACTIVE slices still goes
through unchanged.

`migrate` also refuses (#760/#724 review round 2 item l) when the record is already `PENDING`: a
fresh `PENDING` Put is what dispatches a migration run, so a second `migrate` call has no dispatch
effect of its own to join — it neither adds nor replaces any in-flight tracking (a `PENDING` record
can otherwise sit with zero in-flight tracking at all, which is exactly the stuck state #724 fixed)
and would only strand the record with no automatic clearing path. The 409 names the datasource.
`aether schema retry <datasource>` is the lever for a `PENDING` record and re-triggers dispatch,
not only once the record has since failed (it accepts `PENDING`, unlike `migrate` — see above).
Dispatch requires this node's deployment FSM to be the elected leader and `Active` (only that
state's handler consumes the consensus Put `retry` writes); given that, it still no-ops when either
guard `SchemaOrchestratorService.acquireLock` checks is already held — the local per-JVM fence or the
cross-node consensus lock — so a retry racing an in-progress attempt for the same datasource returns
`LOCK_HELD` rather than starting a second run. `migrate` itself does not re-trigger dispatch
`[mechanism: SchemaRoutes.guardReactivation
switches on the observed status before any orchestrator effect and returns SchemaAlreadyPending for
PENDING without writing MIGRATING]`.

The cluster leader also writes a `SCHEMA_ACTIVATION_BLOCKED` audit entry when it observes a
`FAILED` record, naming the datasource, the owning blueprint, and the held slices. The same held
slices render in the `HELD SLICES` column of `aether schema status` output (#760/#724 review round
2 item k), without waiting for that audit entry — before this fix the table stopped at `OWNING
BLUEPRINT` and `heldSlices` was reachable only via `--format json` or `--field heldSlices`.

> **Known limit — the gate scopes by migration *ownership*, not by *usage*.** A blueprint that
> reads or writes a datasource **without declaring migrations for it** is never held when that
> datasource's owner fails. `aether schema status` tells you who migrates a datasource, not who
> uses it.

Related: because datasource names are cluster-global (the default `schema/V001__*.sql` layout
names the datasource `database` for every blueprint), publishing a blueprint whose migrations claim
a datasource that a **different** blueprint already migrates is refused with HTTP 409 at deploy
time — see [`aether blueprints deploy` / `publish`](#blueprint) for the exact scope of that check.

Example:
```bash
# Check all datasource schemas
aether schema status

# Check a specific datasource
aether schema status orders_db

# Trigger migration for a datasource
aether schema migrate orders_db

# Undo to version 2
aether schema undo orders_db -v 2

# Retry a failed migration
aether schema retry orders_db

# Baseline at version 3
aether schema baseline orders_db -v 3
```

---

## Durable Topics (`aether topics`)

Operator surface for durable pub/sub consumer groups and the projections behind them (#1333). Both
commands are LOCAL: they describe, and act on, the node the CLI is pointed at.

### `aether topics groups <namespace:topic:version>`

Show every consumer group over a durable topic — one per durable subscriber method, identified as the
runtime identifies it (`artifactBase#method`) — and, per partition, which node consumes it and which
owns it, the consensus-committed cursor with its rewind epoch, the live cursor where this node runs the
consumer, and the projection state (`LIVE` / `REBUILDING`) where this node hosts the group's projection (on a node other than the consumer, `LIVE` only means the group's cursor passed the captured head, not that the local model is complete; #3736).

```bash
aether topics groups com.example:projection-events:1.0.0
```

The topic must be addressed in full (`namespace:topic:version`); a bare name is refused because it
could name two different backing streams. `replayState: UNKNOWN` means this node hosts no projection
for the group — ask the node shown as `consumerNode`.

See [Management API — Durable Topic Groups](management-api.md#durable-topic-groups).

### `aether topics rebuild <namespace:topic:version> <group>`

Rebuild the read model behind one consumer group's projection: capture the replay range, reset the
projection store to a new generation, rewind the group's committed cursor under a fenced epoch. Run it
against the node that consumes the group's partitions (`consumerNode` from `aether topics groups`); any
other node answers `409` naming that node.

```bash
aether topics rebuild com.example:projection-events:1.0.0 'com.example:orders-slice#onProjectionEvent'
```

The answer carries the new generation, the rewind token and the captured range per partition. Follow
progress with `aether topics groups`: the partition reads `REBUILDING` with `nextReplayOffset` advancing,
then `LIVE` (which off the consumer node says only that the group's cursor passed the captured head; read the model on the consumer, #3736); `committedEpoch` equals the returned token once the rewound consumer has checkpointed. A
replay event that dead-letters is skipped and stays out of the rebuilt model until redriven.

See [Management API — Rebuild Projection](management-api.md#rebuild-projection).

---

## Stream Namespaces (`aether stream`)

The `aether stream` command group (singular) operates on **namespaced** streams addressed by a
fully-qualified `namespace:stream:version` triple (version is `MAJOR.MINOR.PATCH`). It wraps the
namespaced `/api/v1/streams/*` route surface. It is the only stream command tree: the legacy plural
(`streams`) tree was removed (streams Wave 0). Its `publish` and `read` live here; its `status` is
`show`, its `create` is the catalog-addressed `create`, and its `consumers` and `consumer-group`
commands have no replacement.

> **`publish`/`read` take an address, not just a name.** They dispatch to catalog-form
> `(namespace, stream, version)` routes (management-api-versioning-spec.md §3.2, #742). A stream address
> must be the full `namespace:stream:version`. A bare name is REFUSED (#1044): it names no namespace,
> and silently assuming `system:` returned an empty result for every application stream once engine
> keys were qualified (#1040) — a well-formed empty answer indistinguishable from a stream with no
> events. The error names the form to retype, including the `system:<name>:1.0.0` spelling for a
> system stream. `aether stream list` shows the catalog address of every stream.

Exit codes: `0` success, `1` error, `2` validation, `3` not-found, `5` conflict, `6` gone,
`8` user-cancelled (the CLI-wide table under [Exit Codes](#exit-codes)).

### `aether stream list [--namespace <ns>]`

List all registered stream versions, optionally filtered to a single namespace.

```bash
aether stream list
aether stream list --namespace orders
```

### `aether stream show <namespace:stream:version>`

Show registry metadata for a specific stream version.

```bash
aether stream show orders:order-events:1.0.0
```

### `aether stream replicas <stream> <partition> [--local]`

Show per-node replica state for a stream partition — the replication/backfill-health sensor for the stream-replication class (#260/#261/#333). Renders a per-replica table (each replica's `STATE` — `SYNCING`/`CAUGHT_UP`/`LAGGING` — its `CONFIRMED` acked offset, and whether it is the partition's HRW owner) and surfaces the partition-level fields (`hrwOwner`, `servedByOwner`, `ownerHeadOffset`, `earliestRetainedOffset`, `ownerActivationBlock`) in `--format json`. A non-empty `ownerActivationBlock` names why the owner's promotion waits for an operator (#1555: a divergent peer, or members unreachable past the alarm window). Compare a `CAUGHT_UP` replica's `CONFIRMED` against `ownerHeadOffset` to spot the #333 write-idle residual (a replica that reports caught-up but lags the owner's true tail).

**`<stream>` means something different depending on `--local` (#753):**
- **Without `--local`** (default): `<stream>` must be a full `namespace:stream:version` catalog address — there is no bare-name-defaults-to-`system` convenience here (unlike `streams status/publish/read/delete`), because a bare name would silently mean a different stream than the one the caller intends (#1044), so the caller must say which one. Dispatches to the catalog-form `STREAM_REPLICAS` route.
- **With `--local`**: `<stream>` is the partition manager's raw *engine key* (`StreamManager#engineKey` — the full `namespace:stream:version` triple in every namespace, `system` included, e.g. `system:cluster-events:1.0.0`), passed through unparsed. Dispatches to `STREAM_REPLICAS_LOCAL`, keyed on that engine key rather than the catalog address.

**Owner authority:** the answering node's `ReplicaRegistry` holds the complete per-peer watermark view only when that node IS the partition's HRW owner (`servedByOwner: true`). Since #1039 the default query is **owner-forwarded**: whichever node you address resolves the partition's HRW owner and forwards there, so a successful answer is the authoritative set (`servedByOwner: true`) from any management port. Before #1039 it was served by an arbitrary STREAMING-capable delegate, which reported `servedByOwner: false` with an empty replica table on every port — indistinguishable from a partition that holds nothing.

Two conditions are reported as errors rather than as an empty table: no HRW owner resolvable at all (empty member view / pre-reconcile bootstrap), and an owner-forward loop — the node the request was forwarded to re-resolves the owner from its own membership view, disagrees, and refuses by name rather than answering from a non-owner's registry. The second is expected during failover, which is when this command is most used; the trade is an explicit `503` you can act on instead of a `200` carrying `servedByOwner: false` that reads like an empty partition.

Pass **`--local`** (#490) for the different question — what does THIS node see: the ADDRESSED node answers from its OWN registry, never forwarded, so sweeping every node's port with `--local` compares per-node views during failover diagnosis. Wraps `GET /api/v1/streams/{namespace}/{stream}/{version}/replicas/{partition}` (default) or `GET /api/v1/streams/{name}/{partition}/replicas-local` (`--local`).

```bash
aether stream replicas system:cluster-events:1.0.0 0

# Machine-readable (includes hrwOwner / servedByOwner / ownerHeadOffset)
aether stream replicas system:cluster-events:1.0.0 0 --format json

# Per-node view: what THIS node's registry holds, never forwarded, engine key form (#490)
aether stream replicas system:cluster-events:1.0.0 0 --local
aether stream replicas orders:order-events:1.0.0 0 --local
```

Example output (table):
```
NODE      STATE      CONFIRMED  HRW-OWNER
core-1    CAUGHT_UP  255        yes
core-3    CAUGHT_UP  255        no
core-4    SYNCING    240        no
```

### `aether stream hydration`

Show per-node stream hydration state — the memory/placement observability sensor for placement-aware-stream-hydration (#265). Renders a per-stream table (each stream's `DECLARED` partition count, `RINGS` materialized locally, `DEFERRED` held-but-not-yet-materialized partitions, `FLOOR-BYTES` reserved, `OVER-CEIL` whether the committed config is over the per-stream partition ceiling, and the node's `OWNER`/`REPLICA`/`NONE` placement-role tally) and surfaces the per-node budget fields (`totalAllocatedBytes`, `maxTotalBytes`, `overBudget`, `deferredPartitions`), the partition-cap fields (`perStreamCeiling`, `clusterAggregateGuard`, `currentAggregatePartitionSlots`, `aggregateHeadroom`, `configOverCeilingStreams`), and the reshuffle-lifecycle fields (`releaseCandidates`, `releasedPartitionsSinceBoot`, `materializeQueueDepth` — increment 5) in `--format json`. Answered by the STREAMING-capable node from its own `StreamPartitionManager` — a PER-NODE view, not leader-forwarded.

Materialization is placement-gated: `RINGS` drops below `DECLARED` on non-replicas and `REPLICA`/`NONE` are non-zero off-owner. Per §6 a follower that cannot admit a held partition's floor NO LONGER over-subscribes — it holds the partition metadata-only and counts it under `DEFERRED` until budget frees, when the deferred-retry hook materializes it. Partition caps (§7, increment 4) are admission control: a create over the per-stream ceiling (`1024`) or the cluster aggregate guard (`100 × nodes × maxDeclaredReplicas`) is rejected pre-commit; a follower observing an over-ceiling committed config flags it under `OVER-CEIL` / `configOverCeilingStreams` (never rejecting — the budget machinery is the memory backstop). The reshuffle lifecycle (§5/§14.2, increment 5) releases a ring on confirmed role loss (catch-up-gated + flap-debounced, freeing memory + budget while keeping the WAL) — `releaseCandidates` counts partitions debouncing toward release, `releasedPartitionsSinceBoot` the running release total, and `materializeQueueDepth` the partitions paced behind the `reshuffle_concurrency = 2` slot limit (system streams drain first). This command is how that memory win, any budget pressure, cap headroom, and reshuffle pacing are observed. Wraps `GET /api/v1/streams/hydration`.

```bash
aether stream hydration

# Machine-readable (includes totalAllocatedBytes / maxTotalBytes / overBudget / deferredPartitions,
# the partition-cap fields perStreamCeiling / clusterAggregateGuard / currentAggregatePartitionSlots
# / aggregateHeadroom / configOverCeilingStreams, and the reshuffle-lifecycle fields releaseCandidates
# / releasedPartitionsSinceBoot / materializeQueueDepth)
aether stream hydration --format json
```

Example output (table):
```
STREAM                        DECLARED  RINGS  DEFERRED  FLOOR-BYTES     OVER-CEIL  OWNER  REPLICA  NONE
orders                        4         4      0         5320704         false      4      0        0
system:cluster-events:1.0.0   1         1      0         2660352         false      1      0        0
```

### `aether stream tail <namespace:stream:version> [options]`

Tail events from a stream version. Tailing is **polling-based** (paginated GETs against
`/api/v1/streams/{ns}/{stream}/{ver}/events`); each event payload is printed on its own stdout line. Press Ctrl-C to
stop. A streaming SSE/WebSocket subscription is **deferred to issue #212**.

```bash
aether stream tail orders:order-events:1.0.0
aether stream tail orders:order-events:1.0.0 --from-offset 100 --max-events 200
aether stream tail orders:order-events:1.0.0 --no-follow   # one-shot drain, then exit
```

| Option | Description |
|--------|-------------|
| `--interval` | Polling interval in milliseconds (default `500`) |
| `--from-offset` | Initial offset to read from (default `0` — from beginning) |
| `--max-events` | Max events per poll page (default `100`, server-capped at `1000`) |
| `--follow` / `--no-follow` | Keep polling (default) vs. one-shot drain then exit |

### `aether stream create <namespace:stream:version> [--partitions N]`

Create a stream at a catalog address and register it in the catalog. Idempotent: an address that
already exists reports `exists`. `--partitions N` overrides the server-side default partition count; on a stream that
already exists with another count the command is refused (`409`), naming both.
Wraps `POST /api/v1/streams/{namespace}/{stream}/{version}`.
There is no replication option: the stream takes the committed cluster `[replication]` defaults (#1564;
built-in `replication_factor` 3, `confirmation_factor` 2), so a publish to it needs one registered peer.

An address in the `topic` or `entity` namespace is refused with `400` (`ReservedStreamName`), because
those stream kinds are created only by internal provisioning (durable topics, entity keyspaces). The
command prints the server's problem detail, for example `Failed to create stream: Stream name
'topic:foo:1.0.0' uses the reserved prefix 'topic:'; streams under it are created only by internal
provisioning`, and exits non-zero. See the management API's *Reserved stream-name prefixes*.

```bash
aether stream create orders:order-events:1.0.0
aether stream create orders:order-events:1.0.0 --partitions 8
```

### `aether stream publish <namespace:stream:version> <message> [--partition N]`

Publish a text message to a stream. The message is base64-encoded automatically. Takes the full
`namespace:stream:version` address; a bare name is refused (spell a system stream
`system:<name>:1.0.0`). Wraps `POST /api/v1/streams/{namespace}/{stream}/{version}/publish`.

`--partition N` targets a specific partition; omitted, it defaults to **partition 0** (unchanged
behavior). This command does no key-based routing — Management-API publish writes untyped bytes
with no event to extract an `@PartitionKey` from (unlike an app publish, #507), so `--partition`
is a direct, deliberate target choice, not a routing key. Naming a partition outside the stream's
declared range fails with `400 Bad Request` naming the valid range.

```bash
aether stream publish system:my-events:1.0.0 "Hello, world!"
aether stream publish orders:order-events:1.0.0 "Hello, world!"
aether stream publish orders:order-events:1.0.0 "Hello, world!" --partition 2
```

### `aether stream read <namespace:stream:version> <partition> [--since <offset>] [--limit <N>]`

Read events from a specific partition of a stream. Takes the full `namespace:stream:version`
address; a bare name is refused (spell a system stream `system:<name>:1.0.0`). Optional `--since <offset>` selects the
starting offset (maps to `?from=`), and `--limit <N>` caps the number of events returned (maps to
`?max=`). Wraps `GET /api/v1/streams/{namespace}/{stream}/{version}/read/{partition}`.

```bash
aether stream read system:my-events:1.0.0 0
aether stream read orders:order-events:1.0.0 0
aether stream read orders:order-events:1.0.0 0 --since 100 --limit 50
```

### `aether stream delete <namespace:stream:version> [--force]`

Force-purge a specific stream version. Prompts for confirmation unless `--force` (`-f`) is given.
Writes to `system:*` streams are rejected by the server with `405`.

```bash
aether stream delete orders:order-events:1.0.0
aether stream delete orders:order-events:1.0.0 --force
```

### `aether stream group create <namespace:stream:version> <group> [--initial-position earliest|latest]`

Create a durable consumer group on a stream version.

```bash
aether stream group create orders:order-events:1.0.0 fulfillment
aether stream group create orders:order-events:1.0.0 fulfillment --initial-position earliest
```

### `aether stream group delete <namespace:stream:version> <group> [--force]`

Delete a durable consumer group; releases its reference on the stream version. Prompts for
confirmation unless `--force` (`-f`) is given.

```bash
aether stream group delete orders:order-events:1.0.0 fulfillment --force
```

---

## Pub/Sub Topics

Pub/sub topics share the streams' `namespace:topic:version` addressing model (the topic-flavored
view of the same `ResourceAddress` abstraction — see [Stream Namespaces](#stream-namespaces-aether-stream)).
A bare/legacy topic name has its namespace derived from the publishing slice's blueprint Maven
coordinates (`groupId.artifactId`) and its version defaulted to `1.0.0`; an explicit
`namespace:topic:version` declaration in slice config is accepted verbatim. The `system` namespace is
reserved for framework topics.

Unlike streams, pub/sub is an in-process, declaration-driven delivery mechanism: there is **no
`aether topic` CLI command group** and **no topic management HTTP route**. Operators inspect topic
wiring (publishers, subscribers, and their resolved `namespace:topic:version` addresses) through the
topology graph — `GET /api/v1/slices/topology` — where pub→sub edges
are matched on the resolved canonical address.

---

## Cluster Management

### `aether cluster init`

Generate a `cluster-config.toml` interactively (default) or in batch mode driven by flags. Used as the first step of cluster setup; the resulting file is consumed by `aether cluster bootstrap`.

```bash
# Interactive wizard (default)
aether cluster init --output cluster-config.toml

# Batch mode — driven by --target plus per-target flags
aether cluster init --target docker --name test-cluster --core-nodes 5 --output cluster-config.toml

# Strict non-interactive mode — fails fast if required flags are missing (P-NEW-G)
aether cluster init --non-interactive --name test-cluster --core-nodes 5 --output cluster-config.toml
```

| Option | Description |
|--------|-------------|
| `--output` | Output path (default `cluster-config.toml`) |
| `--force` | Overwrite an existing output file wholesale. Without it, an existing file is **merged into in place** — see "Re-running against an existing file" below. |
| `--merge` | Consent, given up front, to every edit the merge would make to an existing file — rewriting `init`-generated keys whose value differs from the new flags/answers, and appending generated keys, sections or firewall rules the file lacks. Batch mode refuses without it (non-zero exit, file untouched); interactive mode asks instead. |
| `--non-interactive` | Force non-interactive mode; default `--target=docker` if absent, fail fast on missing required flags (P-NEW-G, 2026-05-21). Required for CI/integration test usage (TC-07-J3). |
| `--name` | Cluster name (regex `^[a-z][a-z0-9-]{0,62}$`) |
| `--target` | Deployment target: `docker`, `ssh`, `cloud`, or `forge` |
| `--core-nodes` | Consensus tier size: 5 (minimum), 7 (recommended) or 9 (maximum). Must be odd. **Required for every target, `ssh` included** — see the note below |
| `--worker-nodes` | Worker tier size (default 0). Not bounded by the consensus-tier maximum. For an `ssh` target it is the remainder of `--hosts` after `--core-nodes` and must not be given |
| `--hosts` | SSH hosts (ssh target only), comma-separated |
| `--ssh-user`, `--ssh-key`, `--ssh-port` | SSH credentials (ssh target only) |
| `--provider`, `--region`, `--instance-type`, `--credential-env` | Cloud target only. `--credential-env`: hetzner takes the token's env var name; aws, gcp and azure take repeated `<key>=<ENV_VAR>` (e.g. `secret_access_key=MY_SECRET`), keys not named default to `<PROVIDER>_<KEY>` |
| `--zone` | gcp only; required, no default (a zone derived from the region can name one that does not exist) |
| `--db-host`, `--db-port`, `--db-name`, `--db-user`, `--db-password-env` | Optional Postgres backing store |
| `--firewall` | Firewall preset: `standard`, `restrictive`, `open`, `custom` |
| `--admin-cidr`, `--internal-cidr` | Restrictive firewall preset only |
| `--tls`, `--tls-cert-env`, `--tls-key-env` | TLS mode: `auto` (default) or `env` |
| `--secret`, `--secret-env` | Cluster secret mode: `auto` (default) or `env` |

When `--non-interactive` is set without `--target`, the command applies `--target=docker` as the default. Missing required flags (e.g. `--core-nodes` for docker target) produce a `MissingField` failure and a non-zero exit code rather than dropping into prompts.

**Behaviour change (#1019): `--core-nodes` is now required for an `ssh` target too.** Previously an `ssh` batch run needed no count — the whole of `--hosts` became the cluster and the core/worker split was derived from its length. That derivation is what #1019 removed, so the split is now stated: `--core-nodes` names the consensus tier and the worker tier is whatever `--hosts` holds beyond it. An `ssh` invocation that passed only `--hosts` before will now fail with `Required field missing or invalid: --core-nodes`. `--worker-nodes` is refused on an `ssh` target rather than ignored, since the remainder is not a free choice there.

#### Re-running against an existing file (#311)

The file is the operator's. Without `--force`, `init` rewrites **only the lines holding keys it
generates**, and every other line — comments, blank lines, section order, value spelling, hand-added
keys, sections and `[[…]]` tables — is left byte-for-byte. Concretely:

- **Same answers → byte-identical file, not rewritten.** Re-running with unchanged flags changes
  nothing (`Merged into <path>: already matches the answers, nothing changed` / `Unchanged <path>`);
  the file is not written, so its mtime and mode stay.
- **Every other edit needs consent.** The merge first lists what it would do — `section.key: <old>
  → <new>` for a generated key whose value you changed by hand, `+ section.key` or
  `+ …allow_ingress[port=…, protocol=…, source_cidr=…]` for a generated key, section or rule the
  file lacks. Batch mode (`--non-interactive` or `--target`) **refuses** with that list and exits
  non-zero unless `--merge` is given; interactive mode prints it and asks once (`[y/N]`, default
  leaves the file untouched). With consent, a differing value is rewritten on its own line — the
  key's spelling and any trailing `# comment` stay — and missing keys are appended into their
  section (under a new header when the section exists only through dotted keys), missing sections
  after the nearest preceding generated section the file has.
- **Why an addition needs consent:** generated `[[source.primary.firewall.allow_ingress]]` rules are
  matched by port, protocol and CIDR (a rule you re-described is not duplicated). A rule you
  narrowed from `0.0.0.0/0` to your CIDR, or deleted, is to the merge a *missing* generated rule,
  and appending it would re-open the port — so it is listed by CIDR and refused without consent.
  Rules `init` does not generate are kept. **Nothing is ever removed:** a changed `--admin-cidr`
  adds the new admin rules (with consent) and keeps the old ones, listed as kept — remove them by
  hand, or use `--force`.
- **Keys `init` does not generate are listed** (`kept N key(s) init does not generate — …`), because
  a merge cannot tell a hand-added key from one `init` used to generate and no longer does.
- **A file the merge cannot read is refused, never clobbered** — including valid TOML using a
  feature the reader does not support (dates and times); the message names the reason and
  `--force`.
- The generated header comments (`# Topology: …`) are comments and are not rewritten; after a
  changed answer they may describe the previous answers.

### `aether cluster scaffold`

Emit a deployment-manifest template with `aether.cluster` and `aether.node-id` labels pre-set. Operators get a working starting point that's correct-by-construction — no chance of forgetting to label containers, which would otherwise leave cross-cluster tooling unable to distinguish two clusters sharing infrastructure.

```bash
aether cluster scaffold --name <cluster-name> --template docker-compose [--nodes N] [--image IMG] \
                        [--mgmt-port-base 5150] [--app-port-base 8070] [--cluster-port 6000] > compose.yml
```

| Option | Description |
|--------|-------------|
| `--name` | Cluster name (regex `^[a-z][a-z0-9-]{0,62}$`) |
| `--template` | Output template. Currently `docker-compose` |
| `--nodes` | Compose-fixed node count (default 5, minimum 5) |
| `--image` | Container image (default `aether-node:local`) |
| `--mgmt-port-base` | Host port base for management API (default 5150) |
| `--app-port-base` | Host port base for application HTTP (default 8070) |
| `--cluster-port` | QUIC cluster transport port (default 6000) |

Example:
```bash
aether cluster scaffold --name us-prod --template docker-compose --nodes 5 > compose.yml
docker compose -f compose.yml up -d
```

The generated manifest:
- Sets `aether.cluster=<name>` on every service (matches what `DockerComputeProvider.buildRunCommand` sets on CTM-provisioned replacements)
- Sets `aether.node-id=node-N` on each compose-fixed service
- Uses `restart: "no"` per the CTM auto-heal contract (see `aether/docs/operators/deployment-recovery.md`)
- Provisions a per-cluster bridge network `aether-<name>-network`
- Emits `AETHER_CLUSTER_SECRET` as a required `${AETHER_CLUSTER_SECRET:?...}` shell reference, never
  a literal — `export AETHER_CLUSTER_SECRET=<your-secret>` before `docker compose up` (#684). A file
  generated before this fix instead has the value baked in as
  `AETHER_CLUSTER_SECRET: "change-me-cluster-secret"`; see `SECURITY.md`'s `cluster_secret` hygiene
  section for the migration steps and for what this fix does and does not close.

See `aether/docs/operators/multi-cluster-deployment.md` for the full labeling model.

### `aether cluster scale`

Scale one source and role of the cluster topology.

```bash
aether cluster scale [--source <name>] [--role <role>] --count <N>
```

| Option | Description |
|--------|-------------|
| `--source` | Source name. Omit it and the server infers the source, which works when exactly one source declares the role. |
| `--role` | `core`, `worker` or `spot`. Defaults to `core`. |
| `--count` | Target node count for this source and role. |
| `--yes`, `--force` | Skip interactive confirmation (required in non-interactive shells) |
| `-o json` | Output raw JSON (`-o=<format>`; `--json` never existed — corrected 2026-08-09) |

Examples:
```bash
# Single-source cluster — the source is unambiguous, so naming it is optional
aether cluster scale --role core --count 7

# Multi-source cluster — name the source that absorbs the change
aether cluster scale --source hetzner-eu --role core --count 7
aether cluster scale --source aws-us --role worker --count 12
```

Default output is the confirmation line only:
```
Scale successful.
```

Pass `-o json` for the counts the server applied:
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

Omitting `--source` in a cluster where several sources carry the role is refused, listing the
candidates:

```
Role 'core' is declared by 2 sources (hetzner-eu, aws-us). Re-run naming one with --source.
```

A `(source, role)` the topology does not declare is also refused rather than created — otherwise a
mistyped source name would become a real provisioning target. Add the pair to the config and use
`aether cluster apply` instead.

Scaling a cluster with no stored config (e.g. right after a `docker compose down -v` volume wipe and
fresh bootstrap — #335) is refused the same way, not created from the scale request: a `--count`
alone has no source but the operator for the version or deployment settings a config needs (cluster
name is the one exception the node already knows in-process, but the route has no way to read it).
The error names the actual recovery:

```
No cluster configuration stored. A scale request cannot create one — it carries only
source/role/count, not the cluster name, version, or deployment settings a config requires. Run
'aether cluster bootstrap <aether-cluster.toml>' first, then retry 'aether cluster scale --role core
--count 7'.
```

**Quorum safety is validated by the server, not the CLI.** A per-source count is not the cluster
total: scaling one core source to 1 is legal when another source carries 2. Only the server holds
the whole topology, so only the server can do that arithmetic. It checks the resulting cluster-wide
core total (at least 3, odd, within `core.min`/`core.max`); worker and spot counts carry no quorum
constraint.

Scaling is destructive (a scale-down terminates nodes), so it prompts for confirmation in an
interactive shell. Pass `--yes` (or `--force`) to skip the prompt; a non-interactive shell without
`--yes` refuses to proceed.

### `aether cluster topology`

Show cluster topology with per-node details including role, health, hostname, and zone.

```bash
aether cluster topology
```

| Option | Description |
|--------|-------------|
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

The `ASSIGNED` column shows the CDM-assigned role (from the KV-Store `ActivationDirective`),
distinct from the `ROLE` (self-asserted descriptor) column. When they diverge — e.g. `ROLE=core`
but `ASSIGNED=WORKER` — the node was demoted by the controller and runs in observer mode.

Example:
```bash
aether cluster topology

# Output (table):
# NODE              ROLE        ASSIGNED    HEALTH        HOSTNAME              ZONE            ADDRESS
# node-1            ACTIVE      CORE        HEALTHY       aether-node-1                         aether-node-1:6000
# node-2            ACTIVE      CORE        HEALTHY       aether-node-2                         aether-node-2:6000
# lb-passive        PASSIVE     UNASSIGNED  HEALTHY       aether-lb                             0.0.0.0:7000
```

### `aether cluster topology circuit-breaker status`

Show the CTM (Cluster Topology Manager) provisioning circuit breaker state. There is one breaker per source binding: a source trips after 3 consecutive provisioning failures in that source and halts provisioning in that source only, until reset; another source keeps provisioning. The top-level fields aggregate (worst count, latest window, tripped when any source is); `sources` shows each source that holds a failure. A refusal counted before any source was resolved shows as `(unresolved)` and gates nothing.

```bash
aether cluster topology circuit-breaker status
```

Example output:
```json
{"consecutiveFailures": 3, "trippedAt": 3, "nextAllowedMs": 1762372800000, "tripped": true, "sources": {"hetzner-eu": {"consecutiveFailures": 3, "tripped": true, "nextAllowedMs": 1762372800000}}}
```

### `aether cluster topology circuit-breaker reset`

Operator-triggered reset of the CTM provisioning circuit breaker. Use after fixing the underlying provisioning issue (provider credentials, network connectivity, capacity quota) when none of the auto-recovery triggers (`scale`, node-ready, phase NORMAL, leader handoff) have fired. Returns the prior consecutive-failure count. `--source <name>` resets only that source's breaker; without it every source's breaker is reset (and the count is the sum).

```bash
aether cluster topology circuit-breaker reset
aether cluster topology circuit-breaker reset --source hetzner-eu
```

Example output:
```json
{"status": "reset", "priorFailureCount": 3}
```

### `aether cluster topology auto-heal status`

Show whether CTM auto-heal (deficit-driven replacement provisioning) is currently enabled. Operator-controlled gate, distinct from the failure-driven circuit breaker.

The toggle is a durable cluster fact (#685), stored in the consensus-replicated KV, not in the leader process's memory — a leader failover no longer reverts an operator's disable. **A read reflects the log applied LOCALLY; the disable becomes visible on a node when that node applies the committed Put — bounded by consensus latency, not zero; a node behind on apply answers the previous value until then.**

```bash
aether cluster topology auto-heal status
```

Example output:
```json
{"enabled": true}
```

### `aether cluster topology auto-heal disable`

Disable CTM auto-heal — `handleDeficit` becomes a no-op until re-enabled. The cluster also deletes no instance on its own initiative while disabled (a departed node, a surplus trim, a never-joined zombie): its VM is kept for diagnosis and the `instance-reap-held` event names it (#1038). Use during disruption-budget testing, planned maintenance windows, or scenarios where the cluster must not automatically rebuild after node loss. The worker and community paths are held too (no worker provision or terminate and no new community placement operation on the cluster's own initiative; `auto-heal-scaling-held` names the source/role or community), except an operator-directed retirement and a desired count or community `target_size` changed while disabled (only that source/role or community is released), which is explicit intent and is acted on. A surplus core member is not drained on the cluster's own initiative either (`auto-heal-scaling-held` with subject `core`), unless a core count different from the one recorded at disable time is committed while disabled (#3324); an explicit `aether nodes drain <nodeId>` drains one surplus core, and `aether cluster topology auto-heal enable` resumes the automatic drain. Already-in-flight provisioning attempts continue to completion. Writes through the consensus-backed command path (see the staleness note under `status`); a same-state call (per this node's local, possibly stale view) still writes through unconditionally rather than short-circuiting.

```bash
aether cluster topology auto-heal disable
```

Example output:
```json
{"enabled": false, "previousState": true}
```

### `aether cluster topology auto-heal enable`

Re-enable CTM auto-heal. If a deficit is pending, the next reconcile picks it up immediately on the node applying the write. Writes through the consensus-backed command path (see the staleness note under `status`); a same-state call (per this node's local, possibly stale view) still writes through unconditionally rather than short-circuiting.

```bash
aether cluster topology auto-heal enable
```

Example output:
```json
{"enabled": true, "previousState": false}
```

### `aether cluster topology role-mismatches`

List provisioned nodes whose advertised role label disagrees with the role the leader provisioned them with (#689). A node's role is a self-asserted label (`AETHER_ROLE` → `aether-role`); a blank or unknown label is classified **CORE** by every peer, deliberately, so an intended worker whose label never arrived silently joins the core set and every community-tier mechanism gated on "positively not a core" is suppressed on it. This is that fact without log access; the leader also logs it at WARN on every join of such a node. Leader-scoped and intent-based: only nodes this leader provisioned are compared, the intent is kept until the node is decommissioned, a still-mislabelled restart under the same id is re-listed and a correctly relabelled rejoin clears the entry. See `GET /api/v1/cluster/topology/role-mismatches` in `management-api.md` for the full scope statement.

```bash
aether cluster topology role-mismatches
```

| Option | Description |
|--------|-------------|
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

Example:
```bash
aether cluster topology role-mismatches

# Output (table):
# NODE                      INTENDED    ADVERTISED    CLASSIFIED
# worker-3                  worker                    CORE
```

Example output (`--format json`):
```json
{"mismatches": [{"nodeId": "worker-3", "intendedRole": "worker", "advertisedRole": "", "classifiedAs": "CORE"}]}
```

### `aether cluster communities`

Show worker communities: lifecycle state (`FORMING` / `ACTIVE` / `DEGRADED` / `DISSOLVED`), target size,
roster and the leader's live-member count. Wraps `GET /api/v1/cluster/communities`, or
`GET /api/v1/cluster/communities/{id}` when an id is given.

```bash
aether cluster communities
aether cluster communities default:local:0
```

`liveMembers` is the leader's instantaneous observation, not committed state, and is `null` when it cannot
be observed. A worker that fenced itself after losing the core is shown as `DEGRADED`, never `DISSOLVED`;
see `GET /api/v1/cluster/communities` in the management API reference.

### `aether cluster clear-placement`

Clear ONE parked community placement operation (#241), by community id, after you checked the nodes it names. A placement operation (a worker
replacement, a scale-down, a community retirement) is parked when its drain acknowledgement never came (`DRAIN_UNCERTAIN`: the previous worker may
or may not be drained) or when it is `BLOCKED` by a conflict the reconciler cannot resolve and whose target node it has not observed. The cluster raises
`community-placement-parked` with the command to run. Wraps `POST /api/v1/cluster/communities/placement/clear/{id}`.

```bash
aether cluster clear-placement stable --reason "old-worker is drained and its instance is gone"
```

| Option | Description |
|--------|-------------|
| `--reason` | What you checked on the nodes before clearing (required; recorded in the audit event) |

The clear closes the operation and nothing else: the previous worker and the replacement are NOT removed, drained or terminated, and the next
reconcile pass recomputes the community from what is there. Exit codes: 0 cleared, 3 the community has no operation, 1 any other refusal (the
operation is not parked, or the node is not the leader) or failure, 2 a missing or blank `--reason`.

### `aether cluster drain-attest`

End the RUNNING drain of ONE node on your statement that the drain's own process runs nowhere (#3413 E5). A running drain that nothing else can end (its
machine was never confirmed powered off, or the node restarted or never came back) blocks every later commanded drain, and the cluster raises a warning for
it. Wraps `POST /api/v1/nodes/drain-attest/{id}`.

```bash
aether cluster drain-attest core-1 --confirm-gone
```

| Option | Description |
|--------|-------------|
| `--confirm-gone` | State that the drain's own process of this node runs nowhere (required; the cluster cannot check it and records your name in the `drain-attested` event) |

The cluster refuses (nothing ended) while it shows that process live, or cannot tell which process the node runs (for example right after a leader change);
a node that restarted, so that the leader has recorded a different process for it, is accepted without stopping it. If the process in fact still runs,
the next drain may push at the same time. Exit codes: 0 ended, 3 the node has no open drain, 1 any other refusal (the process is shown live or not known,
the drain changed while it was checked, or the node is not the leader) or failure, 2 a missing `--confirm-gone`.

### `aether cluster node-ids reserve`

Reserve node ids `<source>-<role>-<n>` for one source and role (#1715). The core leader advances a committed per-`(source, role)` high-water counter
and answers only after the advance is committed, so an id this command prints is never issued again: not to another caller, not after a restore, and
not if you never provision anything with it (the ordinal is then a gap, never a reuse). Wraps `POST /api/v1/cluster/node-ids/reserve`.

```bash
aether cluster node-ids reserve --source hetzner-eu --role worker --count 3
# Reserved: hetzner-eu-worker-4, hetzner-eu-worker-5, hetzner-eu-worker-6
```

| Option | Description |
|--------|-------------|
| `--source` | Source name (required) |
| `--role` | Node role: core, worker or spot (default: core) |
| `--count` | Number of ids to reserve, 1 to 1000 (required) |

The first reservation for a source and role starts above the ids bootstrap took (the persisted configuration's count) and above every id ever admitted as
a node of that source and role. A reservation that loses the compare-and-set to a concurrent one retries, and is refused with `409` after three losses,
with nothing reserved. `--output json` returns the response of the REST endpoint. `cluster apply` does not call this command yet.

### `aether cluster governors`

Show the per-slice governor assignment across the cluster — which node currently owns the governor role for each slice. Wraps `GET /api/v1/cluster/governors`.

```bash
aether cluster governors
```

### `aether cluster provisioning`

Show leader provisioning diagnostics — why a core-membership deficit is or is not being filled (configured vs counted-core membership, effective capacity, deficit, the arm + reached-full-membership latches, quorum safety, deficit-run age, the precise suppression reason, the provisioning circuit-breaker state, and the most recent provisioning failure). Surfaced only on the leader that owns a Cluster Topology Manager; against any other node it returns a `leader: false` body with zeroed counters and an explanatory reason. Wraps `GET /api/v1/cluster/provisioning`.

```bash
aether cluster provisioning

# Machine-readable
aether cluster provisioning --format json
```

| Option | Description |
|--------|-------------|
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

### `aether cluster membership`

Show the queried node's membership diagnostics — the responding node's authoritative membership-FSM lifecycle view plus its quorum-loss self-drain readiness. Renders a per-peer table (each tracked peer's FSM state, role, incarnation, and whether it is in the strict `Member`-only quorum set and the counted `Member`+`Suspect` set) followed by the summary counts (strict member count, quorum threshold, below-threshold flag, armed latch). Use to diagnose SWIM-under-concurrent-loss — per survivor, which peers are SUSPECT/DEAD and whether this node's self-drain window is armed and below threshold. **Per-node local view** (not leader-forwarded) — target a specific node (`-c <host>`) to read its view. Wraps `GET /api/v1/cluster/membership`.

Since #590 the response also carries `coreAbsence` — the **community tier's** fence, alongside the core tier's. It answers "is this node about to dissolve because it has lost the core", with `remainingMs` counting down to the local dissolve. Like the quorum-loss summary fields, it lives at the response root, so it is shown by `--format json` rather than in the per-peer table:

```bash
# Is this node about to fence itself? (the field to watch during a suspected partition)
aether cluster membership -c <suspect-host> --format json | jq .coreAbsence
```

`coreAbsence.armed: false` means the node has never heard the core — cold-starting, **not** isolated. `fenced: true` means the local dissolve has already fired and the node has stopped serving; recovery is a re-join. Query the *suspect* node directly: a node losing the core is precisely the one whose view the leader cannot fetch for you.

```bash
aether cluster membership

# A specific survivor's view during a multi-core-loss window
aether cluster membership -c <host>

# Machine-readable
aether cluster membership --format json
```

| Option | Description |
|--------|-------------|
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

Example output (table):
```
NODE    STATE    ROLE  INCARNATION  STRICT-CORE  COUNTED
core-1  Member   core  1            yes          yes
core-3  Suspect  core  2            no           yes
core-4  Dead     core  2            no           no

strict=2  threshold=3  below=true  armed=true
```

### `aether cluster ownership`

Show the queried node's committed ownership + fence view (#345 item 1f) for a domain — for every partition/key the responding node has committed in that domain: the owner `NodeId`, the committed fence `Epoch`, the node's LOCAL per-domain epoch high-water, and whether the entry is `fenced`. Renders a per-entry table (`identity`, `owner`, the committed epoch split into `EPOCH-INC`/`EPOCH-TERM`/`EPOCH-CTR`, the local high-water split into `HW-INC`/`HW-TERM`/`HW-CTR`, and `FENCED`; the cluster incarnation leads each epoch, #1529). Use to verify the ownership fence engaged after a takeover: the committed epoch is the fencing token the Rabia applier uses to reject a deposed owner's strictly-older epoch, and `FENCED=true` pinpoints the node/arc that has already observed a newer epoch than the still-committed owner (the deposed-owner window). **Per-node local view** (not leader/owner-forwarded) — target a specific node (`-c <host>`) to read its committed + high-water view. Wraps `GET /api/v1/ownership/{domain}`.

The `<domain>` argument is one of `community` (governor ownership — identity is the community id, owner is the governor), `dht` (DHT partition ownership — identity is the partition id), or `stream` (stream-partition ownership — identity is `{stream}:{partition}`). Any other value is rejected with an error.

```bash
# Stream-partition ownership + fence epochs
aether cluster ownership stream

# DHT partition ownership on a specific node
aether cluster ownership dht -c <host>

# Machine-readable
aether cluster ownership community --format json
```

| Option | Description |
|--------|-------------|
| `<domain>` | Ownership domain: `community`, `dht`, or `stream` (required positional argument) |
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

`FENCED` is `true` when the local high-water is strictly after the committed epoch — this node has observed a newer epoch than the committed owner record shows, so the committed owner would be rejected as stale here. In steady state `HW-INC`/`HW-TERM`/`HW-CTR` equal `EPOCH-INC`/`EPOCH-TERM`/`EPOCH-CTR` and `FENCED` is `false`.

Example output (table):
```
IDENTITY  OWNER   EPOCH-INC  EPOCH-TERM  EPOCH-CTR  HW-INC  HW-TERM  HW-CTR  FENCED
orders:0  core-1  1          7           3          1       7        3       false
orders:1  core-2  1          7           1          1       8        0       true
```

### `aether cluster journal`

Dump the target node's transition journal (cluster-topology-overhaul spec, Wave 1) — a bounded per-node ring buffer recording every membership-FSM transition (layer `FSM`) and every transport peer-lifecycle transition (layer `PEER`), plus the dialer expected-vs-actual Hello diagnostic and the boot future-history detection. Wraps `GET /api/v1/cluster/journal`.

**Per-node scope:** the journal is local to the node serving the request — target a specific node (`-c <host>`) to read its view (e.g. the leader's view AND the victim's view during a chaos window).

```bash
# Both layers, most recent 256 entries per layer
aether cluster journal

# Only membership-FSM transitions
aether cluster journal --layer fsm

# Only transport peer-lifecycle transitions, last 50 entries
aether cluster journal --layer peer --limit 50
```

| Option | Description |
|--------|-------------|
| `--layer` | Journal layer to dump: `fsm` or `peer` (default: both, merged in sequence order) |
| `--limit` | Maximum number of entries per layer, newest kept (default: 256) |
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

Example output (table):
```
# SEQ      TIME(MS)       LAYER  NODE              FROM            TO              CAUSE                             INC    ROLE
# 17       1765432100123  FSM    node-3            Suspect         Dead            Stopped                           2      core
# 18       1765432100456  PEER   node-3            CONNECTED       REMOVED         authoritative-remove              -1
```

### `aether cluster audit`

**Phase 3 PR-C (lifecycle reconciler):** show recent `audit.lifecycle.commands` events seen by the target node. Backed by the per-node in-memory `RecentCommandsBuffer` populated via a tee on the lifecycle audit publisher.

Each `LifecycleCommand` emitted via `LifecycleWriter.applyCommand(...)` produces a `CommandReceived` + `CommandApplied` pair in the buffer. Use this to inspect operator-issued `aether nodes decommission|force-on-duty|...` actions, and (Phase 4-5) reconciler-emitted recovery commands.

**Per-node scope:** the buffer is local to the node serving the request. Target the leader (`-c <leader-host>`) for cluster-wide visibility. RC2 follow-up: full stream subscription survives restarts and cross-node fan-out.

```bash
# All events the local node has seen (most recent 100)
aether cluster audit

# Only operator-emitted events
aether cluster audit --source operator

# Reconciler-emitted events in the last hour
aether cluster audit --source reconciler --since 1h

# Specific ISO-8601 window, limit 50, JSON output
aether cluster audit --since 2026-05-23T10:00:00Z --limit 50 --format json
```

Options:

| Option | Description |
|--------|-------------|
| `--source <name>` | Filter by emitter discriminator: `operator`, `reconciler`, `ctm`, `drain_coordinator`, `bootstrap`, `unknown`, or `all` (default). Case-insensitive. |
| `--since <when>` | Time window. Accepts epoch-millis, ISO-8601 (`2026-05-23T10:00:00Z`), or relative duration (`30s`, `5m`, `1h`, `2d`). Default: entire buffer. |
| `--limit <N>` | Max entries to return. Default: 100. Capped by buffer capacity. |

### LifecycleReconciler observability (Phase 4 PR-D)

**No dedicated CLI subcommand.** Observability for the leader-only
`LifecycleReconciler` (see `aether/docs/specs/membership-architecture-v2-spec.md`) is exposed through the
audit channel:

- **`aether cluster audit --source reconciler`** — surfaces the reconciler's rule
  emissions. After the Phase 5 PR-E enforcing flip, five rules emit a
  `CommandReceived` + `CommandApplied` pair (KV write applied); the two audit-only
  rules (`JoiningStuckAlert`, `StoppedZombie`) and any rule with operator-overridden
  `enforce=false` emit a `CommandReceived` only.

```bash
# Tail reconciler activity (per spec §7.3)
aether cluster audit --source reconciler --since 5m
```

**Operator escape hatch — dry-run override.** To roll an enforcing rule back to
audit-only (e.g. when a false-positive storm surfaces in production), set
`enforce = false` on the offending rule in `aether.toml`:

```toml
[reconciler.rules.joiningTimeout]
enforce = false

[reconciler.rules.onDutyFaulty]
enforce = false
```

Setting all five enforcing rules to `enforce = false` reverts the reconciler to the
Phase 4 dry-run shape. The rule still ticks and still emits `CommandReceived` audit
events — only the KV write is suppressed. Note that `JoiningStuckAlert` and
`StoppedZombie` are audit-only forever per spec §7.1 and do not honour a
`enforce = true` override.

### `aether cluster generation`

Show the current cluster generation snapshot as observed by the queried node. The snapshot summarises the leader-projected epoch, core members, communities, and DHT partition ownership. See [`cluster-generation-spec.md`](../specs/cluster-generation-spec.md) §14.

```bash
aether cluster generation
```

| Option | Description |
|--------|-------------|
| `--format` | Output format: `table` (default), `json`, `value`, `csv` |

Example:
```bash
aether cluster generation

# Output (table):
# Epoch:              1:7:142
# Mode:               HIERARCHICAL
# Quiescence:         QUIESCED
# Rabia term:         7
# Desired core size:  5
# Core members:       5
# Communities:        1
# Partitions:         2
```

JSON output returns the full snapshot shape exposed by `GET /api/v1/cluster/generation`.

### `aether cluster await-quiesced`

Block until the queried node observes the requested cluster generation epoch AND the snapshot reports cluster-wide quiescence. Use this in test harnesses or operator scripts that depend on a deterministic settled state before proceeding.

```bash
aether cluster await-quiesced --epoch <I:T:C> [--timeout 30s]
```

| Option | Description |
|--------|-------------|
| `--epoch` | Required, epoch in `incarnation:term:counter` form (e.g. `1:7:142`); the cluster incarnation leads (#1529). |
| `--timeout` | Optional, default `30s`, capped at `120s`. |
| `--format` | Output format: `table` (default) — concise one-liner; `json` — raw response body. |

Exit codes: `0` on success, non-zero on timeout (HTTP 408) or other failure.

Example:
```bash
aether cluster await-quiesced --epoch 1:7:142 --timeout 60s
# Output: Quiesced at 1:7:142 (response: {"epoch":"1:7:142","quiescence":"QUIESCED","waitedMs":1234})
```

See [`cluster-generation-spec.md`](../specs/cluster-generation-spec.md) §14.

### `aether cluster upgrade`

Roll the cluster to a new version by replacement (#1543). The command rewrites `[cluster] version` in the committed TOML (the version replacements and scale-ups boot) and stores the same version beside it; the leader then starts a rolling-upgrade run that replaces every node not on the target version, one at a time: cores first, the current leader last among them, then workers. Each node is replaced under a new NodeId through the node-replacement machinery; no node is restarted under its own id. Never two replacements at once. A re-issued command is idempotent: it attaches to a live run towards the same version (with `--wait` it follows that run), and does not resume a paused one. Workers are replaced serially (one live replacement cluster-wide); parallel community batches come in a later release.

```bash
aether cluster upgrade --version <version> [--wait] [--wait-timeout-minutes <N>]
```

`<version>` is SemVer `MAJOR.MINOR.PATCH` with an optional pre-release (`1.0.0`, `1.0.0-rc5`); anything else, build metadata included, is refused (HTTP 400 from the route) before any read or write. The upgrade is refused (HTTP 409) when a runtime profile used by a source role pins `image` (container) or `jar_url` (JVM) literally: the pin would win over the version, so nothing would change. A docker source is refused the same way (`UpgradeDockerImageUnversioned`) when any of its roles has no runtime profile image carrying `{version}`: a docker replacement boots the image its profile pins at the committed version, so without one the nodes would be replaced by the same image. Write the pin with `{version}` (`image = "registry/aether-node:{version}"`) and it follows the upgrade; the placeholder has to be in the config the cluster was bootstrapped with, since `aether cluster apply` does not currently change runtime-profile content. A version change inside a file given to `aether cluster apply` is likewise refused, with a pointer back to this command — `cluster upgrade` is the only way to change the version.

`GET /api/v1/nodes/lifecycle` shows the `version` each node advertises.

| Option | Description |
|--------|-------------|
| `--version` | Target version in X.Y.Z format |
| `--wait` | Block until the run ends. Exit code `0` completed (with a warning on stderr when the run did not see every node upgraded), `1` aborted or paused (the reason is printed), `7` timed out (the run continues on the cluster) |
| `--wait-timeout-minutes` | Timeout for `--wait`, in minutes (default 180) |
| `-o json` | Output raw JSON (`-o=<format>`; `--json` never existed — corrected 2026-08-09) |

Example:
```bash
# Upgrade cluster to 0.26.0
aether cluster upgrade --version 0.26.0

# Output:
# Upgrade initiated.
# Version: 1.0.0-rc1 -> 0.26.0
```

If the cluster is already at the target version:
```
Already at version 0.26.0. No upgrade needed.
```

See the [Rolling Upgrade guide](../guides/rolling-upgrade.md) for the procedure and failure handling.

### `aether cluster upgrade-status`

Show the rolling-upgrade run started by `aether cluster upgrade` (`GET /api/v1/upgrade/status`).

```bash
aether cluster upgrade-status
```

Reports the target version, the run state (`RUNNING`, `PAUSED`, `COMPLETED`, `ABORTED`), the pending stop request (`NONE`, `PAUSE`, `ABORT`), the number of nodes done out of the total, the node being replaced now, the replacement order, and the reason a run is paused or ended. A `COMPLETED` run with a non-empty reason did not see every node upgraded: the reason names them, and the command prints a warning on stderr. When there never was a run, `present` is false and the other fields are empty.

### `aether cluster upgrade-pause`

Ask the run to pause (`POST /api/v1/upgrade/pause`). OPERATOR.

```bash
aether cluster upgrade-pause
```

A pause is a request: it takes effect when the replacement in flight reaches a terminal state (immediately when none is in flight), never mid-replacement. Refused (HTTP 409) when the run is not `RUNNING`.

### `aether cluster upgrade-resume`

Continue a `PAUSED` run (`POST /api/v1/upgrade/resume`). OPERATOR.

```bash
aether cluster upgrade-resume
```

A node whose replacement was rolled back is tried again. A replacement that stopped with both nodes kept (`FAILED_KEPT_BOTH`) pauses the run again until it is settled with `POST /api/v1/nodes/replacements/settle/{id}`. Refused (HTTP 409) when the run is not `PAUSED`.

### `aether cluster upgrade-abort`

End the run (`POST /api/v1/upgrade/abort`). OPERATOR.

```bash
aether cluster upgrade-abort
```

Like a pause it is a request that waits for the replacement in flight to reach a terminal state. Nodes already replaced stay replaced; the others stay as they are. Not resumable: a new `aether cluster upgrade --version ...` starts a new run. Refused (HTTP 409) when the run has already ended.

### `aether cluster bootstrap`

Bootstrap a new cluster from a configuration file. For the full bootstrap-config TOML schema, a
minimal validated Hetzner example, and the tribal-knowledge traps (security mode, jar_url pinning,
database section naming), see the [Bootstrap Config Reference](bootstrap-config.md).

```bash
aether cluster bootstrap <config-file> [--cluster <name>] [--yes] [--resume] [--full-check] \
                                       [--wait [--timeout <seconds>]] [--keep-on-failure] \
                                       [--ssh-public-key <path>]
```

| Option | Description |
|--------|-------------|
| `--cluster <name>` | Override `[cluster].name` from the TOML (precedence: CLI > TOML > default) |
| `--yes` | Skip confirmation prompt |
| `--resume` | Resume a failed bootstrap from last completed phase |
| `--full-check` | Run full network pre-flight checks (SSH, Docker, floating IP) |
| `--wait` | Wait for cluster to become healthy (`state == CONVERGED`) after bootstrap |
| `--timeout <seconds>` | Timeout when using `--wait` (default: `300`) |
| `--keep-on-failure` | On failure, skip auto-cleanup so VMs/SSH keys remain for SSH-based diagnosis |
| `--ssh-public-key <path>` | Operator SSH public key for cloud-init injection. Resolution priority: CLI > `[infrastructure.ssh] public_key_files` TOML > `${AETHER_SSH_KEY}.pub` sibling. Cloud sources fail fast if no key resolves |

Seven-phase flow: Validate → Upload SSH Keys → Provision → Collect Addresses → Deploy Runtime → Cluster Formation → Post-Bootstrap. State persisted to `~/.aether/clusters/<name>/bootstrap-state.json` after each phase.

**Existing cluster name.** A fresh bootstrap (without `--resume`) refuses, before minting a secret or writing any state, when the registry (`~/.aether/clusters.toml`) already holds the name, a local `bootstrap-state.json` exists for it, or a cloud source's provider lists an instance labelled `aether-cluster=<name>`; a check that cannot be made refuses too. The error names the check that matched; use `--resume` to continue an interrupted bootstrap, or `aether cluster destroy --cluster <name>` first to re-create it. There is no override flag. What the check does not cover is listed in [known limitations](known-limitations.md#re-running-bootstrap-with-a-live-clusters-name).

**Runtime modes** (`[runtime.default] type = "container" | "jvm"`):
- **container** — VMs install Docker, pull `ghcr.io/.../aether-node:<tag>` (from `[runtime.default] image`), run with the composed `aether.toml` bind-mounted over `/app/aether.toml`. Started with `--restart no` on purpose: a node that exits is replaced under a fresh NodeId, never restarted in place (see [Deployment & Recovery](../operators/deployment-recovery.md)).
- **jvm** — VMs install Eclipse Temurin 25 from Adoptium, download `aether-node.jar` from `[runtime.default] jar_url` (or auto-derived `https://github.com/pragmaticalabs/pragmatica/releases/download/v<version>{-candidate?}/aether-node.jar` — pin `jar_url` explicitly whenever that derivation doesn't match a published release tag, see [Bootstrap Config Reference](bootstrap-config.md#b-jar_url-pinning)), run via `nohup java -jar … & disown`. No process supervision (consider auto-heal for crash recovery). A release-URL JAR is checked against that release's `SHA256SUMS`; for another URL set `jar_sha256`, otherwise the JAR is installed unverified ([JAR verification](bootstrap-config.md#jar-verification)).

After provisioning, the deploy phase SSHes each cloud node (via `cloud-init status --wait` preflight) and restarts the runtime with the finalized 3-part PEERS list (`nodeId:host:port`). On default (`--keep-on-failure` not set), all tracked resources (VMs, SSH keys, firewall rules, containers, Docker networks) are cleaned up automatically on failure. Floating IPs are not tracked, so this cleanup neither detaches nor releases them.

**Post-bootstrap registration (#584).** A successful bootstrap registers the cluster in
`~/.aether/clusters.toml` with the management endpoint it actually serves (`<scheme>://<ip>:<management
port>`) and **makes it the active context**, printing `Active cluster context: <name>`. Every command
that follows without an explicit `--connect`/`--config`/`AETHER_ENDPOINT` (`cluster scale`, `deploy`, `status`, …)
targets the cluster just bootstrapped — see *Endpoint precedence* under Options; switch back with
`aether cluster use <name>` or pass `--connect` for a local node. `cluster destroy` and `cluster rotate-key` without
`--cluster` work on the active context and are refused while `AETHER_ENDPOINT` is set or `--connect` or `--config` is
given.

### `aether cluster destroy`

Destroy the active cluster: drain and shut down all nodes, terminate its cloud resources (VMs, SSH keys), and remove the local registry entry. Symmetric counterpart to `aether cluster bootstrap`. Without `--cluster`, the command is refused while `AETHER_ENDPOINT` is set or `-c`/`--connect` or `--config` is given. With `--cluster`, a `--config` whose address is not that cluster's registered one is refused; see *One target* under Options.

```bash
aether cluster destroy --cluster=my-cluster --yes
```

| Flag | Description |
|------|-------------|
| `--cluster <name>` | Destroy the named cluster instead of the active-context one (CLI > active-context) |
| `--yes` | Skip the interactive confirmation prompt |
| `--keep-resources` | Skip cloud resource termination — remove the registry entry only |
| `-q`, `--no-color`, `-o <format>`, `--field <field>` | Standard output controls |

> **No bootstrap ledger (#4531).** What a cluster rented at its provider is recorded in the ledger of the machine that
> bootstrapped it. Where there is none (a local or hand-registered cluster, or another machine), or it records nothing and names no Hetzner source, `destroy` looks for and
> deletes nothing at the provider, says so, **keeps** the registry entry and exits `4` (`ExitCode.CLEANUP_FAILED`). Its
> servers, if it rented any, carry the label `aether-cluster=<name>`: find them in the provider console.
> A cluster that answers is drained and shut down before this refusal; one that does not is
> refused earlier with exit code `1`. To remove the entry, run `destroy` with `--keep-resources`, adding
> `--force-undrained` when the cluster does not answer. With `--force-undrained` and without `--keep-resources`, against
> a cluster that does not confirm its name and has no ledger, nothing is deleted, the entry is kept and the exit code
> is `1`.

Destroy takes every slice below its `minAvailable` floor by definition (it drains and shuts down every node without undeploying), so it sends `force=true` on every drain and shutdown request. The operator-drain slice floor (`aether nodes drain`, #1720) therefore never refuses it, and each node's breach is reported as a `slice-floor-breached-by-force` operator warning.

The management API refuses a drain or a shutdown of the current leader or of the node handling the request (409; there is no way to stop a leader through it), so `destroy` cannot drain the leader. It reports that node as held (`leader held (<id>)` in the outcome line), sends it no shutdown, and does not treat the refusal as a failure: the teardown goes ahead and the leader's instance is deleted with the rest by the cloud cleanup, as for a node held for quorum. Any other refusal still stops the destroy unless `--force-undrained` is given.

> **Cleanup failure is loud (#521).** If cloud resource termination fails, `destroy` exits
> non-zero (`ExitCode.CLEANUP_FAILED`) and deliberately **keeps** the registry entry — the
> summary prints `Registry entry: KEPT` with the retry command — so the cluster stays
> addressable while its VMs may still be billing. Just re-run the command. From a repo
> checkout, `tools/cloud-reaper.sh --cluster <name>` (dry-run; add `--destroy` to delete)
> is the label-driven safety net that finds resources no local state knows about. It selects only what
> is labelled for that cluster and counts the unlabelled Aether resources it left alone;
> `--include-unlabelled` lists and selects those too, and they may belong to another cluster. It covers
> Hetzner only: on other providers, remove leftovers by hand.
>
> **The exit code is a retry signal (#587).** Non-zero means the registry entry was **kept** and a
> re-run has work to do — and if the VMs were already deleted when it failed (the registry save
> after cleanup), that re-run needs `--force-undrained --keep-resources`, because enumeration finds no nodes and the ledger is already gone. A
> drain or shutdown that fails (a refusal for the disruption budget or for the leader is not one, see
> above and below) stops `destroy` before any cloud deletion: nothing is deleted, the entry is kept and the
> exit is non-zero. With `--force-undrained` it goes on; it then exits `0` if cloud cleanup completes, and
> names the nodes on stderr (`--force-undrained: proceeded over failed operations. NOT DRAINED / NOT SHUT
> DOWN: …`).
> The drain phase prints each node's start and outcome as it happens.

Draining a whole cluster necessarily hits the disruption budget below the quorum floor, and `destroy` does not override it. It reports such a node as held for quorum, sends it no shutdown, and lets the cloud cleanup delete its instance. The refusal is recognised by its problem `type`, `urn:pragmatica:problem:refusal.budget-not-held`, never by the wording of `detail` (#1032). A CLI of this version against a node that sends no `type` for this refusal reports it as a failed drain.

**Losing the management endpoint (#1876).** `destroy` sends the node endpoint lookup, every drain, departure poll and shutdown through one management endpoint. When a request there gets no HTTP answer (connection refused, timeout, reset), it moves to the next node address recorded at bootstrap, prints which one it now uses, and stays there. `destroy` uses an address, the recorded endpoint included, only after the node there has answered with the cluster's own name. An address that does not answer, or answers with no name or another, is skipped; when none is left, `destroy` refuses before any drain or cloud deletion and lists what each address answered. A cluster whose committed configuration is missing or carries another name is therefore not drained: repair it, or accept an undrained teardown with `--force-undrained`. An HTTP answer to a request, including an error, is never retried on another node. A drain or shutdown that may already have been accepted before the failure, and is then refused, is judged by the node's lifecycle state. A draining node is waited for as drained; a node already gone is reported `departed`, not `drained`, and needs no shutdown; a shutdown of a node still draining is reported unconfirmed, as a failure, because an earlier drain leaves the same state. With no recorded addresses there is no other endpoint; the node serving the requests is then drained last, and `destroy` warns when it cannot tell which one that is. **Recovery** when no recorded address answers: the failed operations are listed, nothing is deleted and the registry entry is kept; re-run once the cluster answers, or accept an undrained teardown with `--force-undrained`.

**What `--force-undrained` deletes.** If the cluster cannot confirm its name and list its nodes, `destroy` drains and shuts down nothing, says so, and goes on to cloud cleanup. That deletes the VMs the bootstrap ledger records and, on Hetzner, every other VM labelled `aether-cluster=<name>`: workers and healed nodes are never in the ledger. Before deleting by label, `destroy` lists each VM by name and address and marks the ones not in the cleanup ledger. **Limit: two clusters with the same name in one cloud account cannot be told apart by the label, so destroying one deletes the labelled VMs of both.** In that case, with no ledger under that name, this machine has no record of the cluster's servers and the provider is not asked: `destroy` says nothing was deleted, keeps the registry entry and exits non-zero. If the cluster was renamed, rename its `[clusters.<name>]` section in `~/.aether/clusters.toml` back to the old name (ledgers are kept by name in `~/.aether/clusters/`) and re-run. Check the provider console for its servers before `--keep-resources`: only if they are already gone, remove the entry with `--force-undrained --keep-resources`.

**Limit: the address in use is not re-checked.** The name is checked before an address is first used, not before each request, so a node reassigned during a destroy can get a command if it accepts the API key. The name check itself sends the API key.

### `aether cluster apply`

Apply cluster configuration changes with desired-state reconciliation.

**In rc5, `apply` is scale-only: it changes a role's worker/core count and nothing else. Rollout of other changes (adding, modifying or removing sources or roles) is not available in this release; it moves server-side later.**

A change of a source role's runtime profile name is refused (#1543): rolling it meant stopping a node and starting another in its place under the same id, and a node id never returns. Nodes move onto new software by replacement under a fresh id (`aether cluster upgrade --version X.Y.Z --wait`, or `POST /api/v1/nodes/replace/{id}` for one node). There is no supported way today to change a source role's runtime profile on a running cluster.

```bash
aether cluster apply <config-file> [--cluster <name>] [--dry-run]
```

| Option | Description |
|--------|-------------|
| `--cluster <name>` | Target the named cluster instead of the active-context one, and rewrite the file's `[cluster].name` to `<name>` before applying — the same rewrite as `aether cluster bootstrap --cluster`, so a cluster bootstrapped under an override accepts its own TOML (`cluster.name` is immutable) |
| `--dry-run` | Ask the server what applying the file would do (`POST /api/v1/cluster/config-preview`); nothing is stored |

The command prints what the server reports it did: the stored version, that there was nothing to change, or
(with `--dry-run`) the planned changes and the version a real apply would store. An answer that does not say
exits 1. A server without the preview route answers `--dry-run` with an error and stores nothing; a plain apply
is carried out by such a server and the command then exits 1. With no configuration stored yet, the apply and its
dry run go out as version 0.

**`apply` actuates scale changes only.** It diffs the config
file against what's stored and classifies every change: a role's worker/core count going up or
down is applied immediately as a fenced desired-count write, for which the worker reconciler then
provisions or drains nodes. Any other kind of change in the same file — adding/removing a source
or role, changing a source's type, or an immutable field like the cluster name — is rejected
before anything is actuated, either as a typed `UnsupportedApplyAction` error naming the
unsupported action, or (for an immutable field) a validation error naming the field. A plan mixing
a valid scale with an unsupported action is rejected in full; the scale is not applied on its own.
Recovery: split the file so scale changes go through plain `apply` and everything else is handled
separately, or wait for the change to be supported.

**Non-scale changes — sources, roles, runtime, source fields, cluster-level fields — are not
applicable through `apply`.** `apply` performs scale-only plans via the leader (a fenced
desired-count write that the leader's reconciler actuates); a rollout of the other changes needs a
new cluster. There is no client-side rollout and there are no `--resume`/`--rollback` flags (#3925,
#686): a second actuation authority over the same fleet next to the leader's reconciler is not
wanted, and a server-side rollout is a separate design.

### `aether cluster rotate-key`

Rotate the cluster API key with zero-downtime grace period.

```bash
aether cluster rotate-key [--grace-period <duration>] [--role <role>] [--key-id <keyId>]
```

| Option | Description |
|--------|-------------|
| `--grace-period` | Grace period for old key (default: `5m`). Accepts `s`, `m`, `h` suffixes |
| `--role` | Authorization role for the new key: `ADMIN`, `OPERATOR`, or `VIEWER` (default: `VIEWER`) |
| `--key-id` | Key ID to retire. Required when the cluster has more than one `ACTIVE` key |

Generates new key, pushes to cluster, marks old key REVOKED with grace period, updates local `~/.aether/clusters/<name>/api-key`,
where `<name>` is the `--cluster` argument, else the active context. Without `--cluster`, the command is refused before
anything is sent while `AETHER_ENDPOINT` is set or `-c`/`--connect` or `--config` is given; with `--cluster`,
`-c`/`--connect` is refused, and so is a `--config` whose address is not that cluster's. See *One target* under
Options.

The key to retire is chosen by reading each record's own `status` in `GET /api/v1/cluster/keys`, so
listing order never decides which credential is revoked. With exactly one `ACTIVE` key the command
retires it and names it in the output. With several, it refuses and lists the candidates — re-run
with `--key-id` naming the one to retire. A key listing that cannot be read fails the rotation
rather than resolving to some key.

### `aether cluster rotate-gossip-key`

Rotate the SWIM gossip encryption key in place (#683). ADMIN only.

```bash
aether cluster rotate-gossip-key
```

The leader generates 32 bytes of fresh key material and publishes it through consensus
(`POST /api/v1/cluster/gossip-key/rotate`); every running node switches to the new key and keeps
accepting the previous one for the overlap. Use it after a suspected gossip-key leak. It does not answer a
`cluster_secret` leak (#2474). The output carries key ids only, never key material.

**Before you run this, know the limits — SECURITY.md has the detail.** The **first** rotation has no
overlap, because there is no prior record whose key could be carried; it replaces the boot key
outright. A node booting afterwards holds only the derived key, so its gossip is rejected in both
directions until the consensus replay of the rotation record hands it the cluster key; it dials the
cores it was configured with itself, so this normally takes seconds (measured about a second on an in-JVM cluster,
#1200). And rotation protects only against a leaked **gossip key**: admission is
`cluster_secret`-derived mutual TLS, so a holder of `cluster_secret` still joins and replays the
record (#2474). Existing running nodes keep working.

**A node that does not catch up after a rotation — check the SEED nodes, not the new node.** The
seeds raise the operator event `gossip-key-unknown-from-peer` (subject: the sender's address) and log
`Failed to decrypt gossip from <address>`; `gossip-key-peer-decrypted` closes it when that sender's
gossip decrypts. A warning that never closes means the sender did not catch up: check that its peer
list names reachable cores. A **restarted
existing member** is the exception — it refuses to boot with a `FATAL` line naming gossip-key
divergence, because its peers still probe it and it can see the mismatched key id.

### `aether cluster revoke-key`

Revoke an API key by ID.

```bash
aether cluster revoke-key <keyId> [--immediate]
```

| Option | Description |
|--------|-------------|
| `--immediate` | Skip grace period, revoke immediately |

The grace period never reaches past the expiry of the key. A repeated revocation takes the earlier of the end in the record it reads and the
requested end. A revocation decided on a copy that is behind can replace a newer record.

### `aether cluster list-keys`

List cluster API keys and optionally show audit trail.

```bash
aether cluster list-keys [--audit]
```

| Option | Description |
|--------|-------------|
| `--audit` | Show the key operation history (create, rotate, revoke, expire): the newest 1000 entries per key, older ones are removed by the leader's key sweep (#3528) |

---

## Backup

The KV backup (#1532) is written by the leader to a git repository under `[backup] path`
(`<path>/kv-backup`, branch `kv-backup`) whenever cluster-state keys change, and pushed as a
fast-forward to `[backup] remote` when one is configured. It is enabled only with `[backup] enabled = true`
and a path.

### `aether backup declare-genesis`

Make this cluster's state the KV backup head, superseding a backup of another lineage. ADMIN only.

```bash
aether backup declare-genesis
```

A freshly started cluster mints its own lineage and will not overwrite a backup that belongs to another
cluster history: its backup is **gated**, and the node logs `BACKUP_GATED` naming this command. Run it
only when this cluster's state — not the backup's — is the one to keep; the superseded head stays in the
git history. It is refused when the backup head already belongs to this cluster's lineage, and when that
head is **newer** than the cluster — restore it instead (`POST /api/v1/backup/declare-genesis`, see the
Management API reference for the refusals).

---

## DHT

### `aether dht replication-map [--limit N] [--prefix P]`

Show the active DHT replication map — which keys live on which nodes under
the current replication factor. Operator-facing inspection. Wraps
`GET /api/v1/dht/replication-map`.

Options:
- `-l`, `--limit N` — max entries to return (default 100, capped at 10000).
- `-p`, `--prefix P` — only include keys whose UTF-8 prefix matches.

```bash
aether dht replication-map
aether dht replication-map --limit 50 --prefix user:
aether dht replication-map --format json
```

Each entry's `nodes[0]` is the primary; subsequent entries are replicas
walking the consistent-hash ring clockwise. The endpoint reports one node's
storage view — for cluster-wide audits invoke the same command against every
node and union the results.

---

## Durable Entities

### `aether entity checkpoints`

Show this node's durable-entity checkpoint progress (#345 I3).

Reads `GET /api/v1/entity/checkpoints`, which is LOCAL — each node checkpoints only the partitions it folds,
so this reports the node you queried. Point `--node` / the management endpoint at a specific node to see
that node's view.

```bash
aether entity checkpoints
```

A checkpoint is the only thing that bounds an entity log: until a partition is checkpointed, the retention
floor reclaims nothing for it. **`writes` climbing is the signal that the driver is alive** — writes and
reads keep succeeding even when checkpointing has stopped, so a flat `writes` under load is the fault to
act on. `failures` and `checkpointedThrough` say which partitions are stuck; a partition this node has
never folded is absent rather than reported as offset 0. `checkpointLag` (#1302) is, per folded partition,
the log head minus the COMMITTED checkpoint in consensus KV, for partitions this node OWNS — how far a
recovery would replay; its node-wide
maximum drives the `entity.checkpoint.lag.max` threshold alert (default WARNING 5,000 / CRITICAL 10,000).

Output is the endpoint's JSON, pretty-printed:

```json
{
  "keyspaces": [
    {"keyspace": "orders", "partitionCount": 8, "writes": 214, "failures": 0,
     "checkpointedThrough": {"0": 1841, "3": 990, "5": 1502},
     "checkpointLag": {"0": 59, "3": 12, "5": 0}}
  ]
}
```

### `aether entity keyspaces`

Show durable-entity keyspaces with their hosting node sets (#634-3).

Reads [`GET /api/v1/entity/keyspaces`](management-api.md#entity-keyspaces-hosting-view). Assembled from
replicated KV, so any caught-up node answers identically — no need to sweep ports (unlike
`checkpoints` above, which is per-node).

```bash
aether entity keyspaces
```

Fields: `keyspace` — the entity keyspace (stream `entity:<keyspace>`); `hosts` — the nodes with a
committed registration — an UPPER BOUND on the candidate set the leader mints entity-arc owners over
(the 02w hosting-set fix): the leader intersects this set with live members before placing, so a
departed-but-not-yet-pruned node appears here without being a candidate; owners are always drawn
from this set and no others; `partitionCount` —
declared partition count, the max across hosts during a rolling redeploy; `partitionCountsDisagree` —
`true` while hosts declare different counts (rolling-redeploy window; arcs span the max until configs
re-converge — persistent disagreement outside a deploy window means a stale slice version on some
node). Full schema in the Management API section linked above.

## Storage

Inspect and snapshot the node's Hierarchical Storage Engine instances (#207) — the
content-addressed block stores backing content, artifact, and stream storage.
Wraps the [`/api/v1/storage`](management-api.md#storage-hierarchical-storage-engine)
Management-API surface.

### `aether storage list [--node <id>]`

List storage instances with their tier utilisation and readiness. By default
returns the **cluster-wide** rollup (per-instance totals + a per-node breakdown,
via the leader, `GET /api/v1/cluster/storage`). With `--node <id>` it returns a single
node's local view (`GET /api/v1/storage`).

Options:
- `--node <id>` — target a specific node's local storage view instead of the cluster rollup.

```bash
aether storage list
aether storage list --node node-1
aether storage list --format json
```

### `aether storage status <name> [--node <id>]`

Show one named instance's tier topology, snapshot marker, and readiness. By default
returns the cluster-wide per-node breakdown (`GET /api/v1/cluster/storage/{name}`);
with `--node <id>` it returns that node's local detail (`GET /api/v1/storage/{name}`).

Options:
- `--node <id>` — target a specific node's local view instead of the cluster rollup.

The per-node view (`--node`) also carries the instance's `maintenance` block: whether demotion, promotion and GC are
running on that node, and their counters (`promotion.failed` rising with `blocksPromoted` flat is the signal behind the
`storage-promotion-stalled` event). The cluster rollup does not include it.

```bash
aether storage status content
aether storage status content --node node-1
```

### `aether storage snapshot <name>`

Force an immediate metadata snapshot of the named instance
(`POST /api/v1/storage/snapshot/{name}`). Prints the epoch and timestamp of the
snapshot just taken. Routed to the `STORAGE` task-group owner.

```bash
aether storage snapshot content
```

### `aether storage retention`

Show the per-partition tri-floor retention view (#634-3/4):
[`GET /api/v1/storage/retention`](management-api.md#get-apiv1storageretention). LOCAL — WAL, ring, and
segment offsets describe the node you query; the `checkpointFloor` comes from replicated KV, so it
agrees everywhere.

```bash
aether storage retention
aether storage retention --format json
```

Per `(stream, partition)` row (offsets are `-1` when the source/floor is absent): `wal` — the live
WAL counters (`sizeBytes`, replayable window `(truncatedUpto, lastOffset]`, fsync count/latency),
`null` when the partition has no WAL; `ringTail` — earliest offset still in the in-memory ring;
`sealedThrough` / `earliestSegment` — the durable sealed bound and the earliest retained sealed
segment; `reclaimedThrough` — the highest offset retention reclaimed (`-1` when none); `checkpointFloor` — the entity checkpoint; `coveredFrom` — earliest offset reachable from
any local source; `violated` / `violation` — the tri-floor invariant verdict. `walTotalBytes` at the
root is this node's total live WAL footprint; `walRecoveryHeadsLost` counts WAL recoveries refused because a WAL file
started above the durable sealed watermark, which already counts what retention reclaimed (any
non-zero value is lost records — the ERROR log names the range);
`walReclamationHeldBackTicks` counts consecutive truncation ticks in which the on-disk sealed watermark
sat below the live one without advancing (non-zero and climbing means the streams metadata snapshot
cannot be written or read, and WAL reclamation is halted until it can). Full schema and the precise invariant in the
Management API section linked above.

**A `violated: true` row means this node cannot rebuild that partition from its checkpoint** — the
records in `[checkpointFloor + 1, coveredFrom - 1]` are on no local source, so a fold here would
refuse. Recovery: restore the missing range from a replica that still holds it (re-replication via
partition backfill); if no replica holds it, accept the documented loss and re-baseline the
checkpoint — see the [operator recovery action](management-api.md#get-apiv1storageretention). The flag
clears on the next read after local sources again cover `checkpoint + 1`. A periodic watch re-checks
every 5 minutes and raises the `retention-invariant` alert (severity `CRITICAL`) once per
newly-violated partition — see `aether alerts active`.

---

## Exit Codes

| Code | Meaning |
|------|---------|
| 0 | Success |
| 1 | Error, an unreachable node included |
| 2 | Usage: the command line was refused, by the parser or by the command's own validation |
| 3 | Not found |
| 4 | Cleanup failed or was not done |
| 5 | Conflict |
| 6 | Gone |
| 7 | Timeout |
| 8 | Cancelled: a confirmation was not given |

One table for every command (#3942); no command returns another number.

## App HTTP Security Configuration

The app HTTP server supports three security modes configured in `aether.toml`:

### Security Modes

| Mode | Value | Description |
|------|-------|-------------|
| None | `security_mode = "none"` | No authentication — dev/eval only, see [Bootstrap Config Reference](bootstrap-config.md#a-security_mode--none--why-deveval-bootstrap-needs-it) |
| API Key | `security_mode = "api-key"` | Reuses management API keys via `X-API-Key` header (**default** when `security_mode` is omitted — issue #290, "secure by default"; if no key is provisioned, a fresh cluster auto-generates one ADMIN key on first leadership and prints it once, see [SECURITY.md](../../../SECURITY.md#default-security-posture-management-api)) |
| JWT | `security_mode = "jwt"` | Bearer token auth with JWKS validation (RS256/ES256) |

### Example Configurations

**Default (API key, auto-provisioned):**
```toml
[app-http]
enabled = true
port = 8070
# security_mode omitted -> defaults to "api-key"; capture the auto-generated
# ADMIN key from the leader's log on first boot, or pre-provision one — see
# the Bootstrap Config Reference link above.
```

**API key security:**
```toml
[app-http]
enabled = true
security_mode = "api-key"

[app-http.api-keys.my-key]
name = "my-service"
roles = ["service"]
authorization_role = "OPERATOR"
```

**JWT security:**
```toml
[app-http]
enabled = true
security_mode = "jwt"
jwks_url = "https://auth.example.com/.well-known/jwks.json"
issuer = "https://auth.example.com/"
audience = "my-api"
```

### Request Size and Multipart

```toml
[app-http]
max_request_size = "5MB"    # Default: 10MB. Accepts KB, MB, GB.
```

Multipart file uploads are supported and subject to the same size limit.

### API Version Detection (#198 §7)

A slice whose `routes.toml` declares API versions (`[api] prefix` + `[vN.routes]`) is exposed in one
of two detection modes, chosen at the cluster level — the same compiled slice serves either, no
recompile:

```toml
[app-http]
api_versioning_detection = "path"     # Default. Version travels in the URL: {prefix}/v{N}/{path}
# api_versioning_detection = "header"  # Version travels in a request header; routes mount at {prefix}/{path}
api_version_header = "API-Version"     # Header name read in header mode (default shown)
```

- **`path`** (default): `GET {prefix}/v1/{id}` / `GET {prefix}/v2/{id}` — byte-for-byte the prior behavior.
- **`header`**: all versions share `GET {prefix}/{id}`; the requested version comes from the
  `api_version_header` request header. Selection (§7): header naming a known version → that version;
  unknown/non-numeric → `404`; absent with `requireVersionHeader = true` (a per-slice `routes.toml`
  flag) → `400` naming the header; absent with a `defaultIfMissing` version → that version; absent
  with no default → highest declared version (latest-wins).

Per-slice override of the detection mode is a planned follow-up; the setting is cluster-level today.
Unversioned slices are unaffected by the mode.

See [Management API - App HTTP Security](management-api.md#app-http-security) for full details.

---

## See Also

- [Getting Started](../slice-developers/getting-started.md) - First steps with Aether
- [Forge Guide](../slice-developers/forge-guide.md) - Detailed Forge documentation
- [Scaling Guide](../operators/scaling.md) - Scaling configuration
