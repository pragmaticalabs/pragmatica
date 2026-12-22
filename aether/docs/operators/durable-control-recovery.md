# Control state recovery

Cores and workers run consensus in memory (owner ruling, session 28). There is no local vote
journal and no `cluster.consensus_path`: a node needs no control-storage path to boot, and the
shipped image and templates configure none. There is no per-node consensus snapshot (removed by
#1533): consensus state is lost when every core exits. A configured `[backup]` keeps a git repository
of the cluster's **declared** state (every `ClusterStateKey`: blueprints, slice targets, stream
configurations, API keys, cluster configuration and so on), pushed to `[backup] remote`; a whole-cluster
restart restores from that and from nothing else. See
[backup-recovery](runbooks/backup-recovery.md).

**Terminal removal is the identity model.** A node whose process dies does not return under the
same NodeId. Every process draws a random boot token at start and carries it on its SWIM
announcements and process evidence. A peer that already knows a NodeId treats a different token
for it as a different process: the known process is marked dead and the new one is refused.
`[mechanism: SwimProtocol retires an identity on a boot-token conflict]` — pinned on a single
protocol instance by `SwimBootTokenTest`, not yet exercised on a multi-node cluster.

A process that stays alive through a network partition keeps its token and heals as before
(higher SWIM incarnation, same token).

A refused process is told so (an explicit refusal answers its handshake and announcements), logs
`FATAL: this node's identity <id> was refused by the cluster`, and **exits with code 78**
(`EX_CONFIG`) — distinct from a completed drain's exit code 2, so orchestration can tell the two apart
by exit status alone.

**Recovery action:** replace a dead node with a new node under a fresh NodeId. Restarting a
container or VM under the old NodeId produces a process the running cluster refuses. Whole-cluster
restart is not an exception to the fresh-NodeId rule: with every process stopped no peer remembers
the old tokens, so a same-NodeId start can work mechanically, but it starts with empty state and is
not a supported restart mode (#1543). The supported path is a regular cluster start with a fresh set
of cores (new NodeIds, the same cluster configuration and `[backup]` remote) followed by the restore:
[backup-recovery](runbooks/backup-recovery.md#restarting-a-whole-cluster--a-regular-start-then-the-restore).
The exit-78 refusal above applies whenever any process of the old cluster, including a worker or
governor, is still running.

The node status `voterReconfiguration` field reports the installed voter epoch, a requested change,
and added voters still catching up (#1526). A voter change agreed at slot R governs from R+1; the
new roster decides as soon as a majority of it is live, so replacing a dead core has no write pause.
`GENESIS_PENDING` means a node is still agreeing the genesis roster. Genesis needs every configured
core: epoch 0 starts only when the view of authenticated cores has exactly the configured core count and
every member reported that view in two consecutive rounds (#1526). A consequence to plan for: a cold
restart with a core permanently lost never forms on its own. The waiting node logs a WARN every ten
rounds naming the configured cores not yet visible and the members not yet reporting.

**Recovery action:** start the missing configured cores. (This is the cold-start case: the cores that
are missing are missing, and the rest are waiting. If instead every core **halted** after a network cut that left
no group with a majority, none of them is waiting: use
[No-majority partition / every core halted](runbooks/incident-response.md#no-majority-partition--every-core-halted).)
A pending core never forgets a core it has
seen, so if a core it saw is lost for good, or more core candidates are visible than configured (the node
then refuses to choose and logs a WARN with the candidate set), nothing done while the pending cores keep
running clears it — not stopping the extra candidates, not stopping a retired core, not adding a
fresh-identity replacement `[verified: integrations/consensus/src/test/java/org/pragmatica/consensus/rabia/GenesisRecoveryActionsTest.java]`. STOP every pending core AND every worker or governor that connected to them, THEN start the cores; or start the cores under FRESH identities; or set `cluster.genesis_voters` to the intended roster and apply the same stop-all-then-start. Restarting the cores one at a time while any of them, or a connected worker or governor, keeps running does not work: that live peer recorded the old process's boot token and refuses the new one, which exits (#1545). Include the replacement when a core
is lost for good. `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberGenesisRecoveryTest.java]` `[unverified: stopping the connected workers/governors — follows from #1545, not measured]` A configured core that comes back after genesis joins as
an observer and is voted in through a Rabia §4 add.

**Cold restart after a replacement.** If a core was replaced through a §4 swap and the retired old core is
still running and visible when the whole cluster cold-restarts, the view holds more candidates than the
configured count: every node waits in `GENESIS_PENDING` with the EXCEEDS WARN. Recovery action: stop the
retired core, then STOP every pending core and every worker or governor connected to them, THEN start the
cores; or set `cluster.genesis_voters` to the intended roster and apply the same stop-all-then-start.
Stopping the retired core alone does not clear it `[verified: integrations/consensus/src/test/java/org/pragmatica/consensus/rabia/GenesisRecoveryActionsTest.java]`. `[verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberGenesisRecoveryTest.java]` `[unverified: stopping the connected workers/governors — follows from #1545, not measured]`

**Membership genesis alarm.** A `genesis-seat-unreachable` warning with subject `membership-genesis-epoch` or `membership-genesis-tokens` means membership genesis has not committed (it names the epoch, or the roster members with no boot token); recovery is the same stop-all-then-start genesis reset above `[design intent — unverified]`.

*Test-harness note (Ember only):* Ember gives the initial nodes a fixed `cluster.genesis_voters`. A
harness cold restart after swapping out an initial node therefore waits for that fixed roster (the
swapped-out node is part of it). Production renders no `cluster.genesis_voters` for replacements.
