<!-- SPDX-License-Identifier: Apache-2.0 -->
<!-- Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko -->
<!-- Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms. -->

# Bootstrap Config Reference

The bootstrap-config TOML is the input file for `aether cluster bootstrap` and `aether cluster apply`
(see [CLI Reference](cli.md#aether-cluster-bootstrap)). It describes a *cluster you don't have yet*:
where to provision nodes, how many, and what runtime to install. This is a **different schema** from a
running node's own `aether.toml` (documented in [Configuration Reference](configuration.md)) — the CLI
reads the bootstrap-config once per phase and, among other things, generates the `[cloud]` /
`[cloud.credentials]` / `[cloud.discovery]` sections of each provisioned node's `aether.toml` from it.
You never hand-write `[cloud.*]` when using `aether cluster bootstrap`; see
["Bootstrap-config vs. composed node config"](#bootstrap-config-vs-composed-node-config) below.

> **`name` must not belong to a live cluster.** A fresh `aether cluster bootstrap` (without `--resume`) refuses when the registry holds the name, a local bootstrap state exists for it, or a `cloud` source's provider lists an instance labelled `aether-cluster=<name>`, and it names the check that matched. SSH and Docker hosts are not listed, and a later `destroy` of a name removes every machine labelled `aether-cluster=<name>` on a Hetzner source. Use `--resume` to continue, or `destroy` first. See [known limitations](known-limitations.md#re-running-bootstrap-with-a-live-clusters-name).

Every field below is verified against the parser
(`aether-config/src/main/java/org/pragmatica/aether/config/cluster/ClusterBootstrapConfigParser.java`);
see the accompanying report for file:line citations. TOML only — this project does not use YAML.

## Minimal working example (Hetzner, JVM runtime)

Derived from the validated integration fixture
`aether/tests/integration/env/cloud-hetzner-jvm.toml` by dropping the database blocks. 5 nodes is the
project's supported minimum for a CORE quorum — don't shrink this further.

```toml
config_version = "1.0.0"

[cluster]
name    = "my-cluster"
version = "1.0.0"

[cluster.core]
min            = 3
max            = 9

[source.hetzner-eu]
type        = "cloud"
provider    = "hetzner"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
zones       = ["fsn1", "nbg1", "hel1"]
region      = "fsn1"
credentials = "${env:HCLOUD_TOKEN}"
load_balancer = "none"

[source.hetzner-eu.core]
count         = 5
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
instance_type = "cpx32"
image         = "ubuntu-22.04"

[operations.tls]
auto_generate = false

[operations.ports]
cluster    = 6000
management = 8080
app_http   = 8070
swim       = 6100

[operations.auto_heal]
enabled          = true
# No other key is accepted here (#675): auto-heal settings live in the NODE config, under
# node_config — [timeouts.scaling] auto_heal_startup_cooldown / auto_heal_provisioning_timeout /
# auto_heal_swim_hints_ttl. (The fleet cap is the cluster-level [cluster] max_nodes.)

# --- Cost guardrail (#298): refuse provisioning past 12 nodes for this cluster.
# Opt-in — omit it and provisioning stays unbounded, as it always has. See "Fleet cap" below.
# It is the cluster-level `max_nodes = 12` key in the [cluster] table at the top of this file.

# --- Trap (a): without this, JVM nodes default to API_KEY security mode and the
# bootstrap's own cluster-config write is rejected with 401 Unauthorized. See "Traps" below.
[source.hetzner-eu.node_config.app-http]
enabled       = true
security_mode = "NONE"

# --- Trap (b): jar_url is auto-derived as the release tag v<cluster.version>; pin it explicitly
# only to fetch a different jar (a mirror, a candidate under another version). See "Traps" below.
[runtime.default]
type    = "jvm"
jar_url = "https://github.com/pragmaticalabs/pragmatica/releases/download/v1.0.0-rc3-candidate/aether-node.jar"  # a candidate jar
```

This is a **dev/eval** config (`security_mode = "NONE"`) — see Trap (a) for what changes in production.

## Schema reference

### `[cluster]` — required

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `name` | string | — | **yes** | Cluster identity. Overridable by `aether cluster bootstrap --cluster <name>` (CLI > TOML). |
| `version` | string | — | **yes** | Target Aether version for provisioned nodes. Drives the auto-derived `jar_url` / image tag — see Trap (b). |
| `max_nodes` | int (>= 1) | unbounded | no | The fleet-wide node cap (#298), a first-class cluster field. Rendered into every provisioned node's `[cluster] max_nodes`, where it reaches `NodeLifecycleManager.provisionNode`. `0` or a negative value is refused at load. Replaces the former `[source.<name>.node_config.cluster] max_nodes`, which is now refused (PF-38). See "Fleet cap" below. |

Top-level `config_version` (outside any table) is also required and must equal exactly `"1.0.0"` for
this build; absent, older, or newer values are rejected before any other field is parsed.

### `[cluster.core]` — optional

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `min` | int | none | no | Lower bound checked against the *derived* CORE count (sum of every `[source.<name>.core]` `count`/`hosts` across all sources). No bound is enforced if omitted. |
| `max` | int | none | no | Upper bound, same derivation. |

If `[cluster.core]` is absent entirely, `min`/`max` are unset (no bound).

`max_unavailable` was removed (#3925). A bootstrap file or a config apply that carries it is refused: delete the line. A configuration the cluster already stores with it keeps working.

### `[source.<name>]` — one or more required

`<name>` is an arbitrary label (e.g. `hetzner-eu`); a cluster can mix multiple sources.

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `type` | string | — | **yes** | `cloud` \| `ssh` \| `forge` \| `docker`. |
| (docker network) | — | — | — | A `docker` source puts every node on one Docker network (default `aether-network`; `AETHER_DOCKER_NETWORK` or the provider setting `network_name` overrides it). Bootstrap reuses the network when it exists and creates it (labelled `aether.created-by-cluster=<cluster>`) when it does not. A network carrying this cluster's own label is treated as its own again, so a re-run over a network left in place does not leak it; a network with no label, or another cluster's, is never owned. `aether cluster destroy` removes exactly the network it recorded, only while it still carries the label and is empty. Known limit: when two clusters share one network, the one that created it records it, and if that cluster is destroyed while the other still has containers attached, the network stays in place and is not removed later; leaking is the safe direction. Label contract: any network carrying `aether.created-by-cluster=<this cluster>` is treated as owned, recorded and, when empty, removed, so a user who deliberately puts our label on their own network hands it to us (#2131). |
| `provider` | string | — | no | `hetzner` \| `aws` \| `gcp` \| `azure`. **Rejected loudly if unrecognized** — `ClusterBootstrapConfigParser.parseProvider` (`ClusterBootstrapConfigParser.java:242-250`) returns a `ParseFailed` naming the bad value and the valid provider names; parsing aborts rather than silently dropping the field. |
| `credentials` | string | — | no (required by cloud providers at deploy time) | Supports `${env:VAR}` interpolation. Hetzner: the API token (`api_token`). aws, gcp and azure need several keys, which one string cannot carry: write them under `[source.<name>.node_config.cloud.credentials]` (aws `access_key_id`, `secret_access_key`; gcp `project_id`, `service_account_email`, `private_key_pem`; azure `tenant_id`, `client_id`, `client_secret`, `subscription_id`, `resource_group`). `region` (aws), `zone` (gcp) and `region` as azure `location` come from the source's own fields. A missing key is refused at validate time (`PF-28`), naming it. |
| `region` | string | — | no | Provider-specific. |
| `zone` | string | — | no | Single zone; mutually informative with `zones`. |
| `zones` | string list | `[]` | no | Multi-zone spread, e.g. `["fsn1","nbg1","hel1"]`. |
| `user` | string | — | no | SSH source: remote user. |
| `key` | string | — | no | SSH source: private key path. |
| `ssh_port` | int | — | no | SSH source: port override. |
| `load_balancer` | string | type-dependent | no | `none` \| `external` \| `elected`. |
| `load_balancer_ips` | string list | `[]` | no | Used with `external` mode. |
| `load_balancer_endpoint` | string | — | no | Used with `external` mode. |
| `replacement_ceiling` | duration string | `"10m"` | no | Cloud sources only (rejected on any other type — PF-26). The longest an auto-heal replacement from this source may stay in flight while the provider still reports it provisioning or running, reports a status it cannot state, or cannot report at all; past it, the leader re-dispatches. A replacement is re-dispatched sooner, after the deficit debounce, when the provider reports it stopped, terminated or failed; when an instance the provider has listed is no longer listed; when an instance the provider has never listed is omitted by twelve consecutive successful listings spanning at least three minutes since its create call resolved; or when the provider's readiness check fails the provision (on a cloud, after 5 minutes still provisioning). A replacement the leader gives up on is terminated (#1111): the leader looks the instance up by its node-id label, WARNs with the source, node id and instance id, terminates it and confirms by listing, retrying 12 times; a termination it cannot confirm raises `instance-termination-unconfirmed` (recovery: verify at the provider and terminate by hand, or find it by the `auto-heal PROVISIONED a billable instance` WARN line's `instanceId`). A create that failed is looked up too, unless the provider refused it for capacity; if twelve listings show no instance it is confirmed absent and nothing is raised. A replacement that has joined is never terminated. Two bounds apply to a create that failed: it is confirmed absent only by 12 consecutive successful empty listings spaced a sixth of the provisioning window apart (about 110 s at the default window), so an instance first listed later than that is not reaped by this path and is left to the next leader activation's orphan replay; and a listing that fails is retried, not read as absent, until 12 consecutive failures, which end in `instance-termination-unconfirmed`. Must exceed `5m` (the three-minute first-listing floor plus a two-minute join allowance); a shorter value is refused at load. Read at runtime by the leader from the persisted cluster config (#1049). It is also the join limit of a worker of an implicit worker topology, one placed without `[communities]` (#2360; non-cloud sources, which cannot set this key, use the `10m` default): the leader's worker reconcile pass terminates a worker that has not joined within it and, once the provider accepts the termination, creates one replacement; it keeps a replacement that does not join within the limit either and raises `worker-never-joined`. These steps are held while auto-heal is disabled, as other auto-heal scaling is (`auto-heal-scaling-held`). Which worker replaced which is held in the leader's memory: a new leader gives every unjoined worker the full limit again and may replace once more. |
| `max_nodes` | int (>= 1) | unbounded | no | Per-source node limit (capacity profile, rc6 §8.1). `0` or a negative value is refused at load. Parsed and persisted; consumed by source selection in a later change. The fleet-wide cap is `[cluster] max_nodes`. |
| `preference` | int | `100` | no | Source rank, lower is preferred. Parsed and persisted; consumed by source selection in a later change. |
| `cost_class` | string | `"ondemand"` | no | `ondemand` \| `spot` \| `reserved` \| `free` (static). An unknown value is refused at load. `spot` is refused (PF-37) on a non-cloud source and on a provider with no spot arm (hetzner, gcp, azure; same table as PF-16). |
| `fallback` | string | `"allow"` | no | `allow` \| `forbid`. An unknown value is refused at load. Parsed and persisted; consumed by source selection in a later change. |
| `[source.<name>.lead_time]` | table of role → duration string | provider constant | no | **Shape provisional (marked guess, to be settled before the scaling planner reads it):** only the per-role sub-table is accepted; a scalar or inline-table `lead_time` is refused at load. Conservative mint-to-ready per role, e.g. `core = "90s"`. Keys are `core` \| `worker` \| `spot`; a role not listed takes the provider constant: hetzner 65s (measured worst 63.3s), aws/gcp/azure 2m and non-cloud sources 30s (both unmeasured judgements, stated in `SourceProfile`). A non-duration, a non-positive value or an unknown role is refused at load. Parsed and persisted; consumed by source selection in a later change. |
| `databases.<name> = "url"` (inline) or `[source.<name>.databases]` (subtable) | string map | `{}` | no | Maps to composed **`[database.<name>]`** (nested), never flat `[database]` — see Trap (c). |
| `[source.<name>.node_config.<section>]` | raw TOML overlay | — | no | Merged verbatim as `[<section>]` into the composed per-node `aether.toml`, prefix-stripped. Escape hatch for any node-level setting not otherwise modeled (used above for `[app-http]`). |

**`[source.<name>.node_config.backup] path` is validated at load (#1968).** It must be an absolute path: it is bind-mounted into the node's container
or created on its host, and a relative one renders a mount Docker refuses. For a **`docker` source** it must also be `/data` or under `/data/`: the node's
repository lives on a per-node named volume, Docker creates that volume root-owned for every mount point except under `/data` (where the image's `aether`
user owns it), and a root-owned repository path cannot be written. A cloud or SSH source accepts any absolute path (its host directory is created and
owned by uid 1000 by the renderer). A disabled `[backup]` is not validated. The load fails with a message that names the field and the rule.
| `[source.<name>.firewall] allow_ingress` | table array | `[]` | no | Each entry: `port` (int, required), `protocol` (default `"tcp"`, may be `"tcp+udp"`), `source_cidr` (default `"0.0.0.0/0"`), `description` (optional). **Hetzner only** — see below. |

#### Ingress firewall (`[source.<name>.firewall]`)

Applied at bootstrap as a standalone cloud firewall associated with the source's servers, created
**before** the servers themselves so no node is ever briefly reachable without its rules.

- **Hetzner only.** Declaring `allow_ingress` on AWS/GCP/Azure is rejected at pre-flight (PF-23) —
  their ingress arms are not implemented. Manage ingress with your own security groups there; their
  defaults deny inbound, so nothing is silently exposed.
- `"tcp+udp"` expands to two provider rules on the same firewall.
- Rules you do not list are never touched — a firewall is patched by union, never replaced.
- The **cluster (8090) and management (8080) ports are yours to manage** and are never opened by
  Aether, consistent with the manual networking model (nodes address each other by public IP).
- With `load_balancer = "elected"` and **no** `[source.<name>.firewall]` block, Aether auto-opens
  `app_http` (default 8070) on TCP **and** UDP to `0.0.0.0/0` so HTTP/3 works out of the box, and
  warns. Declare the block to scope it.
- `aether cluster destroy` deletes the firewalls it created, by recorded id. Server deletion is
  asynchronous, so the delete retries while Hetzner finishes detaching; a firewall that is truly
  stuck still fails loudly, and `tools/cloud-reaper.sh --cluster <name> --destroy` is the fallback.

> **Open ports 22 AND the management port, or bootstrap cannot reach its own nodes.** `allow_ingress` is deny-by-default for
> everything it does not list, and the `DEPLOY_RUNTIME` phase installs the runtime over SSH. A config
> that omits port 22 provisions its VMs correctly and then fails with
> `SSH preflight failed: N host(s) unreachable after 300s` — the firewall doing exactly its job.
> Pre-flight now warns about this. Scope it to your operator network rather than `0.0.0.0/0`:
>
> ```toml
> [[source.hetzner-eu.firewall.allow_ingress]]
> port        = 22
> protocol    = "tcp"
> source_cidr = "203.0.113.0/24"   # your operator network
> description = "bootstrap SSH"
>
> [[source.hetzner-eu.firewall.allow_ingress]]
> port        = 8080                # operations.ports.management
> protocol    = "tcp"
> source_cidr = "203.0.113.0/24"
> description = "bootstrap readiness gate + operator management API"
> ```
>
> The readiness gate polls `http://<public-ip>:<management>/health/live` on every node, and
> REQ-5.1.8.3 deliberately keeps the management port operator-managed — Aether never opens it for
> you. Omitting it fails bootstrap with `N node(s) never answered the management API on port 8080`
> on nodes that are perfectly healthy. Verified live on 2026-08-05: from inside the host that exact
> URL returned **HTTP 200** with the runtime running, while from outside it never connected.

> **The cluster transport is QUIC — open the cluster port as `udp`, and SWIM as `udp`.** A `tcp`
> rule on the cluster port reads plausibly and passes every pre-flight, but inbound QUIC is
> dropped by the deny-by-default firewall and the cores can never dial each other: discovery
> resolves all peers, SWIM gossip (if its UDP rule is present) partially connects, and the
> formation gate still times out at `0 of N cores reported formation`. Live-proven 2026-08-09:
> two full bootstraps failed exactly this way behind `in tcp 6000` before the rule was corrected.
> The `standard`/`restrictive` presets emit `udp` for both since that date.
>
> ```toml
> [[source.hetzner-eu.firewall.allow_ingress]]
> port        = 6000                # operations.ports.cluster — QUIC
> protocol    = "udp"
> source_cidr = "0.0.0.0/0"         # nodes address each other by PUBLIC IP under manual networking
> description = "Cluster (Rabia consensus over QUIC)"
>
> [[source.hetzner-eu.firewall.allow_ingress]]
> port        = 6100                # operations.ports.swim
> protocol    = "udp"
> source_cidr = "0.0.0.0/0"
> description = "SWIM gossip"
> ```

> **Bootstrap-only.** Editing `allow_ingress` on an existing cluster does not currently re-apply it
> — `ClusterConfigApplier` discards the diffed action (#578). Re-bootstrap to change ingress rules.


### `[source.<name>.<role>]` — role sub-tables (`core` \| `worker` \| `spot`)

At least one role sub-table per source is expected in practice (`core` in the example above).

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `count` | int | — | **count XOR hosts** | Number of nodes to provision (cloud/forge/docker sources). |
| `hosts` | string list | — | **count XOR hosts** | Explicit host list (ssh sources). |
| `instance_type` | string | — | no (cloud sources need it) | An EXAMPLE, e.g. `cpx32`. Providers retire instance types — take the value from your provider's current catalogue. |
| `image` | string | — | no | VM image, e.g. `ubuntu-22.04`. |
| `runtime` | string | source-type default | no | References a `[runtime.<name>]` profile. Must satisfy the source/runtime compatibility matrix below. |

**Source/runtime compatibility** (validator codes `PF-19`..`PF-22`): `forge` sources require `EMBER`
runtime; `docker` sources require `DOCKER`; `cloud` sources require `CONTAINER` or `JVM`; `ssh` sources
require `CONTAINER` — the deploy phase can launch only a container over SSH in this release, so a
`JVM` or `EMBER` profile on an `ssh` source is refused at config load (`PF-22`), before any other
source provisions (#1090); the deploy phase refuses it by name again as a backstop. A mismatch fails
validation before provisioning starts. A host may be declared by at most one `ssh` source (`PF-27`);
`PF-09` covers the same host twice within one source.

### `[infrastructure.ssh]`

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `[infrastructure.ssh] authorized_keys` | string list | `[]` | no | Keys injected into every provisioned VM. |
| `[infrastructure.ssh] public_key_file` | string | — | no | Single operator key path. |
| `[infrastructure.ssh] public_key_files` | string list | `[]` | no | Multiple operator key paths. Resolution priority at bootstrap time: CLI `--ssh-public-key` > this TOML field > `${AETHER_SSH_KEY}.pub` sibling. |

### `[operations.*]`

| Field | Type | Default | Notes |
|---|---|---|---|
| `[operations] auto_heal` | bool | `true` | Cluster-wide auto-heal master switch. The live toggle (`aether cluster topology auto-heal disable`) it stands for covers core replacement, the worker and spot paths and community placement alike; see the note below for what it holds and what it does not. |
| `[operations.auto_heal] enabled` | bool | `true` | `false` is **rejected at bootstrap** (error PF-25) — it has no runtime effect, so the parser refuses to accept a value that would silently lie. Use `aether cluster topology auto-heal disable` on a running cluster instead. See warning below. |
| `[operations.auto_heal] retry_interval`, `startup_cooldown`, `stale_observation_ttl`, `quic_miss_promotion_threshold`, `provisioning_timeout`, `provision_stability_window`, `decommissioned_retention`, `swim_hints_ttl` | — | — | **Rejected at bootstrap** (error PF-26, #675). They parsed into `AutoHealSpec` and reached no node; see warning below. |
| `[operations.tls] auto_generate` | bool | `true` | When `false`, the management API listener uses plain HTTP instead of an auto-generated self-signed cert. |
| `[operations.timeouts] health_check` | duration string | `"300s"` | |
| `[operations.timeouts] quorum_formation` | duration string | `"600s"` | |
| `[operations.ports] cluster` | int | `8090` | Consensus/gossip port. |
| `[operations.ports] management` | int | `8080` | Management API port. |
| `[operations.ports] app_http` | int | `8070` | Slice app-HTTP port. |
| `[operations.ports] swim` | int | `8190` | SWIM membership port. |

### `[rollback]` — automatic rollback policy (cluster-wide)

Automatic rollback is **ON by default**. It is cluster-wide policy, read by the leader from the committed
cluster TOML at every decision, so a change applied to a running cluster takes effect without a restart.
A blank or seed cluster TOML, or a document without this section, gets the defaults below.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `enabled` | bool | `true` | `false` turns automatic rollback off. The SliceFailure event and alert still fire. |
| `trigger_on_all_instances_failed` | bool | `true` | Roll back when every live instance of a version is broken (the trigger below). |
| `cooldown` | duration | `"5m"` | Minimum time between two automatic rollbacks of one slice. |
| `max_rollbacks` | non-negative int | `2` | Automatic rollbacks per slice before a human must act. |
| `bake_window` | positive duration | `"15m"` | Only a version that became the target less than this long ago is rolled back; an older one failing is an incident and only alerts. |

**The trigger.** Every hosting node of one version reports at least 3 bridge-level defects (the method
threw, a request or response codec failed, or the method is missing) and no success within 30 s. A
failure the slice returns itself, and a timeout, never count. See the deploy guide for the full rule and
its limits.

**To turn it off:**

```toml
[rollback]
enabled = false
```

Every key is typed and validated when the TOML is applied; a mistyped value, a negative count, a
non-positive bake window or an unknown key refuses the apply.

### `[replication]` — default replication factors (cluster-wide, #1564)

The defaults a stream, durable topic or durable entity takes for a replication factor it does not declare
itself (`guarantees.md` §4a). Cluster-wide, read from the committed cluster TOML, so every node resolves
an undeclared value to the same default; it is not a per-node `aether.toml` key. A blank or seed cluster
TOML, or a document without this section, gets the built-in defaults below.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `replication_factor` | int | `3` | RF: copies of each partition, the owner included. At least 3 — a lower RF is declared on the resource itself (with a LOUD warning), never taken from a default. |
| `confirmation_factor` | int | `2` | CF: copies, the owner included, that hold a write before it is acknowledged. `1 <= confirmation_factor <= replication_factor`. |
| `tombstone_retention` | duration (`"1h"`, `"90m"`; a bare number is seconds) | `"1h"` | How long the DHT keeps a removed key's tombstone (#1777). At least `"6m30s"`: a node drops its stray copies of a partition it stopped replicating after the retention less 90 s, which must leave catch-up at least five minutes to read them. While a `[replication]` change is unsettled, strays are kept and tombstones wait until it settles (#1777 R1b). A change applies live. |
| `[replication.cluster_events] confirmation_factor` | int | `1` | CF of the `system:cluster-events` stream (its RF is the desired core count, so the CF may not exceed it). At CF 1 an event is acknowledged on the owner's append, so events acknowledged after the last peer-acked offset are lost when the owner dies. |

```toml
[replication]
replication_factor = 3
confirmation_factor = 2
tombstone_retention = "1h"

[replication.cluster_events]
confirmation_factor = 1
```

**How a resource resolves:** an undeclared RF takes `replication_factor`; an undeclared CF takes
`min(confirmation_factor, RF)`. Resolution happens once, when the resource's config is committed, so a
change applied here affects only resources declared afterwards; a live resource keeps the factors it
resolved (redeclaring it with different factors is refused at slice activation, `ChangedOnLiveResource`; the
blueprint itself still publishes). Whether a factor fits
is checked per resource at deploy and activation: an RF above the cluster's desired core count is refused,
so a cluster with fewer than three desired cores cannot use the built-in default and its resources declare
their own factors.

**Changing a live stream's factors:** `replication_factor` and `confirmation_factor` of an existing stream cannot be changed, higher or lower; destroy the stream and create it again. A blueprint that declares other factors than the committed ones of a stream (a `[streams.X]` section, a durable topic or its dead-letter stream, an entity log) is refused at publish, naming the stream and both pairs. That refusal is advisory: it reads the publishing node's applied state. The guarantee is the KV applier, which refuses a config that changes the factors of a committed stream. The commit refuses first, so no node is handed the refused config and the cluster event `STREAM_CONFIG_CHANGE_NOT_APPLIED` is no longer raised for a refused change: a declared create fails naming the setting, and the management and publish paths log a WARN on the writing node only, and only when their own proposal is refused (a raced create). A slice's publisher or consumer binding that declares another partition count, with every other fixed setting equal, does not fail: it routes by the committed count and logs a WARN. A stall caused by too high a confirmation factor is relieved by restoring replicas or by re-creating the stream.

Every key is typed and validated when the TOML is applied; a mistyped value, an RF below 3, a CF outside
`1..RF`, a `tombstone_retention` that is not a duration or is below `"6m30s"`, a `cluster_events` CF below 1 or
above the desired core count, or an unknown key refuses the apply,
naming the key. A core scale that would drop the desired core count below the `cluster_events` CF is refused
the same way (`ClusterEventsFactorsRefused`).

**The DHT (#1777 track 1).** The DHT takes its factors from this same section: a write is acknowledged by
`confirmation_factor` replicas and a read asks `replication_factor - confirmation_factor + 1`, so every read meets
at least one replica that acknowledged the last write when the replica set has not changed
[mechanism: R + W = RF + 1 > RF]. A ring smaller than `replication_factor` holds every key on every node, with the
quorums capped at the ring size. Unlike a stream, the DHT applies a changed value **live**:
- **Gate:** ANY change of `replication_factor` or `confirmation_factor` re-opens the catch-up gate on every partition a
  node replicates. After such a live change, reads of the partitions a node owns are refused with a retriable error until
  its catch-up has ended.
- **Transitional quorums:** every node, workers included, writes to max(old, new) and reads from max(old, new)
  replicas, capped at the new factor, until the cluster COMMITS that the change has settled. No node switches on its
  own.
- **When it settles:** the leader commits three stages in one consensus record. First every member reports that it
  applied the change. The members are the cores, the workers the leader's membership view counts, and anyone who
  reported; the leader's view drops a member it holds `Dead`. Then every core runs a fresh catch-up pass, which copies
  any write a slower node made at the old quorum before it applied the change. When every core reports that pass
  complete, the change is settled and the new quorums apply.
- **Write fence:** every put carries the replication change its writer had applied when it started. A replica that has
  applied a newer change refuses the put with the retryable `ReplicationChangeStale`, and the writer retries once it
  has applied the change too. A put that was in flight across the whole change, or a writer the roster missed, can
  therefore never land an old-quorum write after the settle
  [verified: DHTReplicationChangeTest `straddlingPut_…`, `writerExcludedFromTheSettle_…`, `writerTaughtTheOldChange_…`, in-JVM].
  The fence is keyed on the change a replica has APPLIED, not on the writers-switched stage: every old-quorum write a
  replica accepts then predates its report, so every core's writers-switched pass pulls it
  [verified: `wOldWriteLandingBetweenAReplicasApplyAndItsWritersSwitched_isRefused`].
  A writer that is itself a replica cannot satisfy an old quorum with its own copy: the local slot is not fenced, so a
  put is acknowledged only on remote EVIDENCE: a success, or a refusal as stale (which fails it). Any other reply — fence
  unknown, an owner-epoch fence, a dispatch failure — is not evidence and the put keeps waiting; a `ReplicationChangeStale`
  refusal seen before the acknowledgement fails the put. The writer's OWN slot is applied only AFTER that evidence arrives
  (a success, or no evidence within the wait): a put refused as stale never writes it, so there is nothing to undo, and a
  concurrent current writer's ack can never rest on a copy that is later rolled back. Cost: a writer that is a replica
  applies its own copy one round trip later than before
  [verified: DHTReplicationChangeTest `v1882r6_excludedWriterThatIsAReplica_localSlotAcceptsAtWold`,
  `v1882r10_orderA_…`, `v1882r10_orderB_…`, `v1882r10_probeS_…`, in-JVM]. A refusal that arrives AFTER the acknowledgement cannot revoke it; it starts the stale-writer
  clock, and the copies other replicas accepted are pulled by the writers-switched pass
  [verified: `v1882r7_orderC_ackThenLateStale_ackStands_andTheRecordIsKept`].
  The wait for that evidence is bounded at one tenth of the operation timeout (3 s by default): one intra-cluster round
  trip plus a GC pause, an order of magnitude below the caller-visible timeout, so a partitioned or down replica set does
  not stall every W=1 write for the whole timeout [verified: `v1882r9b_allRemotesSilent_acksWithinTheEvidenceWait_notTheOperationTimeout`].
  A refusal by the owner-epoch fence (a replica that has advanced past the writer's epoch) is evidence too, and failure
  evidence — a stale or an epoch-fence refusal — ends the operation AT ONCE with its typed failure (ReplicationChangeStale,
  or WriteIndeterminate for an epoch fence, OwnershipNotApplied when this node's stamp was the floor), without waiting for a silent replica and without applying the writer's own slot
  [verified: `v1882r11_probeU_…`, `DHTDeposedWriterRollbackTest.deposedOwnerWrite_oneFencedReplicaPlusOneSilent_…`,
  `DHTDeposedWriterSameEpochTest.sameEpochTwoWriters_aDeposedReplicaNeverCountsAWriteItWouldRollBack`]. The gate is released
  once every REMOTE slot has replied, not every slot.
  [limit: inside the no-evidence window (every remote silent for the wait) two writers can each apply their own slot, and a
  fence refusal that arrives only afterwards sinks one of them and rolls its copy back (#1818); an acknowledged write that
  counted that copy as "superseded" is then left on one replica. Pinned as an enabled tripwire:
  `DHTDeposedWriterSameEpochTest.residual_noEvidenceWindow_…`; #1683-class]
  [limit: with NO evidence — every remote silent, down, or fence-unknown (a success, a stale refusal and an epoch-fence
  refusal all count as evidence) until every remote has replied or the wait runs out — the put is acknowledged on the writer's own slot and sets no stale record; a replica on the newer
  change that does not answer within the wait (slow, GC-paused, partitioned) cannot refute it
  (`v1882r7_orderD_totalSilence_acksPerTheLimit_andSetsNoStaleRecord`,
  `v1882r9_allRemoteRepliesNonStale_acksPerTheLimit_andSetsNoStaleRecord`); #1683-class]
  A put refused as stale leaves the writer's own copy untouched [verified: `v1882r10_stalePut_neverTouchesTheWritersOnlyLocalCopy`].
  The rollback that remains is the #1818 one, for a put that lost its quorum to owner-epoch fences: it restores the entry the
  write displaced (read in the same step as the write) instead of deleting it
  [verified: `DHTDeposedWriterRollbackTest.deposedOwnerWrite_overwritingALocalPrior_isRestoredToThePrior_notDeleted`].
- **Restarted replicas:** a replica refuses writes (retryable, `ReplicationFenceUnknown`) until its state is restored AND
  consensus reports no catch-up pending (`isPendingCatchUp` false). Before that, an unknown fence never accepts
  [verified: DHTReplicationChangeTest `restartedReplica_refusesWrites_untilItHasAdoptedTheCommittedChange`,
  DhtReplicationFenceRestoreTest]. Such a refusal says nothing about the writer and never counts toward `DHT_WRITER_STALE`.
  The bound is what `isPendingCatchUp` can see: it compares against log positions the node has been TOLD about, so a
  committed change in a log tail the node has not yet received is invisible to it, and the fence can still be too old
  once it is confirmed (`confirmFence` runs synchronously when the state is restored).
  [unverified: mutation M7 — the consensus-caught-up wiring in `AetherNode` replaced by a constant `true` — stays green over
  all 2325 `aether/node` tests, and no boot route reaches "restored AND consensus pending"; the wiring is not pinned. The
  unsafe direction is a replica that is "never pending" and so confirms its fence early, which is the restore-prefix
  residual below [limit: #1683].]
  [unverified: no run shows a restarted replica confirming a fence older than the committed change; the window is the one
  recorded for #1683 (the signal can report "caught up" for up to one consensus sync-retry interval on a replica that
  missed all traffic, `RabiaEngine.probeQuietSlot`).] [limit: #1683]
- **Stale writer event:** a node whose writes stay refused this way for over 5 minutes without adopting the change emits
  `DHT_WRITER_STALE`, and `DHT_WRITER_STALE_RESOLVED` once it adopts it (at most once each).
- **The roster is the leader's membership view, not a committed fact.** A wrong roster only delays the settle (a member
  that is gone but still counted) or hastens it (a live writer held `Dead`); the write fence keeps both safe.
- **What a read returns while unsettled:** a value acknowledged under the old factors reads as the value or a
  retryable `NotCaughtUp`, never "absent". This includes a value written at the old quorum by a node that had not
  applied the change yet
  [verified: integrations/dht/src/test/java/org/pragmatica/dht/DHTReplicationChangeTest.java, in-JVM].
- **Reads are refused during the change:** once a node applies the new factors it refuses every read with a retryable
  `NotCaughtUp`. A key reads again once enough of its replicas have finished catch-up; a replica finishes a partition
  when every node it copies that partition from has answered or is known dead. Catch-up runs twice per change, so a key
  that reads again can be refused once more.
  Measured in one process (5 nodes, in-memory storage, no network, no consensus delay, one run per case), from the
  applied change: with about 100 MB stored, every probed key read again within 0.7 s (3/2 to 3/3) and 1.4 s (3/2 to
  5/3); with an empty store, within 0.6 s. These include the wait for the next 1 s catch-up round. Not measured on a real
  cluster [verified: DHTReplicationChangeTest fixtures, temporary measurement, not committed].
- **Operator procedure:** change the factors only when all nodes are healthy, at a quiet time and with no deployment
  running. If `DHT_REPLICATION_UNSETTLED` appears and names a node that does not answer, stop that node.
- **Liveness cost:** a member that never reports keeps the change unsettled. Reads then stay at the stricter
  transitional quorum: they fail sooner when replicas are down, but they never return a false "absent". A member stops
  being waited for once the leader's membership view holds it `Dead`. During the change, a put from a writer that has
  not applied it yet is refused (retryable) by replicas that have.
- **Operator event:** a change still unsettled after 5 minutes emits `DHT_REPLICATION_UNSETTLED` (WARNING). When it
  settles, or a newer change replaces it, `DHT_REPLICATION_SETTLED` (INFO) follows. Each is published at most once: it
  is missed if the cluster-events owner cannot publish at that moment. See the management API event list. The reason of
  the warning ends with `; <node> has no catch-up answer from [<nodes>]` when the publishing node has waited out a
  catch-up round without an answer. It names only what that node sees: a silent node that the publisher does not copy
  from, and a silent worker that reports nothing, are not named, and the reason may name no node at all.

Idempotency's dedup records live in this replicated DHT; only the cache uses `[cache]`. A node refuses DHT operations
(retryable `ReplicationUnresolved`) until it
has read the committed value after its consensus state is restored. The node-local `[dht.replication] target_rf`
is removed; a node config that still sets it is refused.

### `[cache]` — DHT cache replication (cluster-wide, #1777)

The DHT cache namespace declares its own, lower factors; it holds recomputable data.

| Key | Type | Default | Meaning |
|---|---|---|---|
| `replication_factor` | int | `1` | Copies of each cache entry. At least 1. |
| `confirmation_factor` | int | `1` | Copies that hold a cache write before it is acknowledged. `1 <= confirmation_factor <= replication_factor`; a read asks `replication_factor - confirmation_factor + 1`. |

```toml
[cache]
replication_factor = 1
confirmation_factor = 1
```

Validated on apply like `[replication]`: a mistyped value, a factor out of range or an unknown key refuses the
apply, naming the key. A change takes effect on every node without a restart; cache entries placed under the old
factors may then miss and be recomputed.

### `[runtime.<name>]`

| Field | Type | Default | Required | Notes |
|---|---|---|---|---|
| `type` | string | — | **yes** | `container` \| `jvm` \| `docker` \| `ember` \| `managed-container`. |
| `image` | string | — | no | Container runtimes: image reference. |
| `jvm_args` | string | — | no | JVM runtime: extra `java` flags. |
| `jar_url` | string | auto-derived from `cluster.version` if unset | no | JVM runtime: download URL for `aether-node.jar`. See Trap (b). |
| `jar_sha256` | string | unset | no | JVM runtime: expected SHA-256 (hex) of the JAR at `jar_url`. The node refuses a JAR that differs. See "JAR verification" below. |

A role sub-table references a runtime profile by name via `runtime = "<name>"`; if omitted, a
source-type-appropriate default profile name is assumed.

### Bootstrap-config vs. composed node config

`[source.<name>]` fields are the **input** the CLI reads to provision infrastructure. The CLI then
*generates* each node's `[cloud]`, `[cloud.credentials]`, `[cloud.discovery]`, and provider-specific
`[cloud.compute]` sections — the schema documented under
[Cloud Configuration](configuration.md#cloud-configuration) — and writes that composed `aether.toml`
to the VM. You do not write `[cloud.*]` by hand in a bootstrap-config file; if you find yourself doing
so, you're editing the wrong schema.

## Traps

### Fleet cap — bounding what a cluster may provision (#298)

`[cluster] max_nodes` is a ceiling on how many nodes a cluster may have provisioned. It is enforced at
`NodeLifecycleManager.provisionNode`, the single chokepoint **every** provisioning path funnels through
— the auto-heal reconciler, bootstrap, and `aether cluster` wave reprovision alike — by counting the
cluster's live instances (scoped by the `aether-cluster` label) before each provision and refusing with
`EnvironmentError.NodeCapExceeded` once the count reaches the cap.

It is a **cluster-level** field of the bootstrap config:

```toml
[cluster]
name = "production"
version = "1.0.0"
max_nodes = 12
```

Bootstrap renders it into every node's composed `[cluster] max_nodes` (including CTM replacement nodes), and
the node carries it to `provisionNode` unchanged. A `[source.<name>.node_config.cluster] max_nodes` is refused
(PF-38): one fleet cap, one place. For a hand-managed node outside a bootstrap config it still goes directly
in that node's `aether.toml` under `[cluster]`. A per-source limit is the separate `[source.<name>] max_nodes`.

**Opt-in, and unbounded by default.** Omitting `max_nodes` (or setting `0`) preserves today's behaviour
exactly. There is deliberately no numeric default: any default we picked would silently refuse
provisioning on an existing cluster already larger than it — an outage on upgrade, not a guardrail.

**What the cap does and does not promise.** The check reads the live count and then provisions, so the
guarantee is *"bounded by `max_nodes` plus whatever was concurrently in flight"* — not *"never exceeds
`max_nodes`"*. It bounds the runaway case, which is sequential reconciler passes; it is not a barrier
against a deliberate parallel burst. A cap read that **fails** refuses the provision rather than allowing
it, so an unreachable provider API cannot silently disable the guard.

**Operator recovery when it fires:** raise `max_nodes`, or terminate instances until the cluster is under
the cap. Provisioning resumes on the next reconcile pass with no further action. The refusal is logged at
WARN naming the cluster, the cap, and the observed count.

> **`[operations.auto_heal]` carries `enabled` and nothing else (#675).** The eight tunables that used
> to be accepted here parsed into `AutoHealSpec` and reached no node: every running node builds its
> `AutoHealConfig` from its OWN config — `[cluster] max_nodes` (the fleet cap, rendered from the cluster-level key)
> and, under `node_config.timeouts.scaling`, `auto_heal_startup_cooldown` (the formation-check delay, 15s),
> `auto_heal_provisioning_timeout` (the replacement boot window, circuit backoff and the least time for a drain the leader started, 60s) and
> `auto_heal_swim_hints_ttl` (the SUSPECTED-hint decay, 15s). The parser now refuses any of the eight with
> PF-26 — naming every stale key in the file and, for the three that named a live timing, the node key
> that sets it — rather than parse and discard; the runtime record itself dropped the five fields nothing
> read (retry interval, stale-observation TTL, QUIC miss threshold, provision stability window,
> decommissioned retention).
>
> `enabled = false` is **rejected at bootstrap** (error PF-25) rather than silently accepted and ignored
> — the parsed value is never read by the provisioning path, so a `false` here would falsely promise
> suppression it can't deliver. Set it to `true` (its only honest value) or omit the key, and use the
> live operator toggle instead: `aether cluster topology auto-heal disable`. The toggle is a durable
> cluster fact (it survives a leader change), not a property of one leader term. While it is disabled
> the cluster makes no provision or terminate on its own initiative: not a core replacement, not a
> worker or spot source/role that is short or over its desired count, not a community member, and not
> the deletion of a departed node's instance. Two things are not held: an operator-directed retirement,
> and a desired count or community `target_size` that an operator **changes while auto-heal is
> disabled**, which is explicit intent and is acted on. The release is per source/role and per
> community: the disable records each one's committed count or `target_size`, and only a commit that
> changes that subject's own value releases it (from then on it is acted on, a loss correction
> included). A commit that leaves the value unchanged, such as another source's count or an unrelated
> setting, releases nothing. A disable is refused if the configuration changed underneath it; retry it.
> Each hold is announced once (`auto-heal-scaling-held`); a release, or enabling auto-heal again,
> announces it (`auto-heal-scaling-resumed`).
>
> #675 made that decision: the node config is the one live surface; every key here that could not reach
> a node is refused (PF-26), and `[timeouts.scaling] auto_heal_retry` was removed from the node config
> for the same reason.

### (a) `security_mode = "NONE"` — why dev/eval bootstrap needs it

Node `[app-http]` security defaults to `API_KEY` mode when `security_mode` is not set (issue #290,
"secure by default" — `ConfigLoader.populateAppHttpConfig`). On first leadership a fresh cluster does
auto-generate one random ADMIN API key (`BootstrapAdminKeyRegistrar`) and prints it once to that node's
own log — but the bootstrap CLI has no channel to read that printed value back, and the bootstrap flow
needs to POST the cluster config (`storeClusterConfig`) as an unattended step. Under the default
`API_KEY` mode that POST has no credential to present and is rejected as unauthorized (401; `SecurityError`
maps unauthenticated failures to `HttpStatus.UNAUTHORIZED`, authorization failures to `FORBIDDEN`).
Setting `security_mode = "NONE"` in `[source.<name>.node_config.app-http]` is what the reference example
above does, and it is explicitly a **dev/eval** posture — it disables app-HTTP auth entirely, matching
the project's `AETHER_INSECURE_DEV_MODE` C2 gate used elsewhere for dev/test.

**What the code supports for production instead:** pre-provision a real credential so `API_KEY` mode
has something to authenticate with from the first boot, rather than disabling security. Two verified
mechanisms: an `AETHER_API_KEYS` environment variable baked into the node's cloud-init/user-data
(format `key:name:roles:authRole;key2:...`), or a `[app-http.api-keys.<key>] name=... roles=[...]
authorization_role="ADMIN"` table under `node_config.app-http` in the bootstrap-config itself. Either
lets the bootstrap POST authenticate immediately, with `security_mode` left at its secure `API_KEY`
default.

> **Artifact publication under `NONE` (resolved in #520, live-verified 2026-07-24):** a
> `NONE`-mode node ignores API keys entirely — every caller is `anonymous`/`VIEWER`, and
> `aether whoami` reports `authenticated: false` even for the bootstrap-minted admin key.
> Because publication would otherwise require an `OPERATOR`/`ADMIN` role that nobody can
> hold in that mode, the publication gate now treats `security_mode = "NONE"` as the
> dev-mode posture and accepts the push, logging a WARN that names the artifact and the
> reason. So `aether artifacts push` works against a NONE cluster — and everything it
> accepts is unauthenticated by construction, which is precisely why `NONE` is dev/eval
> only. Under `API_KEY`/`JWT` the gate is unchanged and still rejects anonymous callers.

### (b) `jar_url` pinning

For the `jvm` runtime, an unset `jar_url` is auto-derived from `cluster.version` as
`https://github.com/pragmaticalabs/pragmatica/releases/download/v<version>/aether-node.jar`
(`NodeUserDataRenderer.deriveJarTag`/`resolveJarUrl`; the same rule is in `tools/build-aether-vm-snapshot.sh`).
The derived tag is the tag the release workflow publishes for that version: every release, a release candidate
(`1.0.0-rc3`) included, is published under `v<version>`, and a candidate under `v<version>-candidate`. To follow a
candidate, name it in the version (`version = "1.0.0-rc3-candidate"`; no second suffix is appended). Pin `jar_url`
explicitly in `[runtime.default]` only to fetch a jar from somewhere else (a mirror, an internal build), as the
example above does.

#### JAR verification

A node installs a downloaded JAR only after it passed every check that applies to it:

| `jar_url` | `jar_sha256` | Check |
|---|---|---|
| under `https://github.com/pragmaticalabs/pragmatica/releases/` (the derived default included) | unset | the `SHA256SUMS` next to the JAR must list it with the hash of the downloaded bytes |
| under the releases above | set | both checks |
| anything else | set | the hash of the downloaded bytes must equal `jar_sha256` |
| anything else | unset | none: the node installs the JAR and writes `aether-node.jar was NOT verified` to its cloud-init log |

`[mechanism: the JAR is downloaded to aether-node.jar.unverified and renamed only after the checks]`
A refused node does not start. Its cloud-init log (`/var/log/cloud-init-output.log`) says
`aether-node.jar refused: <reason>`. How to recover depends on when it happened:

- At bootstrap: a failed bootstrap normally cleans up its servers itself. If any are left, run
  `aether cluster destroy --cluster <name>`. Then correct `cluster.version`, `jar_url` or `jar_sha256`, and bootstrap again.
- On a running cluster: replacement nodes are rendered from the committed config. `aether cluster apply` refuses a
  change to `jar_url` or `jar_sha256`, and `aether cluster upgrade --version` is refused while a JVM profile pins
  `jar_url` without `{version}` or sets `jar_sha256`. Correct what the URL serves instead (the JAR the committed config
  expects and, for a release, its `SHA256SUMS`), then replace the node.

The sums come from the same release as the JAR, so the check does not prove who published it. A JAR already
present at `/opt/aether/aether-node.jar` (for example baked into a VM snapshot) is not checked again.

A release published without `SHA256SUMS` is refused. A `jar_sha256` names one build: `cluster upgrade` treats the
profile as pinned.

### (c) `databases.X` vs. flat `[database]`

`[source.<name>] databases.forge = "${env:PG_URL}"` (or the `[source.<name>.databases]` subtable form)
composes into the provisioned node's **`[database.forge]`** section — a *named* datasource
(`BootstrapOverlayGenerator.databaseSections`). It never produces a flat `[database]` section. This
matters because of the multi-datasource convention (see
[Database Configuration & Schema Migration](configuration.md#multi-datasource-convention)): `[database]`
is the *default* datasource resolved by `@Sql` and by migration scripts under `schema/` root;
`[database.<name>]` is resolved only by `@ResourceQualifier(config="database.<name>")` and migrations
under `schema/<name>/`. Resolution is strict — no fallback between the two — so a slice written against
`@Sql`/`schema/` root will fail to find its datasource if the bootstrap config only ever populates a
named `databases.X` entry and nothing maps to the default. If a slice needs the default datasource,
route it through a source's flat `node_config.database` overlay instead of (or in addition to) `databases.X`.
