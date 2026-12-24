# Rolling Cluster Upgrade

> **Before GA, do not use this to move between different builds.** A rolling upgrade keeps old and new nodes in
> one cluster, and that is not supported before GA. Stop every node, then start every node: see
> [How to upgrade before GA](../reference/versioning-and-compatibility.md#how-to-upgrade-before-ga).

This guide covers upgrading an Aether cluster to a new version by **rolling replacement**: the
leader replaces every node that does not yet run the target version, one node at a time, each under
a **new NodeId**. No node is ever restarted under its own id. A node id never returns: a stopped,
killed or restarted-in-place node is refused when it tries to rejoin under terminal removal (fresh
boot token), so an upgrade that restarted nodes on a new binary would not work. See
[`../operators/deployment-recovery.md`](../operators/deployment-recovery.md).

Slices stay served throughout, because each replacement joins, is confirmed by a canary, and only
then drains and retires the old node. That claim is scoped to slice serving; it does not mean zero
risk to the cluster's consensus tier. A core replacement swaps a voter seat, so a second, unrelated
core failure inside the same window can still push the cluster into quorum loss (writes paused,
minority self-fences — see [`../reference/guarantees.md`](../reference/guarantees.md) §3). The run
never replaces two nodes at once, to keep that window to one node at a time.

## Prerequisites

- A cluster bootstrapped with `aether cluster bootstrap` (the upgrade rewrites the stored cluster
  config; with none stored the command is refused and names the bootstrap step)
- `aether` CLI pointed at the cluster, with an ADMIN API key to start an upgrade (pause, resume and abort need OPERATOR)
- A healthy cluster with quorum; the run starts from the current membership and replaces one node at a time
- No runtime profile that pins the launch artifact literally: an `image` (container) or `jar_url`
  (JVM) written without the `{version}` placeholder wins over the version and the upgrade is refused
  with HTTP 409 naming the profile. Write the pin as `image = "registry/aether-node:{version}"` or
  `jar_url = ".../v{version}/aether-node.jar"` in the config the cluster was bootstrapped with
- No runtime profile of a JVM role that sets `jar_sha256`: the hash names one build, so the upgrade is refused
  with HTTP 409 even when `jar_url` carries `{version}`
- For a `docker` source, every role's runtime profile pins an `image` that carries `{version}`
  (`[runtime.app] type = "docker"`, `image = "registry/aether-node:{version}"`, `runtime = "app"` on the role).
  A docker replacement boots that image at the committed version; without it the provider would start the same
  image again, so the upgrade is refused with HTTP 409 naming the source (`UpgradeDockerImageUnversioned`) before
  any node is touched
- The target version's image or jar published where the cluster's runtime profile points
- JVM runtimes: the auto-derived jar URL of a version (`1.0.0-rc5` included) is its published release tag, `v<version>`; a candidate is followed by naming it in the version (`1.0.0-rc5-candidate`). No pin is needed for a released rc

## Procedure

```bash
aether cluster upgrade --version 0.26.0 --wait
```

What happens:

1. The CLI stores the target version in the cluster config (the version every node that is replaced
   or scaled up from now on boots).
2. The leader starts a run and replaces every node not reporting the target version, **one at a
   time**: core nodes first, the current leader last among the cores, then workers. Each step is a
   node replacement (`POST /api/v1/nodes/replace/{id}` semantics): the new node joins, the old
   node's seat is swapped to it, a canary confirms it, then the old node drains and retires.
3. With `--wait` the command blocks until the run ends.

A re-issued `aether cluster upgrade --version <same version>` is idempotent. While a run to that version is live
(`RUNNING` or `PAUSED`) the command attaches to it: it starts nothing, and with `--wait` it follows that run to its end.
With no live run it starts one if a node still does not report the version, and otherwise answers `already at version`.
An upgrade to a different version while a run is live is refused (HTTP 409).

Attaching to a `PAUSED` run does not resume it. The command says that the run is paused and exits `0`; with `--wait` it
prints the pause reason and exits `1`. Fix the cause, then `aether cluster upgrade-resume`.

### Options

| Option | Description |
|--------|-------------|
| `--version <version>` | Target version (required): SemVer `MAJOR.MINOR.PATCH` with an optional pre-release, e.g. `1.0.0` or `1.0.0-rc5`; no build metadata (`+...`), because the version becomes an image tag |
| `--wait` | Block until the run completes, aborts, pauses, or the timeout elapses |
| `--wait-timeout-minutes <N>` | Timeout for `--wait`, in minutes (default 180) |

`--wait` exit codes:

| Exit code | Meaning |
|-----------|---------|
| `0` | The run completed. When it names nodes it did not see upgraded, a warning on stderr lists them ([below](#nodes-the-run-did-not-see)); otherwise every node in the leader's view reports the target version |
| `1` | The run was aborted or paused; the reason is printed |
| `2` | `--wait` timed out. The run is **not** stopped: it continues on the cluster, and can be followed with `aether cluster upgrade-status` |

## What You Will See

```bash
aether cluster upgrade-status
```

Reports the run (`GET /api/v1/upgrade/status`): target version, state (`RUNNING`, `PAUSED`,
`COMPLETED`, `ABORTED`), the pending stop request (`NONE`, `PAUSE`, `ABORT`), how many nodes are
done out of the total, the node being replaced now, the replacement order, and the reason a run is
paused or ended. For a replacement in flight, `GET /api/v1/nodes/replacements` shows its phase
(`PROVISIONING`, `JOINING`, `SWAPPING`, `CANARY`, `DRAINING_OLD`, `RETIRING_OLD`, `DONE`, or one of
`REVERTING`, `ROLLED_BACK`, `FAILED_KEPT_BOTH`).

Operator events:

| Event | Meaning |
|-------|---------|
| `upgrade-started` | The run began |
| `upgrade-completed` | Every node in the leader's view reports the target version, or the event names the nodes the run did not see upgraded |
| `upgrade-aborted` | The run was ended by an operator |
| `upgrade-paused` | The run stopped; the reason is in the event and in `upgrade-status` |
| `upgrade-resumed`, `upgrade-pause-ended` | Recoveries from a pause |

Each node replacement also emits the existing `node-replacement-*` events.

### Nodes the run did not see

A `COMPLETED` run with an empty reason saw every node of its order: each was replaced, or was in the leader's view when the
run passed it, or left with a committed departure. Otherwise the reason lists, after `not seen upgraded:`, every node that

- was not in the leader's view when the run passed it, or
- was being replaced, disappeared together with its replacement record, and has no committed departure.

`aether cluster upgrade-status` and `upgrade --wait` print a warning on stderr with that list. Check the version each listed node
runs if it comes back. The list is stored with the run, so it survives a leader change, a pause and a resume; an aborted
run carries it too.

The run speaks only for the nodes in the leader's view. A node that was absent from that view when the run started and is
still absent when it ends was never in the order, so **no message names it**, and the reason can be empty. Compare the member
list with the nodes you expect ([Verify](#verify)).

A node missing from the leader's view does **not** hold the run: the run passes it and names it. A node that was
decommissioned on purpose before the run reached it is listed as well. A leader that has no membership state at all does hold
the run, and refuses to start one.

## Pause, Resume, Abort

```bash
aether cluster upgrade-pause
aether cluster upgrade-resume
aether cluster upgrade-abort
```

(REST: `POST /api/v1/upgrade/pause`, `/resume`, `/abort`.)

- **Pause and abort are requests.** They take effect when the replacement in flight reaches a
  terminal state (immediately when none is in flight). A replacement is never cut off mid-phase.
- **Resume** continues a paused run. A node whose replacement was rolled back is tried again.
- **Abort** ends the run and is not resumable. Nodes already replaced stay replaced, the others stay
  as they are. A new `aether cluster upgrade --version ...` starts a new run.

## Failure Handling

A rolled-back or kept-both replacement pauses the run with a reason. The cluster is mixed-version until
the run completes, with the limits under [Mixed-Version Clusters](#mixed-version-clusters); resolve a paused run.

| Situation | What the run does | What to do |
|-----------|-------------------|------------|
| Replacement rolled back (`ROLLED_BACK`) | Pauses, reason names the node | Read the `node-replacement-*` events and the new node's logs, fix the cause (image or jar unreachable, config, capacity), then `aether cluster upgrade-resume` |
| Replacement kept both nodes (`FAILED_KEPT_BOTH`) | Pauses, reason names the node | Settle the pair: `POST /api/v1/nodes/replacements/settle/{id}` with `{"outcome": "keep-new"}` (finish retiring the old node) or `{"outcome": "roll-back"}` (give the new node up); then `aether cluster upgrade-resume`. Resuming before settling pauses the run again |
| Refusal when starting (for example a literal `image` or `jar_url` pin, or a docker source whose image has no `{version}`) | Not started, HTTP 409 | Fix the config as described in the prerequisites and re-issue the command |
| `--wait` exits `2` | Run continues | Follow with `aether cluster upgrade-status`; nothing needs undoing |
| Need to stop | Applied after the in-flight replacement | `aether cluster upgrade-pause` (resumable) or `aether cluster upgrade-abort` (final) |

Do not restart a failed or stopped node by hand under its old id: it is refused. A failed node is
replaced under a fresh id, by CTM auto-heal or by `POST /api/v1/nodes/replace/{id}`.

## Known Limit: Workers Are Replaced Serially

Workers are replaced one at a time, with one live replacement cluster-wide. A cluster with many
workers therefore takes proportionally longer; size `--wait-timeout-minutes` accordingly (or omit
`--wait` and follow `upgrade-status`). Parallel community batches come in a later release.

## Verify

Every node you expect should be listed and report the target version:

```bash
curl -s http://<node>:8080/api/v1/nodes/lifecycle | jq '.[] | {nodeId, version}'
```

`version` is the software version the node advertises. An empty value means unknown (the answering
node holds no version label for that peer), not old; ask another node, or wait for the label to
arrive. Confirm that `aether cluster upgrade-status` reports `COMPLETED` and that the old node ids
are gone from the membership.

## Mixed-Version Clusters

Before loading a slice, a node checks the slice's envelope format version against the set it supports
(`SliceManifest.SUPPORTED_ENVELOPE_VERSIONS`). That versions the structure of the generated slice code only. It does
not make the data two nodes exchange compatible: record types are encoded field by field with no field-level schema
evolution. The join check refuses only a new node joining members of a lower
wire generation, and the generation is held constant until GA, so a mix of release candidates is not detected.

> **Flag day for consumer cursors (#1961, PR-5a).** Crossing this release is a flag day for stream consumer cursors: the
> advance-only cursor-checkpoint arm lives in the consensus applier, so it holds only when every node runs a build that has
> it. While any node runs an older build, that node's applier can admit a late lower checkpoint that upgraded nodes refuse,
> so the cursor can regress (the pre-fix #1961 behaviour) and replicas' KV values for it can differ until the next advancing
> commit. The consequence is at most redelivery (at-least-once). Do not run mixed builds: stop every node, then start
> every node. Pre-GA there are no users to migrate.

See [`../reference/versioning-and-compatibility.md`](../reference/versioning-and-compatibility.md)
for what that does and does not cover.

## How Versions Are Compared

The command compares versions for **equality only**. A node counts as upgraded when the version it advertises equals the target; the
command does not order versions. A request for an older version is therefore accepted and runs exactly like an upgrade (a downgrade by
replacement), and a request for the version the cluster config already stores is refused as "already at version" unless a run towards it
is still live or owed, in which case it attaches to that run.

A downgrade run across the content-store trusted-ref change (#2263) is unsupported. A node that boots the older binary over
content-store snapshots written by the newer one cannot read the names written since the upgrade, or refuses to boot. See
[`../reference/versioning-and-compatibility.md`](../reference/versioning-and-compatibility.md#upgrade-note-no-rollback-past-the-content-store-trusted-ref-change-2263).
