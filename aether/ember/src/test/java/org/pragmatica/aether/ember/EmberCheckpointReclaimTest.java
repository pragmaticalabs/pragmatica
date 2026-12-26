// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StorageFactory;
import org.pragmatica.aether.node.StreamEntityLogSubstrate;
import org.pragmatica.aether.resource.entity.EntityLogSubstrate;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.stream.EvictionListener;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.segment.SegmentIndex;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Retry;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.StorageInstance;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.aether.node.StreamEntityLogSubstrate.CheckpointReclaim.checkpointReclaim;

/// NT-63 (streams PR-3c, spec 6.4 item 1): checkpoint reclaim on the DHT tier, not a refcount. Three nodes on the production node
/// construction, the DHT at replication 3, write quorum 2 (not `FULL`, so anti-entropy runs). Each writer is a
/// [StreamEntityLogSubstrate] over its node's own `streams` storage instance, KV store and consensus applier.
///
/// Node A writes block `B0`; node B, the successor, writes `B1` and deletes `B0` while the third replica C is cut off (alive, its DHT
/// engine intact, its channels open). `B0` must leave the DHT engines B's remove reached, C must still hold its stale copy before the
/// anti-entropy round, and after C reconnects and anti-entropy has run no engine holds a live `B0` and neither B's nor C's storage reads it
/// (no resurrection). A's own memory and disk copy is node-private, which B's delete cannot reach (the measured leak, L-12): it is printed,
/// not asserted away. The identity clause: byte-identical snapshots in two partitions, with and without a lineage, are different blocks.
///
/// Arm b (#4496): a replica C is cut off, the survivors delete `B0` and the majority removes C (#4434), and the connection returns while C's
/// process still runs with its stale `B0`. C halts; no survivor holds or reads `B0` at any observation from the delete on. Outside the arm:
/// an anti-entropy round between C and a survivor (the test does not control or observe one, and which side pulls first is a race); a return
/// after `tombstone_retention` (1 h by default), when the tombstone is gone (a DHT-level limit); `FULL` replication.
@PortBudget
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EmberCheckpointReclaimTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan SAVE_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long LEADER_BUDGET_MS = 90_000L;
    private static final long REPLICATION_BUDGET_MS = 30_000L;
    private static final long DELETE_BUDGET_MS = 30_000L;
    /// A replica's owner-epoch fence refused the first save 7 s after start, while the writer's owner-epoch view still lagged (CI
    /// ember-shard-1 at 0882379463): every node's DHT writes must be accepted before the first save on a cluster.
    private static final long WRITES_ACCEPTED_BUDGET_MS = 30_000L;
    /// Three anti-entropy intervals (30 s each) and margin.
    private static final long ANTI_ENTROPY_BUDGET_MS = 150_000L;
    /// The survivors declared a silenced replica Dead after about 26 s in the v-2516 probe, and removal follows; the budget is generous.
    private static final long REMOVAL_BUDGET_MS = 300_000L;
    /// Between two observations of the survivors while the removed replica's connection is back.
    private static final long SAMPLE_PAUSE_MS = 10L;
    private static final long OWNERSHIP_BUDGET_MS = 30_000L;
    private static final String KEYSPACE = "reclaim";
    private static final String DHT_PREFIX = "stream-segments/";
    private static final StreamEntityLogSubstrate.CheckpointReclaim RECLAIM = checkpointReclaim(TimeSpan.timeSpan(1).seconds(),
                                                                                                Retry.retry()
                                                                                                     .attempts(5)
                                                                                                     .strategy(BackoffStrategy.fixed()
                                                                                                                              .interval(TimeSpan.timeSpan(1)
                                                                                                                                                .seconds())));

    /// Static, so it lives as long as the class and the cluster it shares across tests. JUnit deletes an instance `@TempDir` when each
    /// test method ends, under `PER_CLASS` too (#2538).
    @TempDir
    static Path dataDir;

    private EmberCluster cluster;
    private int generation;
    private Path clusterDir;

    /// One cluster for both tests, started inside the first test that runs: the port budget is per test ([PortBudget]).
    private EmberCluster cluster() {
        if (cluster == null) {
            cluster = EmberTestPorts.startedCluster(PORTS, this::threeNodes, START_BOUND);
            awaitCondition("a leader is elected", LEADER_BUDGET_MS, () -> cluster.currentLeader().isPresent());
            awaitCoreOwnershipCommitted(cluster.allNodes());
            awaitWritesAccepted(cluster.allNodes());
        } else {
            assertTheDataDirOutlivesTheTest();
        }

        return cluster;
    }

    /// The shared cluster's data dir must live as long as the cluster (#2538): a dir deleted under a running node fail-stops its WAL at
    /// the next file it creates, and every assertion here still passes.
    private void assertTheDataDirOutlivesTheTest() {
        assertThat(clusterDir).as("the running cluster's data dir").isDirectory();
    }

    /// A DHT put is stamped with the writer's applied owner epoch and refused by replicas that hold a newer one (#2535), so a save issued
    /// while the core ownership record is still changing fails "refused by owner-epoch fences" (#3067: the first save landed 12 ms after the
    /// provisional mint and 38 ms before the incarnation commit rewrote the record). Probes cannot gate this: they pass before the record
    /// exists. The record is final once every node has applied the cluster incarnation, whose commit rewrites the provisional record, and
    /// holds a non-zero core record.
    private static void awaitCoreOwnershipCommitted(List<AetherNode> nodes) {
        awaitCondition("every node applied the committed incarnation and the core ownership record", OWNERSHIP_BUDGET_MS, () -> nodes.stream().allMatch(EmberCheckpointReclaimTest::coreOwnershipCommitted));
    }

    private static boolean coreOwnershipCommitted(AetherNode node) {
        var incarnation = node.kvStore().getTyped(ClusterIncarnationKey.clusterIncarnationKey(), ClusterIncarnationValue.class);
        var ownership = node.kvStore().getTyped(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey("core"), DhtPartitionOwnershipValue.class);

        return incarnation.isPresent() && ownership.isPresent();
    }

    /// Puts a small probe block through each node's `streams` storage until the write is accepted. A probe is not a checkpoint: no
    /// pointer names it, and its unique content makes it a block no assertion looks up (each names `B0` or a block a pointer names).
    private void awaitWritesAccepted(List<AetherNode> nodes) {
        var accepted = new LinkedHashSet<String>();
        var attempts = new int[1];

        awaitCondition("every node's DHT writes are accepted", WRITES_ACCEPTED_BUDGET_MS, () -> {
            attempts[0]++;
            nodes.stream()
                 .filter(node -> !accepted.contains(node.self().id()))
                 .filter(node -> probeAccepted(node, attempts[0]))
                 .forEach(node -> accepted.add(node.self().id()));

            return accepted.size() == nodes.size();
        });
        System.out.printf("NT-63 cluster %d: every node's DHT writes accepted after %d probe attempt(s)%n", generation, attempts[0]);
    }

    private boolean probeAccepted(AetherNode node, int attempt) {
        var probe = bytes("NT-63 write probe, cluster " + generation + ", " + node.self().id() + ", attempt " + attempt);

        return streams(node).put(probe).await(SAVE_BOUND).isSuccess();
    }

    @AfterAll
    void stopCluster() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
            assertTheDataDirOutlivesTheTest();
        }
    }

    @Test
    @Order(1)
    @Timeout(300)
    void identicalSnapshots_inTwoPartitions_areDifferentBlocks() {
        var writer = cluster().allNodes().getFirst();
        var substrate = substrateOf(writer);
        var bytes = bytes("the same snapshot");
        var lineage = bytes("the same lineage");

        save(substrate, 10, 4L, bytes, Option.none());
        save(substrate, 11, 4L, bytes, Option.none());
        save(substrate, 12, 4L, bytes, Option.some(lineage));
        save(substrate, 13, 4L, bytes, Option.some(lineage));

        assertThat(pointed(writer, 10)).as("an empty-lineage frame: two partitions, two blocks").isNotEqualTo(pointed(writer, 11));
        assertThat(pointed(writer, 12)).as("a lineage frame: two partitions, two blocks").isNotEqualTo(pointed(writer, 13));
    }

    @Test
    @Order(2)
    @Timeout(600)
    void theSuccessorDeletesTheDisplacedBlock_fromTheDht_andAReconnectedReplicaDoesNotResurrectIt() {
        var leader = cluster().currentLeader().or("none");
        var nodes = cluster().allNodes();
        var cutOff = nodes.stream().filter(node -> !node.self().id().equals(leader)).findFirst().orElseThrow();
        var writers = nodes.stream().filter(node -> node != cutOff).toList();
        var nodeA = writers.get(0);
        var nodeB = writers.get(1);

        save(substrateOf(nodeA), 0, 10L, bytes("written by A at 10"), Option.none());
        var b0 = pointed(nodeA, 0);
        var key = dhtKey(b0);

        awaitCondition("B's KV names B0", REPLICATION_BUDGET_MS, () -> pointedIfAny(nodeB, 0).filter(b0::equals).isPresent());
        awaitCondition("control: B0 is live on every replica's DHT engine", REPLICATION_BUDGET_MS, () -> nodes.stream().allMatch(node -> holdsLive(node, key)));

        var cutAt = System.currentTimeMillis();

        cutOff.blackhole(true);
        try {
            save(substrateOf(nodeB), 0, 20L, bytes("written by B at 20"), Option.none());
            var b1 = pointed(nodeB, 0);

            assertThat(b1).as("control: B's pointer names a new block").isNotEqualTo(b0);
            awaitCondition("B0 leaves the DHT engines B's remove reached (A and B)", DELETE_BUDGET_MS, () -> writers.stream().noneMatch(node -> holdsLive(node, key)));
            assertThat(holdsLive(cutOff, key)).as("control: the cut-off replica still holds the stale B0 before the anti-entropy round").isTrue();
        } finally {
            cutOff.blackhole(false);
        }
        System.out.printf("NT-63 replica %s cut off for %d ms%n", cutOff.self().id(), System.currentTimeMillis() - cutAt);

        awaitCondition("after the reconnect and anti-entropy, no engine holds a live B0", ANTI_ENTROPY_BUDGET_MS, () -> nodes.stream().noneMatch(node -> holdsLive(node, key)));
        System.out.printf("NT-63 the cut-off replica's engine entry for B0 after anti-entropy: %s%n",
                          entry(cutOff, key).map(found -> found.tombstone() ? "tombstone" : "live").or("absent"));

        assertThat(readable(nodeB, b0)).as("B's storage does not read B0").isFalse();
        assertThat(readable(cutOff, b0)).as("the reconnected replica's storage does not read B0 (no resurrection)").isFalse();
        System.out.printf("NT-63 L-12: A's node-private copy of B0 readable through A's storage: %s%n", readable(nodeA, b0));
        assertThat(nodes).as("control: the block the pointer names is readable through every node").allSatisfy(node -> assertThat(readable(node, pointed(nodeB, 0))).isTrue());
    }

    @Test
    @Order(3)
    @Timeout(900)
    void aReplicaRemovedWhileCutOff_thatReturns_halts_andNothingResurrectsTheDeletedBlock() {
        startAFreshCluster();
        var nodes = cluster().allNodes();

        disableAutoHeal(nodes);
        var leader = cluster().currentLeader().or("none");
        var cutOff = nodes.stream().filter(node -> !node.self().id().equals(leader)).findFirst().orElseThrow();
        var survivors = nodes.stream().filter(node -> node != cutOff).toList();
        var successor = survivors.getFirst();

        // The replica to be cut off writes B0, so no survivor has a node-private copy of it.
        save(substrateOf(cutOff), 1, 10L, bytes("written by the removed replica at 10"), Option.none());
        var b0 = pointed(cutOff, 1);
        var key = dhtKey(b0);

        awaitCondition("the successor's KV names B0", REPLICATION_BUDGET_MS, () -> pointedIfAny(successor, 1).filter(b0::equals).isPresent());
        awaitCondition("control: B0 is live on every replica's DHT engine", REPLICATION_BUDGET_MS, () -> nodes.stream().allMatch(node -> holdsLive(node, key)));

        var cutAt = System.currentTimeMillis();

        cutOff.blackhole(true);
        try {
            save(substrateOf(successor), 1, 20L, bytes("written by the successor at 20"), Option.none());

            assertThat(pointed(successor, 1)).as("control: the successor's pointer names a new block").isNotEqualTo(b0);
            awaitCondition("B0 leaves the survivors' DHT engines", DELETE_BUDGET_MS, () -> survivors.stream().noneMatch(node -> holdsLive(node, key)));
            awaitCondition("the survivors remove the cut-off replica", REMOVAL_BUDGET_MS, () -> survivors.stream().allMatch(node -> hasRemoved(node, cutOff)));
            System.out.printf("NT-63 arm b: replica %s removed %d ms after the cut%n", cutOff.self().id(), System.currentTimeMillis() - cutAt);
            assertThat(holdsLive(cutOff, key)).as("precondition: the removed replica still holds the stale B0 as its connection returns").isTrue();
            assertThat(cluster().exitCodeOf(cutOff.self().id())).as("precondition: the removed replica's process still runs").isEqualTo(Option.none());
            assertAbsent(survivors, b0, "before the connection returns");
        } finally {
            cutOff.blackhole(false);
        }

        observeReturn(survivors, cutOff, b0);
        // Refused as an identity, which the replica can learn only over the returned connection.
        assertThat(cluster().exitCodeOf(cutOff.self().id())).as("the removed replica halted on what the returned connection told it")
                  .isEqualTo(Option.some(AetherNode.EXIT_IDENTITY_REFUSED));
        assertAbsent(survivors, b0, "after the halt");
        assertThat(survivors).as("control: the block the pointer names is readable through every survivor")
                  .allSatisfy(node -> assertThat(readable(node, pointed(successor, 1))).isTrue());
    }

    /// Observes the survivors from the moment the connection is back until the removed replica has halted AND a survivor anti-entropy round
    /// has run since. The round is proven by a probe written straight into one survivor's DHT engine, past replication: only a round carries
    /// it to the other. The test does not control or observe a round between the removed replica and a survivor; which side pulls first is
    /// a race.
    private void observeReturn(List<AetherNode> survivors, AetherNode removed, BlockId deleted) {
        var returnedAt = System.currentTimeMillis();
        var probeKey = bytes("t4496 anti-entropy probe " + returnedAt);
        var haltedAfter = Option.<Long>none();
        var roundAfter = Option.<Long>none();
        var observations = 0;
        var observationsBeforeHalt = 0;

        plantOn(survivors.getFirst(), probeKey);
        while (haltedAfter.isEmpty() || roundAfter.isEmpty()) {
            var elapsed = System.currentTimeMillis() - returnedAt;

            assertThat(elapsed).as("the removed replica halts (halted after: %s) and a survivor round runs (after: %s)", haltedAfter, roundAfter)
                      .isLessThan(ANTI_ENTROPY_BUDGET_MS);
            assertAbsent(survivors, deleted, "+" + elapsed + " ms after the connection returned");
            observations++;
            if (haltedAfter.isEmpty()) {
                observationsBeforeHalt++;
                haltedAfter = cluster().exitCodeOf(removed.self().id()).map(_ -> elapsed);
            }

            if (roundAfter.isEmpty() && holdsLive(survivors.getLast(), probeKey)) {
                roundAfter = Option.some(elapsed);
            }

            pause(SAMPLE_PAUSE_MS);
        }

        System.out.printf("NT-63 arm b: halt observed %s ms after the return (%d observations up to it), survivor anti-entropy round seen after %s ms, %d observations in all%n",
                          haltedAfter.or(-1L),
                          observationsBeforeHalt,
                          roundAfter.or(-1L),
                          observations);
    }

    private static void assertAbsent(List<AetherNode> survivors, BlockId deleted, String when) {
        var key = dhtKey(deleted);

        assertThat(survivors).allSatisfy(node -> {
            assertThat(holdsLive(node, key)).as("%s holds a live B0 %s", node.self().id(), when).isFalse();
            assertThat(readable(node, deleted)).as("%s reads B0 %s", node.self().id(), when).isFalse();
        });
    }

    /// Writes `key` into `node`'s engine alone. The engine refuses a write stamped below the current owner epoch, so the probe takes the
    /// stamp of a block `node` has just written the ordinary way.
    private static void plantOn(AetherNode node, byte[] key) {
        var written = streams(node).put(bytes("t4496 epoch carrier for " + node.self().id())).await(SAVE_BOUND);
        var stamp = written.option()
                           .flatMap(id -> entry(node, dhtKey(id)))
                           .or(() -> {
                               throw new AssertionError("no engine entry to take the owner epoch from on " + node.self().id());
                           });

        node.dhtNode().onPresent(dht -> dht.storage()
                                           .putVersioned(key,
                                                         key,
                                                         WriteVersion.writeVersion(new HlcTimestamp(1L, node.self()), node.self()),
                                                         stamp.epochIncarnation(),
                                                         stamp.epochTerm(),
                                                         stamp.epochCounter())
                                           .await());
        assertThat(holdsLive(node, key)).as("control: the probe is on %s", node.self().id()).isTrue();
    }

    /// The majority has removed `node`: its committed record on `viewer` is DEPARTED and it is out of `viewer`'s DHT ring.
    private static boolean hasRemoved(AetherNode viewer, AetherNode node) {
        var departed = viewer.kvStore()
                             .getTyped(NodeRecordKey.nodeRecordKey(node.self()), NodeRecordValue.class)
                             .filter(record -> record.phase() == NodePhase.DEPARTED)
                             .isPresent();

        return departed && viewer.dhtNode()
                                 .map(dht -> !dht.ring().nodes().contains(node.self()))
                                 .or(false);
    }

    /// Stops the current cluster and advances the generation, so that the next start builds a fresh one.
    private void startAFreshCluster() {
        stopCluster();
        cluster = null;
        generation++;
    }

    /// With auto-heal on, the leader provisions a replacement core for the removed replica, which would change the DHT ring under the
    /// assertions. Arm b is about the tombstone, so its cluster runs with auto-heal off, through the consensus-backed switch, and every node
    /// must read it off before the cut. The toggle is retried within the replication budget while the leader refuses it as CONFLICT (the
    /// cluster's configuration seed is still settling, #2939) or INACTIVE (its topology manager has not activated, #4244), and while no node
    /// is leader; the leader is re-resolved on each attempt.
    private static void disableAutoHeal(List<AetherNode> nodes) {
        assertThat(AutoHealToggle.disable(() -> AutoHealToggle.disableOnCurrentLeader(nodes, "NT-63 arm b"), SAVE_BOUND, REPLICATION_BUDGET_MS)).as("auto-heal is disabled for arm b's cluster")
                                                                                                                  .isEqualTo(AutoHealToggle.DISABLED);
        awaitCondition("every node reads auto-heal disabled", REPLICATION_BUDGET_MS, () -> nodes.stream().allMatch(EmberCheckpointReclaimTest::autoHealDisabled));
    }

    private static boolean autoHealDisabled(AetherNode node) {
        return node.clusterTopologyManager()
                   .map(ctm -> !ctm.isAutoHealEnabled())
                   .or(false);
    }

    private EmberCluster threeNodes(int basePort) {
        var built = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "ckptreclaim");

        clusterDir = dataDir.resolve("cluster-" + generation);
        built.withDataBaseDir(clusterDir);
        built.withDhtReplication(DHTConfig.DEFAULT);

        return built;
    }

    private static EntityLogSubstrate substrateOf(AetherNode node) {
        return StreamEntityLogSubstrate.streamEntityLogSubstrate(node.streamPartitionManager(),
                                                                 (_, _) -> new StreamPartitionManager.ReplicaCatchupSource.CatchupView(0, true),
                                                                 null,
                                                                 new SegmentIndex(),
                                                                 EvictionListener.NOOP,
                                                                 streams(node),
                                                                 node.kvStore(),
                                                                 commands -> node.<Object>apply(commands),
                                                                 RECLAIM);
    }

    private static StorageInstance streams(AetherNode node) {
        return node.storageSetups().get(StorageFactory.STREAMS_NAME).instance();
    }

    private static void save(EntityLogSubstrate substrate, int partition, long through, byte[] snapshot, Option<byte[]> lineage) {
        assertThat(substrate.saveCheckpoint(KEYSPACE, partition, through, snapshot, lineage, substrate.cutGeneration(KEYSPACE, partition)).await(SAVE_BOUND).fold(Cause::message, _ -> "saved"))
            .as("the save of partition " + partition + " at " + through + " resolves")
            .isEqualTo("saved");
    }

    private static BlockId pointed(AetherNode node, int partition) {
        return pointedIfAny(node, partition).or(() -> {
            throw new AssertionError("no checkpoint pointer for partition " + partition + " on " + node.self().id());
        });
    }

    private static Option<BlockId> pointedIfAny(AetherNode node, int partition) {
        return node.kvStore()
                   .getTyped(EntityCheckpointKey.entityCheckpointKey(KEYSPACE, partition), EntityFoldCheckpointValue.class)
                   .flatMap(pointer -> BlockId.fromHex(pointer.blockIdHex()).option());
    }

    private static boolean readable(AetherNode node, BlockId id) {
        return streams(node).get(id).await(SAVE_BOUND).fold(_ -> false, Option::isPresent);
    }

    private static byte[] dhtKey(BlockId id) {
        return (DHT_PREFIX + id.hexString()).getBytes(StandardCharsets.UTF_8);
    }

    private static Option<DHTMessage.KeyValue> entry(AetherNode node, byte[] key) {
        return node.dhtNode()
                   .flatMap(dht -> dht.storage().getEntry(key).await().or(Option.none()));
    }

    private static boolean holdsLive(AetherNode node, byte[] key) {
        return entry(node, key).filter(found -> !found.tombstone()).isPresent();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void awaitCondition(String what, long budgetMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + budgetMs;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }

            try {
                // Poll interval of the bounded await: the loop exits on the condition, not on elapsed time.
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for: " + what, e);
            }
        }

        throw new AssertionError("not within " + budgetMs + "ms: " + what);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
