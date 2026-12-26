# Node Process Operations

Operator reference for the `aether-node` process itself — how it starts, how it stops, and what its
exit code tells a supervisor (systemd, Docker, Kubernetes) about what happened. This is distinct from
the cluster-level DRAIN shutdown in [Management API](management-api.md#post-apiv1nodesshutdownid)
(`POST /api/v1/nodes/shutdown/{id}`), which asks a node to self-drain over the membership channel and
falls back to a container-manager grace-terminate reap if the node never exits on its own. The page
below covers what happens *inside* the process once a stop signal — from either path, or a direct
`SIGTERM`/`Ctrl+C` — reaches its JVM shutdown hook.

## Exit codes

| Code | Meaning | Where |
|------|---------|-------|
| `0` | Clean exit — `node.stop()` completed within the shutdown bound. | `Main#shutdownNode` |
| `1` | Fatal startup failure — a boot-time gate refused to proceed. Causes: `AETHER_CLUSTER_NAME` unset, the container's `aether.cluster` label disagreeing with the configured cluster name, `AETHER_INSECURE_DEV_MODE=true` combined with real operator TLS certificates, or `node.start()` itself failing. The log line immediately before exit names the specific cause. | `Main#exitWithError`, `Main#verifyClusterLabelConsistency`, `Main#enforceClusterNamePresent` |
| `2` | Drain-completed self-exit — the membership v2 drain procedure (spec §8.2) ran its sequence to completion (stop accepting new app-layer work, quiesce in-flight requests, emit SWIM `LEAVE`) and halts the process itself once done. This is a **normal**, expected exit for a node that was told to drain, not a failure. | `AetherNode#aetherNode` (default `jvmExit` callback), `DrainProcedure` |
| `3` | Shutdown did not complete within the bound (see below) — the process was killed while still trying to stop. | `Main#shutdownNode` |
| `65` | Configuration refused (#2052) — a config file was GIVEN with `--config=` and is missing, not a regular file, unparseable, or fails validation. The node does NOT boot on defaults. A `FATAL: refusing to start: …` line naming the file and the cause goes to the log AND to stderr. With no `--config=` at all the node still boots on defaults (deliberate: forge, tests, bare `java -jar`). | `Main#refuseConfig` (via `Main#resolveConfig`) |
| `69` | Cloud integration refused (#2058) — the node config HAS a `[cloud]` section and the integration it names cannot be created: missing provider credentials, an unknown provider, or an invalid provider setting. The node does NOT boot without it (it used to log one line and run with no provisioning, replacement or scaling until the first incident). A `FATAL: refusing to start: the [cloud] section names provider '<p>' but its integration could not be created: …` line naming the provider, the cause and the `[cloud.credentials]` keys to add goes to the log AND to stderr. No `[cloud]` section at all is unchanged; a `docker` section is refused only when its provider rejects a `[backup] path` outside `/data` (TOML or `AETHER_BACKUP_PATH`; the named-volume rule, #1968), so a docker node can also exit 69 for that reason. | `Main#refuseCloudIntegration` (via `Main#resolveCloudIntegration`) |
| `70` | KV notification dispatcher or a voter-change listener failed (`EX_SOFTWARE`, #2648, #4775) — the thread that delivers this node's committed KV-Store changes to its own components hit a failure it cannot contain (an `Error` in a handler or in the delivery loop, or a replay called from where it would wait for itself), or a voter-change listener threw, on a core or a worker. The node holds committed state it can no longer deliver, so it stops instead of serving it: the store logs the failing handler, the notification, the sequence numbers and a thread dump, then the process logs `FATAL: this node's KV notification dispatcher or a voter-change listener failed …`, flushes the log (bounded by 5 s) and halts. No shutdown hook runs. Forge and Ember hosts stop only the affected node. A voter change is decided at the same slot on every core, so a listener that throws on every core at that slot stops the whole cluster. Consensus state is in memory only, so restarting the stopped cores does not bring it back; the way out is the KV backup: stop every remaining node, start fresh cores under new NodeIds with the same `[backup]` remote, and the leader restores the declared state (see [Backup & Recovery](../operators/runbooks/backup-recovery.md#restarting-a-whole-cluster--a-regular-start-then-the-restore)). | `Main#exitKvDispatcherFailed`, `KVStore` dispatcher |
| `75` | Restored consensus state could not be persisted (`EX_TEMPFAIL`, #1516) — the node restored or adopted a peer's consensus state, and the persist of that state failed. Consensus state is in memory, so this is `KVStore.makeSnapshot` failing (an encode error, or an out-of-memory while encoding a large store on a resyncing node), not a disk fault. It never activated on state it did not persist: it stayed `JOINING`, `start()` did not resolve, and `/health/ready` stayed not-ready. After the failure had persisted for 120 s the process logs `FATAL: this node restored consensus state but could not persist it …` naming the cause and halts itself. The fence is permanent within the process, so the 120 s is a chosen bound for the operator, not a recovery window. Only a production `Main` launch arms it; Forge and Ember hosts own their nodes. Kept by ruling C-RHa-2 on #4115 and deleted with the re-persist fence in RHc. | `Main#exitConsensusStatePersistFailed`, `OwnRestoreWatchdog` |
| `78` | Identity refused (`EX_CONFIG`, #1558) — the running cluster already knows this NodeId under a different boot token, so it treats this process as a second process claiming a retired identity and refuses it. The process logs `FATAL: this node's identity <id> was refused by the cluster` and halts itself. See [Control state recovery](../operators/durable-control-recovery.md). | `SwimAssembly#exitRefusedIdentity` (via `BootTokens#onSelfRefused`) |

A supervisor should treat these codes as follows:

- `1`: do not restart with the same configuration. It will fail identically.
- `65`: do not restart with the same configuration. It fails identically; fix or replace the file named in the `FATAL` line
  (the image entrypoint and the cloud-init unit always pass `--config=`, so a Docker or cloud node whose baked or rendered config
  is broken lands here). Exclude it from automatic restart-on-failure policies (for example systemd `RestartPreventExitStatus=65`).
- `69`: do not restart with the same configuration. It fails identically; add the credentials named in the `FATAL` line to the
  source's `node_config` (`[source.<name>.node_config.cloud.credentials]`) and re-provision. Required `[cloud.credentials]` keys per provider:
  `hetzner` `api_token`; `aws` `access_key_id`, `secret_access_key`, `region`; `gcp` `project_id`, `service_account_email`, `private_key_pem`,
  `zone`; `azure` `tenant_id`, `client_id`, `client_secret`, `subscription_id`, `resource_group`, `location`. The bootstrap overlay renders the source's `node_config` `[cloud.credentials]`, its region/zone/location and, for hetzner, its `credentials` (#2059), and the bootstrap validate phase refuses a source missing any of them, naming the key. A node that still refuses to start with 69 therefore has credentials the operator never supplied (hand-written `node_config`, or a source stored before #2059): add them under `[source.<name>.node_config.cloud.credentials]` and re-provision.
  Exclude 69 from automatic restart-on-failure policies (for example systemd `RestartPreventExitStatus=69`).
- `2`: a normal drain-completed exit. The node has left the cluster. Bring capacity back as a **new node
  under a fresh NodeId**, never by restarting under the drained NodeId: identity removal is terminal.
- `3`: the process was killed while still trying to stop, or ran out of heap. Check the thread dump or the heap dump
  first, then replace the node as for `70`.
- `70`: **replace the node under a fresh NodeId; do not restart it under the same one.** A new process draws a new boot
  token, and peers that saw the old one refuse it, after which it exits `78`. Alert on the code and keep the FATAL line
  and the thread dump before it: they name the handler that failed, and a defect that stopped one node can stop the next
  on the same input.
- `75`: **replace the node under a fresh NodeId,** for the same reason as `70`. There is no storage to repair: the failure
  is the in-memory snapshot of the restored state (an encode error or an out-of-memory). If replacements fail the same
  way, give the nodes more heap; keep the FATAL line that names the cause.
- `78`: **do NOT restart under the same identity.** A restart draws a new boot token and is refused
  again for as long as any running peer remembers the old one. Replace the node with a new one under a
  fresh NodeId. With every process of the old cluster stopped no peer remembers the old tokens, but a
  same-NodeId start is still not a supported restart mode (see
  [durable-control-recovery](../operators/durable-control-recovery.md)). Automatic restart-on-failure policies (`Restart=on-failure`, Docker `restart: on-failure`,
  Kubernetes `restartPolicy: OnFailure`/`Always`) would loop on this code: exclude `78`, for example with
  systemd `RestartPreventExitStatus=78`.

The unit that bootstrap installs has `Restart=no`, so after any of these codes the node stays down, and it keeps its
NodeId in the unit's environment file: do not start it again by hand. Replacement is made by the cluster where the
provider supports it, and by the operator otherwise
([deployment recovery](../operators/deployment-recovery.md), section 3).

Codes `2` and `3` used to collide (both were `2`) before #838 review round 1 separated them; see the
halt-not-exit note below for why the collision mattered beyond naming.

## Shutdown bound (#749, #750, #838)

`Main#shutdownNode` runs from the JVM shutdown hook (registered via
`Runtime.getRuntime().addShutdownHook`, so it fires on `SIGTERM` and on `Ctrl+C`) and calls
`node.stop()`, then waits up to **30 seconds** (`Main#SHUTDOWN_TIMEOUT`) via `Promise#await(TimeSpan)`.

- If `node.stop()` settles within 30s: its result is logged (a failure result is logged at ERROR but
  is **not** itself a non-zero exit — the process still exits `0`, since the shutdown sequence itself
  ran to completion). `[design intent — unverified]`
- If it has **not** settled within 30s: the process logs an ERROR naming the timeout, dumps every live
  thread (name, state, lock, full stack, including virtual threads — via
  `HotSpotDiagnosticMXBean#dumpThreads`) at ERROR level, flushes the log4j2 context synchronously, and
  calls `Runtime.getRuntime().halt(3)`.
  `[verified: core/src/test/java/org/pragmatica/lang/PromiseAllOfCarrierStarvationTest.java` — proves the
  underlying bounded-timeout mechanism `Main#shutdownNode` relies on holds under carrier saturation;
  `[verified: aether/node/src/test/java/org/pragmatica/aether/MainShutdownTest.java]` — pins that the
  expiry path flushes logs before halting, with its own exit code, via an injected seam; the real 30s
  wall-clock wait itself is `[design intent — unverified]`, not covered by an end-to-end test]`.

**Why `Runtime.getRuntime().halt(3)` and not `System.exit(3)`:** `System.exit()` runs the JVM's own
shutdown-hook machinery — but this code already runs *from inside* a shutdown hook, on the thread that
`Shutdown.runHooks()` uses to run every hook to completion. `System.exit()`'s `Shutdown.exit()` blocks
waiting for that same thread's hook-running lock, so the hook thread joins itself and the process
hangs — proven by driving this exact call and observing the process survive past two minutes,
ignoring `SIGTERM`, until a `SIGKILL`. `Runtime.getRuntime().halt(int)` stops the JVM immediately
without running the shutdown-hook machinery at all, the same mechanism the membership v2 drain
procedure already uses for its own self-exit (code `2`, above) — at the cost of running no further
hooks and flushing no log appenders on its own, both of which `Main#shutdownNode` therefore does
explicitly, synchronously, immediately before the halt call.

**Why 30 seconds:** the bound is not a free-standing number. It is the node's declared worst-case stop
(`AetherNode#STOP_BUDGET`, 28 s: the backup flush and the reap behind it beside the quorum leave, the deployment wiring close and the sealer flush, then the config feed
release, the HTTP listeners beside each other, the shared resource scope, the cluster node and the KV store close,
each at its own bound) plus a 2 s margin (`Main#SHUTDOWN_MARGIN`), and `StopBudgetTest` pins that sum to at most the
30 s envelope operators size their orchestrator grace period to. Ember's per-node stop bound derives from the same
budget. The envelope is still short enough that a container orchestrator's own stop/restart grace period is
violated loudly — an ERROR log, a full thread dump, and exit `3` — rather than the previous behavior,
an unbounded hook that could park forever with no signal to the operator at all.

**What the thread dump does and does not tell you:** it is the raw material for diagnosing *which*
call inside `node.stop()` blocked. As of this writing that question is explicitly **open** — #749's
root-cause investigation established that the hang mechanism exists (virtual-thread carrier
starvation could make even a `.timeout()`-guarded operation fail to fire, which #749/#750's fix
addresses at the `Promise` layer) but did not identify a specific blocking call inside
`AetherNode#stop()` from a real occurrence. The dump is the mechanism that will eventually answer that
from a live incident, not a diagnosis already reached here.

## Encrypted DHT storage and the backup remote (O-1219-ENC-B)

- **Boot refusal.** A node with an instance encrypted over a DHT tier (or `streams_encrypted` with the DHT enabled) and
  no `[backup]` with a non-blank `remote` does not start: construction fails with `EncryptedDhtRequiresBackup`, naming
  the instance. Fix: set `[backup] enabled = true` with a `path` and a `remote`
  ([configuration](configuration.md)), or turn encryption off for that instance before it holds data.
- **Waiting for a remote backup.** After formation, an encrypted DHT namespace opens only once the leader has pushed a
  backup capture holding its encryption marker to the remote. Until then the node stays not-ready and the
  `dht-admission` readiness component is DOWN, its detail naming the instance and, from the first failed attempt, the
  reason, for example `artifacts (waiting: encryption-marker check deferred: encrypted namespace 'artifacts-blocks' is
  not yet in a remote backup; ...)`. The log carries an INFO line per attempt for the first 65 s, then the
  `STORAGE_DHT_MARKER_UNVERIFIED` degrade, with a WARN line every twelfth attempt.
- **What to do.** On a first boot, wait: the window is the backup debounce plus one push, plus the wait for the next
  retry of the marker check (backoff up to 5 s). If the status persists, check that the leader can reach the
  `[backup] remote` and that the remote accepts fast-forward pushes. Once pushes have failed for 60 s the leader logs
  `BACKUP_PUSH_FAILING` (WARN); it is a log line, not a cluster event, so look in the current leader's log. The
  namespace opens on the next attempt after a push lands; no restart is needed.
- Covered means only that a push to the remote holding the marker capture completed. It does not mean that backup can
  be restored.

## Related

- [#749](https://github.com/pragmaticalabs/pragmatica/issues/749) — shutdown hook had no bound at all.
- [#750](https://github.com/pragmaticalabs/pragmatica/issues/750) — `Promise#timeout()`'s own delayed-failure
  task shared a carrier pool it could be starved out of, which the bound above depends on.
- [#838](https://github.com/pragmaticalabs/pragmatica/pull/838) — review round 1 found the original fix's
  `System.exit(2)` deadlocked from inside the shutdown hook, and that it collided with drain's own exit
  code `2`; this page's exit-code table and halt-vs-exit explanation reflect that round's fixes.
- [Management API — Node shutdown](management-api.md#post-apiv1nodesshutdownid) — the cluster-coordinated
  DRAIN path, distinct from the local JVM shutdown hook this page describes.
