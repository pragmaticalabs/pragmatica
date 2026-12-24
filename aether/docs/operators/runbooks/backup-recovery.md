# Backup & Recovery Runbook

## Overview

With `[backup] enabled = true` and a `path`, the **leader** keeps a git backup of the cluster's
**declared state** — every `ClusterStateKey` in the KV store: blueprints, slice targets, stream
configs, API keys, cluster config, schema versions, communities, operator settings, and the cluster's
lineage and incarnation (#1532). It lives in the repository `<path>/kv-backup` on branch `kv-backup`, as
one readable document (`kv-backup.txt`, one entry per line), and is pushed to `[backup] remote` as a
fast-forward — never forced.

- **When it is written:** on change. A change to a backed-up key marks the backup dirty; it is flushed
  after 500 ms of quiet and at most 5 s after the first change, and an incarnation change is flushed at
  once. Runtime state (placements, partition owners, leases, node registrations) is never backed up
  `[mechanism: sealed AetherKey = ClusterStateKey | RuntimeKey; BackupKeyClassificationTest]`.
- **RPO:** changes made after the last successful push; the flush delay is up to about 5.5 s (see the
  [backup RPO](../../reference/configuration.md#backup-configuration)). A graceful stop flushes before it completes (bounded by 10 s; a failed
  or overrunning flush raises `backup-stop-flush-failed` and the stop proceeds); a crash does not (#1569). **The window can orphan acked
  stream records:** a stream created inside it is missing from the restored state, so the restart gives it a new incarnation and the old
  life (WAL directory `<stream>@<incarnation>` and any sealed segments) is left unread. Nothing deletes it; the node raises
  `storage-stream-wal-orphaned` for each such life, naming the stream, both incarnations and the sealed-segment count. **Keep it: that is the safe default.** There is **no CLI or API verb** that releases a kept life and no recovery procedure for
  its records exists yet (#1569). The only manual remedy is to delete `<walPath of the streams storage instance>/<stream>@<orphan incarnation>`,
  which permanently destroys that life's unsealed acknowledged records; do it only if they are knowingly abandoned, and never touch the
  directory of the committed incarnation (the warning names both). The life's sealed segments have no supported removal and stay, so the
  warning repeats on every boot while it has sealed segments, until storage-identity adoption (#1569). With the remote unreachable, commits queue in the
  leader's local repository, so they also depend on that node's disk surviving; `BACKUP_PUSH_FAILING`
  fires after 60 s of lag.
- **Consensus itself is in memory** on every node. There is no per-node consensus snapshot any more (the
  old `state.toml` path was removed by #1533); the KV backup is the only thing a whole-cluster restart
  restores from.

> **Production prerequisite.** A multi-core production cluster should configure `[backup]` with a `remote`
> before it takes traffic: after a total core loss (see
> [No-majority partition](incident-response.md#no-majority-partition--every-core-halted)) the backup is the
> only recovery source for declared state, and without a remote it needs the old leader's disk. How to
> configure it and check that it is pushing: [deployment](deployment.md#production-prerequisite-backup-with-a-remote).

## Restarting a whole cluster — a regular start, then the restore

A whole-cluster restart is a **regular cluster start with a fresh set of core nodes** (new NodeIds, the
same cluster configuration and the same `[backup]` remote), followed by the restore. Restarting the same
NodeIds with empty state is not a supported restart mode (#1543).

1. Stop every node.
2. Start the fresh cores with `[backup] restore = "auto"` (the default). Genesis forms exactly as on a
   first start.
3. The leader decides once, and commits the decision (`Backup restore decision: …` in the log):
   - **RESTORED** — the backup head is applied, then the incarnation moves past every incarnation the
     backup history records for the lineage `[verified: ApiKeyFullRestartForgeTest — fresh cores
     restore, the minted key is accepted on every node, the incarnation rises]`;
   - **FRESH** — the backup is empty, or `restore = "fresh"`;
   - **SKIPPED_EXISTING_STATE** — the KV already holds cluster state (a running cluster is never restored
     over);
   - **DISABLED** — the deciding leader has no `[backup]`.
4. Until the decision commits, every backup-enabled node **refuses writes to cluster state**
   (`RestorePending`, retryable), so nothing seeds over the restore `[verified:
   EmberKvBackupRestoreTest]`. Runtime work (DHT partition ownership, membership) proceeds.
5. Placement is **rebuilt, not restored**: slices from the restored slice targets are deployed onto the
   fresh nodes, streams from the restored stream configs get owners among them, and the worker
   communities re-form `[verified: ApiKeyFullRestartForgeTest — the restored slice is ACTIVE on the fresh
   nodes only; every stream owner is a fresh node]`. An in-flight rolling update is resumed as after a
   leader failover (the split resumes once both versions are ACTIVE on the new nodes); promote, rollback
   and complete work on it `[verified: DeploymentRestoreReloadTest, unit level]`.

**Check the API keys after a restore.** A restore brings keys back as they were backed up, so check the key
list afterwards (`aether cluster list-keys`) and revoke again any key that was revoked after that backup. If
no stored ADMIN key is valid, see [below](#when-no-stored-admin-key-is-valid).

**What the restore changes on the way in** (the only normalisation, in `BackupRestoreCoordinator.normalised`):

| Entry | Restored as | Why |
|---|---|---|
| Community ACTIVE / DEGRADED | FORMING | those states observed the old cluster's members |
| Deployment outcome IN_PROGRESS | not restored | it names an apply that died with the old cluster |
| Schema version MIGRATING | PENDING | the database survives, the migration lock does not; PENDING re-runs the migration's check |
| Entity checkpoint pointer | **not restored** (interim) | its offsets belong to the old cluster's log; see below |
| Stream cursor whose consumer group is not in the backup | **not restored** | no group can admit it, so installed it would stop the restore; raises `backup-restore-orphan-cursor-dropped` (INFO) naming the cursor, and that consumer position is lost |

**Data-plane limits — what a whole-cluster restart does NOT bring back:**
- **Entity state restarts empty.** The backup keeps entity checkpoint pointers, but a restore withholds
  them and raises `BACKUP_RESTORE_ENTITY_CHECKPOINTS_DROPPED` naming each partition: the pointer carries
  no incarnation, and seeding a fresh log from it could skip new records `[verified:
  BackupRestoreCoordinatorTest#aBackedUpEntityCheckpoint_isNotRestored_andTheWithholdingIsWarned]`.
- **Acked stream records survive a whole-cluster restart only with `[backup]` configured and restored,
  and only onto the same NodeIds and volumes; in the supported restart (fresh NodeIds) they are not
  recovered.** Why: a stream's log lives in a directory named by the stream's incarnation
  (`<stream>@<incarnation>`, under the node's own directory), the incarnation is minted when the stream is
  created and held only in the cluster state, and consensus is in memory. Without `[backup]` the restarted
  cluster starts with no stream and creates it again with a new incarnation, so the old log is never
  looked up; with `[backup]` the restore brings the stream's configuration back with the same
  incarnation, but fresh NodeIds have fresh directories (storage-identity adoption, #1569, is not in this
  release). Either way the records are **not recovered: the files remain on the old volumes, unread.**
  `[verified: StreamCrashDurabilityTest — same node ids and volumes, backup restored: 50 of 50 events recovered;
  its tripwire, no backup: 0 recovered, the old WAL still on disk]`
  `[unverified: the fresh-NodeId case is read from the code and the storage-identity spec, not run]`
  `[unverified: whether a fresh cluster re-reads sealed segments that survive in a remote storage tier —
  their index lived in the old nodes' metadata snapshots; not tested]`
- DHT artifact caches are node-local and re-fetch from the artifact repository.

**When the restore cannot read the backup, or the backup holds a value it may not install** (remote unreachable, head undecodable, value inadmissible): the cluster stays up
and GATED — no fresh boot, no crash loop. A `BACKUP_RESTORE_BLOCKED` warning names the remote, the step that failed and the
exits; the restore retries with backoff capped at 60 s, and a new warning follows whenever the step or the marker state changes (the exception: a failure that lands after a committed decision other than `IN_PROGRESS` is logged at debug and raises no warning). The
steps it can name: `source unreachable` (preparing the local repository or fetching the backup ref), `ref unresolved`,
`backup vanished` (the source holds no backup branch), `commit unreadable` (`git show` of the commit failed: a missing
object and a git failure look the same here), `document undecodable`, `value inadmissible` (see below), `history unreadable` (the backup history reachable
from the ref) and `incarnation missing`. The warning does not predict whether a retry or a fix at the source will clear
the block: the restore cannot tell whether a missing or undecodable object can be repaired at the source. Which exits it
names depends on one fact only, whether the restore has committed its `IN_PROGRESS` marker:

**`value inadmissible`**: the document decodes, but holds at least one value that is no legal state, for example a stream
definition with no partitions. The warning names each such entry as `key: reason`. Every read by the restore, a resumed one
included, judges the whole document before it submits anything. With no marker, nothing is installed and no marker is
committed; a backup head that holds only legal values is restored by a later retry. Under a committed marker, that pass
submits nothing more, and chunks an earlier leader installed stay. The marker pins the commit, so fixing the branch head
does not help a marked restore: use the cold start below, even though the warning also names a retry. This check covers
the values' legality only; other refusals can still stop a restore between chunks (`backup-restore-rejected`)
`[verified: BackupRestoreCoordinatorTest.ColdRestorePartitionMetaTest; one process, not a multi-node cluster]`.

- **No marker** (the warning says "No restore marker is committed"): the restore has not started. Fix what the failed step
  names; the next retry reads the source again. Or restart with `[backup] restore = "fresh"` to skip the restore and abandon
  the backup `[verified: BackupRestoreCoordinatorTest.Blocked, EmberKvBackupRestoreTest]`. When the failed step is `document undecodable`, `restore = "fresh"` on the old remote is not enough: follow the six steps in *Backups across releases*.
- **Marker committed** (the warning says "A restore of commit <sha> is in progress"): that commit is pinned. `restore =
  "fresh"` on a restart does NOT abandon it, on some of the nodes while others keep running, because the marker is cluster state and a resumed restore
  never reads `restore` again `[verified: BackupRestoreCoordinatorTest.Blocked
  aBlockedResume_ignoresRestoreFresh_andNamesBothExits]`. The restore resumes on a retry once what the failed step names is
  readable again at the source `[verified: BackupRestoreCoordinatorTest.Blocked
  aBlockedMarkedRestore_finishes_onceTheSourceIsReadableAgain]`. If it cannot be repaired there, the exit is the cold start below.
- **The cold start** (the exit when what the failed step names cannot be repaired at the source): stop ALL nodes, then start them with `restore = "fresh"`. This discards the
  partly restored state and is a whole-cluster outage. A full stop leaves an empty store, and a new coordinator over it with
  `fresh` decides FRESH and opens the gate `[verified: BackupRestoreCoordinatorTest.Blocked
  aColdStart_fromAMarkedBlockedState_withRestoreFresh_decidesFresh_andOpensTheGate]` `[unverified: a real three-node stop and
  restart is not exercised by a test; that the marker does not survive a full stop is read from code (consensus persistence is
  in-memory)]`. The backup branch still holds its old head, so the new cluster's first backup meets it and is GATED until
  `aether backup declare-genesis` (see the `restore = "fresh"` paragraph below). An abandon mechanism is planned (#3305).

**Hazard — restoring the same backup into two live clusters.** Each restore mints a new incarnation id
(#1529 part 2), so two clusters restored from the same head at the same time reach the same lineage and
incarnation under different incarnation ids. The backup refuses to let either one replace the other's head:
whichever cluster finds the other's head raises `BACKUP_FORKED`, naming both incarnation ids, and backs up
nothing from then on; a push race is settled by git's fast-forward check, and the loser ends FORKED.
`[verified: KvBackupServiceTest.Fork]` **Detection is on the second writer only:** `BACKUP_FORKED` on a
cluster means another live cluster with the same lineage and incarnation owns the backup head; that other
cluster shows NOTHING and keeps backing up. The FORKED cluster's state is not being backed up. Resolve it
on the FORKED cluster in one of three ways:

| Resolution | Consequence |
|---|---|
| Point its `[backup]` at a **different** `path` / `remote`, and restart it | Both clusters back up, each to its own remote. The FORKED cluster's new remote starts with its own history. |
| Run `aether backup declare-genesis` on it | A **takeover**: it moves to a new incarnation (and incarnation id) of the SAME lineage, and its state replaces the other cluster's head. The other cluster then stops backing up — for good — and raises `BACKUP_HEAD_AHEAD` after 30 s, saying the head is at a higher incarnation it will never pass `[verified: KvBackupServiceTest.Fork]`. Do this only for the cluster whose state should continue, and then stop the other one or re-point it. |
| Stop it | Nothing changes for the other cluster, which keeps backing up. |

**`restore = "fresh"` against an existing backup** starts a new lineage, and its backup is then GATED
(`BACKUP_GATED`) until `aether backup declare-genesis` makes it the head; the old lineage stays in git
history. This holds for a head this release can DECODE. A head it cannot decode (a backup written by another
release, see *Backups across releases*) is not GATED: its backup status is `HEAD_UNREADABLE` (`BACKUP_REMOTE_UNREADABLE`),
nothing is flushed, and `aether backup declare-genesis` is refused (`HeadUnreadable`).

**No `[backup] remote`:** the restore reads only the local repository of whichever node leads the cold
start, which may be older than another node's. A startup `BACKUP_RESTORE_SOURCE_LOCAL` warning says so.
`[unverified: picking the newest head across nodes is not implemented — configure a remote]`

**Every core should carry the same `[backup]` section.** Mixed configurations are unsupported: a leader
without `[backup]` commits DISABLED, which opens the restore gate on the others.

**Replacements carry it too (#1968).** A core that auto-heal replaces is rendered from the committed cluster configuration, so
put `[backup]` in the source's `node_config` (`[source.<name>.node_config.backup]`): seeds and replacements then boot with the same
section. The renderer also provides the directory the repository needs: a container node gets the host directory
`/opt/aether/backups` (owned by the in-container `aether` user) bind-mounted at `[backup] path`, so the repository outlives the
container; a JVM node gets `path` created on the host before it starts. A **Docker** node has no node TOML of its own: its
`[backup]` is the four variables `AETHER_BACKUP_ENABLED`, `AETHER_BACKUP_PATH`, `AETHER_BACKUP_REMOTE` and `AETHER_BACKUP_RESTORE`,
which the Docker provider hands to every replacement from the leader's EFFECTIVE `[backup]` (its TOML or its environment, whichever it
runs on), together with a per-node volume for the repository (mounted at `/data` when `path` is under it, else at `path`).
`[verified: MainEffectiveBackupTest, DockerComputeProviderTest]`

**Every way a node is started carries it.** The CLI's own first-start command (`aether cluster bootstrap`) gives a cloud or SSH
node the same host directory (`/opt/aether/backups`, bind-mounted at `[backup] path`; a JVM node gets `path` created) and the
Docker provisioner hands a Docker source's `[source.<name>.node_config.backup]` to the nodes it starts.
`[verified: BootstrapPhaseDeployCloudSshRestartTest, BootstrapPhaseDeploySshSourceTest, ProviderResolverTest]`
Without the mount a container node cannot write its repository at all (the image has no writable `/var/aether`).

**Precedence: the environment beats the TOML, key by key.** `AETHER_BACKUP_ENABLED/PATH/REMOTE/RESTORE` each override the same
`[backup]` key; a blank variable counts as unset (it cannot clear a TOML value). A stale variable in a node's process environment
therefore silently beats a deliberate TOML change, so the node logs one WARN line per key at startup when the environment value
differs from the TOML value (the key and both sources, never the values: a remote can carry a credential).
`[verified: ConfigLoaderBackupEnvTest]`

**Bind-mount ownership.** For a cloud or SSH container node the renderer creates the host directory `/opt/aether/backups` owned by uid 1000
(the in-container `aether` user) before `docker run`. If you create or change that directory yourself, it must stay writable by uid 1000: a repository
the node cannot write backs up nothing (`BACKUP_COMMIT_FAILED`). For a **Docker** source the repository must be under `/data`
(validated at load, see `bootstrap-config.md`): the named volume is owned by uid 1000 only there.

**The dead node's volume is kept on purpose.** A Docker replacement mounts `<container name>-backup`; the node that died keeps its
own volume, and nothing removes it (old volumes are meant to be reattached, which belongs to the #1569 storage adoption, not this
change). The repository on the backup REMOTE, not the node's local copy, is what a restore reads. To reclaim a volume you are sure
you will not need: `docker volume rm <dead-node-container-name>-backup` (it refuses while a container still mounts it). A cloud host's
`/opt/aether/backups` goes with the VM.

**A leader without `[backup]` over a committed backup is loud, not silent.** If this node becomes leader with no `[backup]` while the
cluster's committed state says the backup is in use (a committed restore decision other than DISABLED, or a committed cluster
configuration that enables it), it keeps the committed setting, commits nothing, and raises `BACKUP_CONFIG_MISSING` (CRITICAL,
once per leadership term). It raises `BACKUP_CONFIG_RESTORED` (INFO, only after the warning) when it stops leading. It does not
refuse the decision: that would hold the restore gate closed and refuse every cluster-state write for as long as the node leads.
Fix it by restarting the node with the cluster's `[backup]`, or by moving leadership to a node that has it.

**Whether the cluster has a remote is one committed setting (#2981).** The leader commits it from its own `[backup]`: over no setting it
writes what it has, over `NO_REMOTE` a leader with a remote writes `REMOTE`, and over `REMOTE` nobody writes. A first leader that lacks
the remote by mistake therefore records `NO_REMOTE` until a node with the remote leads. Every node whose own `[backup]` differs logs
`BACKUP_REMOTE_SETTING_DIFFERS` once per leadership `[verified: BackupRemoteRegistrarTest]`.
Once the cluster is recorded as having a remote, this version has no command that turns it off; a cluster whose remote was removed on purpose keeps the warning.
The setting is not part of a backup, so a cold start of the whole cluster clears it, and the first leader afterwards commits its own `[backup]` again.
Restarting some of the nodes while the others keep the cluster running does not clear it.

## When no stored ADMIN key is valid

The leader creates the bootstrap admin key only when it finds no record of it and no `ADMIN` key record. A stored
record is final while the cluster has it: a key that was revoked or has expired stays so, and no new bootstrap admin
key is created beside it. The cluster has the record only while it keeps running or restores a backup that holds it.
After a whole-cluster restart that brings no record back, the leader creates the key again, and because the key is
derived from the cluster secret it is **the same key, valid as `ADMIN` again**, unless the cluster secret was changed.
A restore of a backup taken before the revocation brings the key back as valid too
(see [Check the API keys after a restore](#restarting-a-whole-cluster--a-regular-start-then-the-restore)).

When the stored records include no valid `ADMIN` key, a node logs one `WARN` that names the way back. It logs it the
first time it becomes leader after its start, not at the moment of the revocation:

1. Declare a key with role ADMIN in the configuration file of **every node**, workers included:

   ```toml
   [app-http.api-keys.my-admin-key-value]
   name = "recovery-admin"
   roles = ["service"]
   authorization_role = "ADMIN"
   ```

2. Bring every node up with that file. A node id never returns, so this is not a restart in place:
   - with a valid key of role OPERATOR, stored or from the configuration files: replace the nodes one at a time, the
     leader last. For each one, call `POST /api/v1/nodes/replace/<node-id>` with the body
     `{"replacement": "<fresh id>"}`, then start the new node yourself under that id with the new file (see
     [deployment](deployment.md)). Do not leave the body out: a node that the leader provisions does not get the file you
     edited. The cluster keeps its quorum;
   - without one: restart the whole cluster [as above](#restarting-a-whole-cluster--a-regular-start-then-the-restore).
     The replacement call itself takes role OPERATOR, so there is no key to start it with.
3. Create a stored ADMIN key with it (`POST /api/v1/cluster/keys`) and check that it works. The declared key stays
   valid on every node that has it in its file, so take it out of the files at the next replacement of the nodes.

**While only some nodes have the entry, the key is refused at times (`401 Invalid API key`), depending on which node
owns the request.** This is not a wrong key: each node checks the key against its own file. The refusing node logs a
`WARN` with the sending node and the request id, at most one per sending node per minute, with a count of the rest.
To find the key id, first set the log level of `org.pragmatica.aether.audit` to DEBUG on the sending node (it is WARN
by default), then take the request id of the next `WARN` and look for it in the sending node's `MGMT_ACCESS` lines.
Raising the level does not bring back the line of a request that was already refused. A key that no node knows is refused by the node that
receives the request, before any forward: this `WARN` appears only for a key that the receiving node accepts and the
owning node does not.

`[verified: EmberConfigAdminKeyRecoveryTest on three core nodes: the whole-cluster restart, and replacement one at a time
by new nodes that have the entry. The call with a replacement id and starting that node by hand: read from the code, not
run. Workers: from the code only]`

## Storage metadata snapshots — a separate mechanism, per node, per storage instance

Each storage instance (`artifacts`, `content`, `streams`, …) also keeps its OWN metadata snapshots
under `[storage.<instance>] snapshot_path`: `snapshot-<epoch>.dat` files plus a one-line pointer
file `LATEST` naming the current one (`DefaultSnapshotManager`, `integrations/storage`). These are
not consensus state and are not covered by `[backup]`; the WAL truncation of the `streams` instance
is bounded by the refs in the latest snapshot on disk (#1345).

**How they are written (#1353):** the snapshot goes to `snapshot.partial`, is fsynced
(`FileChannel.force(true)`) and renamed over `snapshot-<epoch>.dat` in one atomic rename
(`FileOps.moveAtomic`); `LATEST` is written the same way via `LATEST.partial`. So a write that
stops part-way — disk full, process killed — leaves the previous snapshot and the previous `LATEST`
intact and removes its partial
(`SnapshotDurableWriteTest#forceSnapshot_latestWriteInterrupted_previousSnapshotStillRestores`,
`#forceSnapshot_snapshotWriteInterrupted_leavesNoTornFileUnderAnyName`). Snapshot writes are
serialised (`forceSnapshot()` holds a lock; the tick and the HTTP `POST …/snapshot` route can call
it at once), so one writer owns the partial names at a time
(`#forceSnapshot_concurrentCallers_leaveOnlyCompleteCorrectlyNamedFiles`). Before #1353 both files
were truncated in place, and a torn `LATEST` restored NOTHING although a complete snapshot sat
beside it. `[unverified: power loss — the rename's directory entry is not fsynced; the pinned property is
torn-file behaviour.]`

**How they are read at boot:** the file `LATEST` names is tried first. If it is missing, torn or
fails its content-hash check, the retained snapshots are tried newest-first and the first complete
one is restored, at WARN:

    Snapshot <dir>/snapshot-000042.dat named by LATEST is unreadable; restored another retained
    snapshot snapshot-000041.dat (epoch=41) instead. Metadata recorded only in the unreadable
    file is lost unless a WAL replays it. See docs/operators/runbooks/backup-recovery.md

A torn snapshot is never restored. If something is on disk — a `LATEST` file, or any
`snapshot-*.dat` — and none of it restores, the node REFUSES to boot (#1013): `createAll` fails with

    Failed to create storage '<instance>': Storage '<instance>' has a metadata snapshot that does not
    restore, readiness not signalled: Snapshot <dir>/snapshot-000042.dat named by LATEST is
    unreadable and none of the 0 other retained snapshot(s) restores; refusing to start with EMPTY
    metadata. See docs/operators/runbooks/backup-recovery.md

and the instance's readiness gate never leaves `LOADING_SNAPSHOT`. Only a directory holding neither
`LATEST` nor a snapshot file (or no directory at all) boots with empty metadata, as a first boot
does; a directory that exists but cannot be listed refuses too, since absence cannot be established
from a failed read. Before #1013 every one of these booted read-ready on empty metadata with at most
a WARN, and replayed the WAL as if the metadata had never existed.

**Operator action on the refusal:** the boot names the file. Restore the snapshot directory from a
backup of the volume, or — if the metadata is genuinely expendable (a `content` or `artifacts`
instance whose blocks can be re-fetched) — stop the node, move the unreadable `snapshot-*.dat` files
and `LATEST` out of the directory, and start it: an empty directory is a first boot. For the
`streams` instance the refs in the snapshot are how sealed segments are indexed at boot
(`SegmentIndex.rebuildFromRefs`); started empty, the segments on disk are not indexed, so treat the
refusal as data loss until the file is recovered.

**Operator action on the fallback WARN (an older snapshot restored):**
1. Nothing is required for the node to run: the next snapshot write repoints `LATEST` at a fresh
   complete file. The read path does not rewrite `LATEST` and does not delete the unreadable file.
2. Keep the unreadable file until you have decided whether the mutations between the two epochs
   matter; it is the only evidence of what was lost. For the `streams` instance, segment refs that
   existed only in the torn snapshot are unreachable until it is repaired; the WAL replays whatever
   it still holds, and a WAL that starts above the restored watermark is accepted as reclaimed
   history with its own WARN (#1258; with #1345 truncation reads the snapshot through this same
   fallback, so truncation and recovery agree on which file is current).
3. To remove it by hand: stop the node, delete the named `snapshot-<epoch>.dat`, start the node.
   Never edit `LATEST` while the node runs — it is rewritten on every snapshot.
4. Recurring WARNs after a clean shutdown mean the disk is tearing completed writes; check the
   volume before trusting any snapshot on it.

## Enabling Backups

### Configuration (aether.toml)

```toml
[backup]
enabled = true
path = "/data/backups"
remote = "git@backups.example.com:ops/cluster-a-kv.git"
restore = "auto"
```

| Field | Default | Description |
|-------|---------|-------------|
| `enabled` | `false` | Enable the KV backup and the restore. Also requires a non-blank `path`. |
| `path` | env-dependent | Directory holding the backup repository `<path>/kv-backup` |
| `remote` | `""` | Git remote the leader pushes to (fast-forward only). Strongly recommended: without it a restore reads only the deciding leader's local repository |
| `restore` | `"auto"` | What a cold start does with the backup: `auto` restores the head (or starts fresh when it is empty); `fresh` ignores it |

**Default paths by environment:** LOCAL `./aether-backups`, DOCKER `/data/backups`, KUBERNETES
`/var/aether/backups`.

Git never prompts: https credential prompts are disabled (`GIT_TERMINAL_PROMPT=0`) and ssh runs in batch
mode; a remote that needs credentials the process does not hold fails, and the backup reports
`BACKUP_PUSH_FAILING` (push) or `BACKUP_RESTORE_BLOCKED` (restore).

## Backups across releases

A backup written by rc4 is not restorable into rc5 (#3310). The rc5 release changed the wire layout of records of an rc4 backup (the stream
configuration of every stream, the system stream `system:cluster-events:1.0.0` included, which an rc4 backup always holds; and the auto-heal
state, which it holds only when auto-heal was configured),
and rc5 carries no decoder for the rc4 layout: this is a flag day, pre-GA, with no bridge. Under `[backup] restore = "auto"` an rc5 cluster
started over an rc4 backup does not restore and does not start fresh on its own: it raises `backup-restore-blocked` at the step
`document undecodable`, and writes to cluster state stay refused.

What the operator sees: the warning includes the failed step and the undecodable lines; the sentence below (verbatim) comes before the advice:

> The backup holds a record this release cannot decode; a backup written by an incompatible release (a backup written by rc4 read by rc5 is one) is one known cause, a damaged backup is another.

The release that wrote the backup is not identified by the node; the sentence names two known causes, not a diagnosis.

The exit abandons the rc4 backup, and the cluster starts empty (no state, keys or blueprints from the rc4 site). Six steps, in this order:

1. Stop every node.
2. Give the cluster a backup head it can read. Which setting to change depends on whether `[backup] remote` is set:
   - **`remote` is set:** change `remote` to a new, empty repository, or rename the backup branch (`kv-backup`) in that remote (the old commits stay in its git history). Changing only `path` does NOT help: with a remote configured the head is read from the remote, and `path` only moves the local queue repository (`KvBackupService.readHead` `:745-748`; the repository is `<path>/kv-backup`, `ClusterBootstrapAssembly:340-343`) `[verified: EmberArtifactFlagDayRestoreTest, new remote and renamed branch]`.
   - **No `remote`:** the head is the LOCAL repository of whichever node leads (`KvBackupService.readHead` `:745-748`, `readLocalHead` `:764`), and any node can lead. Change `path` to a new, empty directory on EVERY node, or move the `kv-backup` branch aside in every node's `<path>/kv-backup`. Doing it on some nodes only leaves the old head on the others `[unverified: no-remote; not run on a cluster, code read only]`.
3. Start the nodes with `[backup] restore = "fresh"`.
4. Re-apply blueprints and config. The backup is change-triggered, so the first flush follows the first cluster-state write.
5. Confirm the first flush writes: the new repository's head commit exists.
6. After the new backup is confirmed, set `[backup] restore` back to `auto` and restart. `restore` is read on every cold start that finds no cluster state (`BackupRestoreCoordinator.route` `:541-554`): a node that still says `fresh` skips the restore and starts empty instead of reading the new backup, and its own backup is then GATED (`BACKUP_GATED`) against the head of the previous lineage until `aether backup declare-genesis`. A cluster that already holds state ignores `restore` (`EXISTING_STATE`), so forgetting this step shows only at the next cold start `[unverified: not run; code read of route()]`.

Starting with `restore = "fresh"` against the OLD remote, without step 2, is not an exit. The cluster opens its gate, but the backup stays
`HEAD_UNREADABLE` (`BACKUP_REMOTE_UNREADABLE`): the flush refuses to write over a head it cannot decode, and `aether backup declare-genesis`
is refused (`HeadUnreadable`), so nothing is backed up until step 2 is done. A fixed build that decodes rc4 backups is not
offered for this case. One control run restored a backup written by rc5 into the same rc5 build; nothing more is shown.

## Warnings

| Code | Meaning | Operator action |
|------|---------|-----------------|
| `BACKUP_GATED` | The head belongs to another lineage | Restore it, or `aether backup declare-genesis` to make this cluster the head |
| `BACKUP_FORKED` | Another cluster (a different incarnation id) holds the head at this cluster's own lineage and incarnation (two clusters restored from the same backup) | Retire one cluster; run `aether backup declare-genesis` on the one whose state continues |
| `backup-restore-blocked` (cluster event, CRITICAL) | A cold start cannot read the backup, or the backup holds a value it may not install; cluster-state writes stay refused until that is resolved (#1533). The warning names the failed step | No marker committed (the warning says "No restore marker is committed"): fix what the failed step names (the next retry reads the source again), or restart with `[backup] restore = "fresh"` to abandon the backup (for `document undecodable`, with a new or moved-aside backup repository: *Backups across releases*, steps 1-6). Marker committed and refused (the warning says "was refused at key"): the cold-start advice below does not apply; see `backup-restore-rejected`. Marker committed (the warning says "A restore of commit <sha> is in progress", "is pinned"): the restore resumes once what the failed step names is readable again at the source; if it cannot be repaired there, stop ALL nodes and cold-start with `restore = "fresh"` (discards the partly restored state). For `value inadmissible` the pinned commit does not change, so the cold start is the exit. A restart of some of the nodes while others keep running, with `fresh`, does not abandon a marked restore |
| `backup-restore-rejected` (cluster event, WARNING) | A restore of the backup was stopped: the applier refuses one backed-up entry the same way on every attempt, so this build's restore cannot get past it (#3303). The warning names the refusal kind and the key. The restore is not retried and cluster-state writes stay refused. The restore marker records the refused key; if the warning says it "does not record" the key, no record was written by that pass and the next leader's pass records it. A `backup-restore-blocked` raised earlier on the node is closed by `backup-restore-unblocked` first. Raised once per stopped pass, so once per leader tenure; it has no recovery event | Run a build that fixes the refusal: the restore resumes from the marker. It is not closed by an event; the next leader raises it again while the refusal stands. Today, the stopped restore ends on a build that fixes the cause. An explicit skip-restore exit, and the refusal of `restore = "fresh"` over a rejection record, are planned under #3305 and are not available in this release. Do not use `restore = "fresh"` for this case: it discards the backup the rejection record protects |
| `backup-restore-unblocked` (INFO) | The block ended: the backup was read and the restore decided, or the blocked node stopped leading or is stopping (a restart is a stop first), or the restore was read and stopped on a refusal (`backup-restore-rejected` follows) | None. A crash of the blocked node cannot raise it (see `backup-config-restored`); a leader that still cannot read the backup raises `backup-restore-blocked` again |
| `backup-config-missing` (cluster event, `OPERATOR_WARNING`) | This leader has no `[backup]` while the committed state says the backup is in use; nothing is backed up while it leads (#1968) | Restart it with the cluster's `[backup]` (or `AETHER_BACKUP_*`), or move leadership |
| `backup-config-restored` (INFO) | The leader that lacked `[backup]` no longer leads, or its node is stopping (graceful stop, drain, self-fence) | None; a new leader without `[backup]` raises the warning again. A crash (`kill -9`, power loss, OOM kill) cannot raise it: that node's `backup-config-missing` then stays the last event for the code, and only another node's event layer could close it, which the event design does not allow. Treat a `backup-config-missing` whose node is gone as closed |
| `BACKUP_HEAD_AHEAD` | The head of this lineage stayed ahead of this cluster for > 30 s; nothing is backed up meanwhile | If the warning names a **higher incarnation**, another cluster took over this lineage's backup (a `declare-genesis` or a later restore) and this cluster will never write again: stop it or point its `[backup]` elsewhere. At the **same** incarnation, a later revision of this cluster holds the head; it writes again once its revision passes the head's |
| `BACKUP_HEAD_REPLACED` | This cluster's state replaced a newer head | The replaced commit is in git history; inspect it |
| `BACKUP_REMOTE_UNREADABLE` | The head cannot be decoded; nothing is flushed and `declare-genesis` is refused (`HeadUnreadable`) | Repair the head, or move it aside / point `[backup]` at a new repository (*Backups across releases*, step 2) |
| `BACKUP_PUSH_FAILING` | Commits have not reached the remote for 60 s | Check remote, credentials, network |
| `BACKUP_COMMIT_FAILED` | The local repository cannot take a commit | Check disk, permissions, git |
| `BACKUP_RESTORE_BLOCKED` | A cold start cannot read the backup, or the backup holds a value it may not install; cluster-state writes are refused. The warning names the failed step | No marker: fix what the step names, or restart with `restore = "fresh"` (for `document undecodable`, with a new or moved-aside backup repository: *Backups across releases*). Marker committed: the restore resumes once what the failed step names is readable again at the remote; if it cannot be repaired there, the whole-cluster cold start is the exit (see above). For `value inadmissible` under a marker the pinned commit does not change, so the cold start is the exit |
| `BACKUP_RESTORE_SOURCE_LOCAL` | No remote: the restore reads one node's local repository | Configure `remote` |
| `BACKUP_REMOTE_SETTING_DIFFERS` | `[backup]` of this node and the setting committed for the cluster (`REMOTE` or `NO_REMOTE`) disagree on whether there is a remote. A leader with a remote turns `NO_REMOTE` into `REMOTE`; no leader turns `REMOTE` back (#2981) | Give every node the same `[backup] remote` and restart the node the warning came from |
| `BACKUP_RESTORE_ENTITY_CHECKPOINTS_DROPPED` | A restore withheld entity checkpoints; entity state restarts empty | None — this is the documented limit |
| `BACKUP_RECOVERED` | A failing backup is current again | — |

## Inspecting the backup

```bash
cd /data/backups/kv-backup
git log --oneline                  # "kv backup lineage=… incarnation=… revision=…" per commit
git show HEAD:kv-backup.txt        # header, then one "<base64 value> <key>" line per entry, sorted by key
```

Keys are readable, so `git diff` between two commits shows which entries changed.
