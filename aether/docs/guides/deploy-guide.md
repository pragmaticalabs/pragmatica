# Deployment Guide

Deploy a new blueprint version immediately, or as a rollout that runs the old and new versions side by side.

## Overview

Aether provides a unified deployment system through a single `aether deploy` command and `/api/v1/deploy` REST endpoint. Four strategies are available:

| Strategy | Flag | What it does |
|----------|------|--------------|
| Immediate | *(default)* | Replaces the version; no rollout; changed slices are [down meanwhile](#what-a-plain-publish-does-to-traffic) |
| Canary | `--canary` | Old and new side by side; `promote` advances through stages |
| Blue-Green | `--blue-green` | Old and new side by side; one `promote` |
| Rolling | `--rolling` | Old and new side by side; one `promote` |

The three rollout strategies share a lifecycle: **start** -> **promote** -> **complete** (or **rollback**). Read the next section before relying on any of them to limit what the new version receives.

## What a plain publish does to traffic

`aether deploy <coordinates>` with no strategy flag is a plain publish. **It does not keep the old version serving while the new one loads.** The old version of each slice whose version changes is ordered to unload as soon as the new version is committed as the target, so expect those slices to be down from the publish until the new version serves.

- Slices whose version does not change are not unloaded.
- More instances do not help: every instance of the old version is ordered to unload at the same time.
- HTTP callers get `503` ("Route is declared and still loading", with `Retry-After`) or `404`.

If the new version cannot start, the slices stay down until a rollback has loaded the old version again (`ALL_OR_NOTHING` atomicity, the default):

- A load that fails for good (not retryable, or out of retries) is rolled back. An apply that is still unresolved when `apply_deadline` passes (15 minutes by default) is rolled back then. An open schema migration pauses that clock, for up to `apply_schema_pause_max` (2 hours by default). See [Timeout Configuration](../reference/timeout-configuration.md).
- **The rollback needs a previous version to return to.** The publish records one when you publish the same blueprint coordinates again, or when a blueprint `groupId:artifactId:<v>` is committed, where `<v>` is the version currently targeted for the first slice in the new blueprint's load order. Otherwise the rollback removes the new blueprint and the old version is **not** loaded again.

A canary, blue-green or rolling deployment keeps the old version loaded until you `complete` it.

**Known limit:** A slice target that was still being written when its publish was refused can be missing after a leader change. Publish the wanted version again.

**Known limit:** The rollback of a failed publish can stop a version that was running, in two cases: (1) a version was registered, then published under the same id, and that publish failed; (2) an older version was published again after a newer one, and that publish, or a later publish of the newer version, failed. Publish the version that was running again.

**Known limit:** Two publishes of one application whose waits overlap: if the later one misses its deadline (15 minutes by default), it is rolled back, and in some cases nothing runs afterwards, even if the first one had reported success. Publish the wanted version again. Wait until one publish has finished deploying, or has been rolled back, before you start the next.

## What a rollout does to traffic

**Rollouts do not split traffic by percentage yet.** A rollout records a routing value (`new:old`) that `promote` advances, but no path uses it to give the new version a share of the work. The new version does real work from the start, including at `0:1`.

| Path | Which version handles it while both run | Basis |
|------|------------------------------------------|-------|
| App HTTP, request reaching a node that hosts one of the versions | That node's own version, whatever the routing value | Test runs at 0, 50 and 100 % new |
| App HTTP, request reaching a node that hosts neither | Forwarded to a node of either version | Both versions answering: test run. Routing value not applied: code reading |
| Internal slice call | Exactly the version the caller names; the call fails if that version has no registered instance | Unit tests with a stub transport |
| Scheduled task | Both versions run it | Test run, both versions on one node |
| Ephemeral topic | Both versions handle each message | Test run, both versions on one node |
| Stream consumer, durable topic | One version handles all records of a consumer group; neither the routing value nor node placement chooses it (declaration order does) | Test runs; the declaration-order cause is code reading |

These are observations of current behaviour, not guarantees. In practice:

- The share of app HTTP traffic the new version gets depends on where requests land and where instances are placed.
- Side effects of the new version (writes, scheduled work, message handling) happen during the rollout, before any `promote`.
- A final `promote` records `1:0`. It is not a traffic switch.
- Nothing watches the new version's health during a rollout, and nothing promotes or rolls it back for you.

## Quick Start

```bash
# Immediate deployment
aether deploy org.example:my-slice:2.0.0

# Canary with 3 instances
aether deploy org.example:my-slice:2.0.0 --canary -n 3

# Blue-green deployment
aether deploy org.example:my-slice:2.0.0 --blue-green -n 3

# Rolling deployment
aether deploy org.example:my-slice:2.0.0 --rolling -n 3
```

## Canary Deployments

Starts the new version alongside the old one and advances a recorded stage percentage on each `promote`. It does not send that percentage of traffic to the new version (see [What a rollout does to traffic](#what-a-rollout-does-to-traffic)).

### Stages

- `aether deploy --canary` sends exactly one stage (`--traffic`, 1 to 100, default 5). The first `promote` records that percentage, the second 100 % new.
- The REST API takes the stages in `canary.stages` (required). Each `trafficPercent` is from 1 to 100 and higher than the one before it; anything else is refused with `400` and nothing is started.
- A rollout starts at 0 % new. Each `promote` records the first stage above the percentage recorded now, so the first `promote` records the **first** stage. After the last stage, `promote` records 100 %.
- The stages are stored in the deployment record. A new leader, or a cluster restored from a backup, continues with the stages the canary was started with.
- `observationMinutes` is stored, and no minimum observation period is enforced.

### Workflow

```bash
# Start canary
aether deploy org.example:my-service:2.0.0 --canary -n 3

# Check the rollout
aether deploy status <id>

# Records the canary stage: 5 % new, or the --traffic value
aether deploy promote <id>

# Records 100 % new
aether deploy promote <id>

# Finalize
aether deploy complete <id>

# Or, instead of completing, roll back
aether deploy rollback <id>
```

### No automatic rollback of a canary

Nothing compares the canary's error rate or latency with the baseline, and a canary is not rolled back automatically. Run `aether deploy rollback <id>` yourself. The automatic rollback below covers versions outside a rollout only.

## Automatic Rollback of a Broken Version

**Automatic rollback is ON by default.** Outside a managed deployment (canary, blue-green, rolling), the
leader watches for a version that is broken on **every** instance and rolls it back to the previous
version. Every rollback emits a CRITICAL `AUTO_ROLLBACK` cluster event naming the artifact, the version
rolled back from and to, and the evidence (each hosting node's defect count within the window).

To turn it off, commit this in the cluster TOML (no restart needed; it applies to the next decision):

```toml
[rollback]
enabled = false
```

The policy (`enabled`, `trigger_on_all_instances_failed`, `cooldown`, `max_rollbacks`, `bake_window`) is
cluster-wide; see the `[rollback]` section of the bootstrap config reference.

**What counts as broken.** Every execution counts, whichever way it arrived: an HTTP route, an inter-slice
call, a topic message or a scheduled task. A success on any of them is a success. The classification is
bridge defects versus returned Causes. A defect is a typed `SliceDefect` the runtime produces: the method
broke the JBCT contract by throwing instead of returning a Cause, a bridge request could not be decoded or
its response encoded, or the method does not exist in this version. A Cause the slice method returns is a
business outcome and is neutral — neither a defect nor a success — however often it happens and whatever
HTTP status it maps to; neither does an HTTP request rejected before the slice runs (a bad path, query or body, or no route —
including a request record whose constructor refuses the path or query values, answered as a 400; a slice
compiled before this rule still counts such a constructor throw as a defect until it is rebuilt).
[verified: `aether/aether-invoke/src/test/java/org/pragmatica/aether/http/HttpRoutePublisherOutcomeTest.java`,
`aether/forge/forge-tests/src/test/java/org/pragmatica/aether/forge/AutoRollbackOnAllInstancesFailedTest.java`
(HTTP successes on every node veto a rollback)] An execution timeout does not count either: a stall is as consistent with overload or a
downstream outage as with a broken version.

**The verdict.** For a version with at least one ACTIVE instance, every hosting node must report at least
3 such defects and no success within a 30-second window, and every hosting node's metrics must be
fresh (a node that stopped reporting makes the version undecidable, never a trigger). Counts come from
the per-node execution counters each node ships on its cluster-sync pong; only the leader decides.
[mechanism: `AllInstancesFailedDetector` over per-window deltas of the pong counters]

**When it rolls back.** Only within the bake window after the version became the target (default 15
minutes, `[rollback] bake_window`). Outside it the same pattern is treated as an incident, not a bad deploy: the `SliceFailure`
cluster event and the slice-failure alert are raised, but nothing is rolled back. It also never rolls
back while a managed deployment owns the artifact, never to a version that already failed once, and it
honours the cooldown (default 5 minutes) and the rollback budget (default 2), both set in `[rollback]`. The rollback record — count, last rollback
and failed versions — is committed together with the new target, so these limits hold across a leader
change. The commit is fenced on the state it was decided from: if the cluster config (and so the
`[rollback]` policy) or the slice's target changed in the meantime, or this node is no longer the committed
leader, the rollback is not applied.
[verified: `aether/forge/forge-tests/src/test/java/org/pragmatica/aether/forge/AutoRollbackOnAllInstancesFailedTest.java`, and for the
fence `aether/aether-control/src/test/java/org/pragmatica/aether/controller/RollbackManagerAutoRollbackSafetyTest.java`]
[unverified: that the previous version is actually running afterwards. The end-to-end proof stops at the committed
target, because the test's previous version is not a real artifact.]

**What it does not detect.** A version that fails only through returned Causes — it is never rolled
back automatically, whatever HTTP status those Causes map to, because a downstream outage fails the same
way and must not roll a healthy version back; a version that fails only on some instances or only for some requests;
business-logic regressions; hangs and deadlocks; exceptions thrown asynchronously inside the slice's
own Promise chain; a version that receives no traffic. A hosting node that dies stops counting as a
host only once membership declares it DEAD; until then — including during the cold-boot convergence
window, when a never-healthy peer is reported UNKNOWN rather than FAULTY — its stale metrics make the
version undecidable and nothing triggers.

**Recovery.** After an automatic rollback the failed version is recorded and is never an automatic
rollback target again. Deploy a fixed version, or roll forward manually. When the rollback budget is
exhausted, automatic rollback stops for that slice; there is no operator surface to reset the budget
yet. The alert is held in the leader's memory; a leader change clears it, while the cluster event stays
in the event stream.

## Blue-Green Deployments

Starts the new (green) version alongside the current (blue) one. `promote` records `1:0`. There is no atomic traffic switch: green already serves requests before the `promote`, as described in [What a rollout does to traffic](#what-a-rollout-does-to-traffic).

### Workflow

```bash
# Deploy green version alongside blue
aether deploy org.example:my-service:2.0.0 --blue-green -n 3

# Verify green is ready
aether deploy status <id>

# Record green as 100 %
aether deploy promote <id>

# Finalize, keeping green
aether deploy complete <id>

# Or, instead of completing, restore blue
aether deploy rollback <id>
```

`--drain-timeout` is accepted, and nothing acts on it.

## Rolling Deployments

Starts the new version with routing value `0:1`. The first `promote` records `1:0` in one step: there are no intermediate ratios and no gradual shift of traffic.

**Known limit:** Wait until a publish has finished deploying, or has been rolled back, before you start a rolling update of the same application. Otherwise a slice both contain can go to the rolling update while the publish is rolled back, or can end up stopped; complete or roll back the rolling update, then publish again to repair it.

**Known limit:** After a publish that moves a slice to another version and is then refused by the cluster, a rolling update of that slice and its rollback do not declare the running version's route again (the running instances still answer it), and the refused version's route is already declared when the publish is refused. Publish the wanted version again.

### Workflow

```bash
# Start rolling deployment
aether deploy org.example:my-slice:2.0.0 --rolling -n 3

# Record the new version as 100 %
aether deploy promote <id>

# Complete
aether deploy complete <id>

# Or, instead of completing, roll back
aether deploy rollback <id>
```

## Health Thresholds

`--error-rate` (default 0.01) and `--latency` (default 500 ms), `thresholds` in the REST API, are stored with the rollout. Nothing evaluates them: no pause, promotion or rollback depends on them. The same holds for `--manual-approval`; every `promote` is manual with or without it.

## Cleanup Policies

The REST API accepts `cleanupPolicy` (`IMMEDIATE`, `GRACE_PERIOD` (the default) or `MANUAL`) and stores it with the rollout. Nothing acts on it yet, and the CLI has no option for it.

## REST API

All deployment operations use the unified `/api/v1/deploy` endpoint:

```bash
# Start deployment
curl -X POST http://localhost:8080/api/v1/deploy \
  -H "Content-Type: application/json" \
  -d '{
    "blueprint": "org.example:my-service:2.0.0",
    "strategy": "CANARY",
    "instances": 3,
    "canary": {
      "stages": [
        {"trafficPercent": 5, "observationMinutes": 10},
        {"trafficPercent": 50, "observationMinutes": 10}
      ]
    }
  }'

# List active deployments
curl http://localhost:8080/api/v1/deploy

# Get deployment status
curl http://localhost:8080/api/v1/deploy/<id>

# Promote
curl -X POST http://localhost:8080/api/v1/deploy/promote/<id>

# Rollback
curl -X POST http://localhost:8080/api/v1/deploy/rollback/<id>

# Complete
curl -X POST http://localhost:8080/api/v1/deploy/complete/<id>
```

## Best Practices

### Make versions safe to run together

Both versions handle real work for the whole rollout. Keep schema, message and side-effect changes compatible in both directions.

### Watch the new version yourself

Check logs and metrics of the new version before `promote` and `complete`. No step of a rollout does this for you.

### Rollback Strategy

`aether deploy rollback <id>` ends the rollout and restores the old version as the deployment target. It does not undo work the new version has already done.

## Troubleshooting

### Deployment Record Cannot Be Read

`status`, `promote` and `complete` answer `500` with `Deployment <id> cannot be read`, followed by the field that is corrupt. No default is used in place of that field.

- `aether deploy rollback <id>` still works while the versions, state, strategy and slices in the record are readable. It restores the old version and ends the rollout.
- Until it is rolled back, a new rollout of any of its slices is refused with the same error. The error ends with `end it with: rollback <id>`.
- `aether deploy list` shows such a deployment with the state `UNREADABLE`. Its traffic weights are shown as all-old when the stored ones are the corrupt field. `aether deploy status <id>` names the field.
- When one of the fields a rollback needs is itself corrupt, the rollback is refused with the same error and nothing is changed. Such a record does not block a new rollout, and the list does not show it.

### Deployment Stuck in DEPLOYING

New version instances aren't becoming healthy:

1. Check instance logs
2. Verify artifact is available in repository
3. Check for startup errors or configuration issues

### Rollback Failed

Rare, but if rollback gets stuck:

1. Check cluster quorum: `aether status`
2. Check KV-Store consistency

## Implementation Details

Deployments are coordinated by the leader node via Rabia consensus. All state is stored in the KV-Store:

- `deploy/{deploymentId}` -- Deployment state
- `version-routing/{groupId}:{artifactId}` -- Traffic routing configuration

The `version-routing` value is not used to give either version a share of traffic: internal calls use the version the caller names, and app HTTP serves the local version or forwards (see [What a rollout does to traffic](#what-a-rollout-does-to-traffic)).

See [Management API Reference](../reference/management-api.md#deployments) for complete API documentation.
