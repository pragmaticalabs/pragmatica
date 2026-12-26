// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.pragmatica.aether.node.stream.ConsumerAssignmentWriter.CommittedAssignments;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.stream.EvictionListener;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore.CommitOutcome;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore.Cursor;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// Cluster-visible cursor composition (#488).
///
/// The resume offset is `max(local, cluster)` and the choice is load-bearing in BOTH directions, so
/// each direction is pinned separately:
///   - cluster ahead of local  → the failover case; another node consumed further and this node must
///     not replay from its own stale (or absent) local cursor.
///   - local ahead of cluster  → the same-node-restart case; the local cursor is newer than the last
///     consensus checkpoint, and taking the cluster value would silently redeliver processed events.
class ClusterCursorStoreTest {
    private static final String GROUP = "orders-onOrderEvent";
    private static final String STREAM = "orders";
    private static final int PARTITION = 2;
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId PEER = NodeId.nodeId("node-2").unwrap();
    private static final Epoch EPOCH = Epoch.epoch(0L, 1L, 1L);
    private static final Epoch NEXT_EPOCH = Epoch.epoch(0L, 1L, 2L);
    private static final AssignmentToken SELF_TOKEN = AssignmentToken.assignmentToken(SELF, EPOCH);
    private static final AssignmentToken PEER_TOKEN = AssignmentToken.assignmentToken(PEER, NEXT_EPOCH);
    private static final ConsumerAssignmentKey ASSIGNMENT_KEY = ConsumerAssignmentKey.consumerAssignmentKey(STREAM, PARTITION, GROUP);
    private static final StreamCursorCheckpointKey CHECKPOINT_KEY = StreamCursorCheckpointKey.streamCursorCheckpointKey(STREAM, PARTITION, GROUP);

    @Nested
    class ResumeOffsetSelection {

        @Test
        void resumeOffset_prefersCluster_whenClusterIsAhead() {
            assertThat(ClusterCursorStore.resumeOffset(Option.some(100L), Option.some(500L)))
                    .isEqualTo(Option.some(500L));
        }

        @Test
        void resumeOffset_prefersLocal_whenLocalIsAhead() {
            assertThat(ClusterCursorStore.resumeOffset(Option.some(900L), Option.some(500L)))
                    .describedAs("a local cursor newer than the last checkpoint must not be regressed")
                    .isEqualTo(Option.some(900L));
        }

        @Test
        void resumeOffset_usesLocal_whenClusterAbsent() {
            assertThat(ClusterCursorStore.resumeOffset(Option.some(42L), Option.none()))
                    .isEqualTo(Option.some(42L));
        }

        @Test
        void resumeOffset_usesCluster_whenLocalAbsent() {
            assertThat(ClusterCursorStore.resumeOffset(Option.none(), Option.some(42L)))
                    .describedAs("the node that takes over ownership has no local cursor at all")
                    .isEqualTo(Option.some(42L));
        }

        @Test
        void resumeOffset_isEmpty_whenNeitherRecorded() {
            assertThat(ClusterCursorStore.resumeOffset(Option.none(), Option.none()))
                    .describedAs("no cursor anywhere means create-from-earliest, not start-at-head")
                    .isEqualTo(Option.none());
        }

        @Test
        void resumeOffset_isStable_whenBothAgree() {
            assertThat(ClusterCursorStore.resumeOffset(Option.some(7L), Option.some(7L)))
                    .isEqualTo(Option.some(7L));
        }

        /// #1333: the epoch ranks FIRST. A rewind puts `(epoch', fromOffset)` into KV; the local cursor
        /// from before it is higher but older, and must lose — otherwise a node that crashed before
        /// applying the rewind would resurrect its stale-high cursor and replay nothing.
        @Test
        void resumeCursor_prefersTheRewoundClusterCursor_overAHigherLocalOneAtAnOlderEpoch() {
            var local = Cursor.cursor(900L, RewindEpoch.NONE);
            var cluster = Cursor.cursor(0L, RewindEpoch.rewindEpoch(0L, 1L, 1L));

            assertThat(ClusterCursorStore.resumeCursor(Option.some(local), Option.some(cluster)))
                    .isEqualTo(Option.some(cluster));
        }

        /// #1529 acceptance 3: the node-local cursor survives a cold restart on disk; the committed
        /// checkpoints come back from a backup that may predate it. A rewind minted in the new run must
        /// still win over that surviving cursor, however high its rewind epoch from the previous run.
        @Test
        void resumeCursor_prefersTheNewRunsRewind_overASurvivingLocalCursorFromBeforeAColdRestart() {
            var survivingLocal = Cursor.cursor(900L, RewindEpoch.rewindEpoch(1L, 3L, 4L));
            var newRunRewind = Cursor.cursor(0L, RewindEpoch.rewindEpoch(2L, 1L, 1L));

            assertThat(ClusterCursorStore.resumeCursor(Option.some(survivingLocal), Option.some(newRunRewind)))
                    .isEqualTo(Option.some(newRunRewind));
        }

        /// And in the other direction: a local cursor committed under the NEWER epoch (this node applied
        /// the rewind and progressed, the cluster checkpoint lags) is kept over a lower cluster cursor at
        /// that same epoch, and over a higher cluster cursor at an older one.
        @Test
        void resumeCursor_prefersTheLocalCursor_whenItsEpochIsNewerOrEqualAndItIsAhead() {
            var rewound = RewindEpoch.rewindEpoch(0L, 1L, 1L);

            assertThat(ClusterCursorStore.resumeCursor(Option.some(Cursor.cursor(5L, rewound)),
                                                       Option.some(Cursor.cursor(2L, rewound))))
                    .isEqualTo(Option.some(Cursor.cursor(5L, rewound)));
            assertThat(ClusterCursorStore.resumeCursor(Option.some(Cursor.cursor(5L, rewound)),
                                                       Option.some(Cursor.cursor(900L, RewindEpoch.NONE))))
                    .describedAs("a stale-epoch cluster cursor never outranks a rewound local one, however high")
                    .isEqualTo(Option.some(Cursor.cursor(5L, rewound)));
        }
    }

    @Nested
    class CommitFanout {

        @Test
        void commit_writesLocalStore_andProposesConsensusCheckpoint() {
            var localOffset = new AtomicReference<Long>();
            var proposed = new AtomicReference<KVCommand<AetherKey>>();
            var store = storeWith(recordingLocal(localOffset), _ -> Option.none(), commands -> capture(proposed, commands));

            store.commit(GROUP, STREAM, PARTITION, 314L, EPOCH).await();

            assertThat(localOffset.get()).isEqualTo(314L);
            assertThat(proposed.get())
                    .describedAs("the checkpoint must reach consensus, otherwise failover replays from 0")
                    .isInstanceOf(KVCommand.Put.class);
        }

        /// #1271: the checkpoint carries the token the applier's guard checks — this node at the epoch the
        /// consumer was admitted under.
        @Test
        void commit_writesCheckpointValue_carryingOffsetAndAssignmentToken() {
            var proposed = new AtomicReference<KVCommand<AetherKey>>();
            var store = storeWith(recordingLocal(new AtomicReference<>()), _ -> Option.none(), commands -> capture(proposed, commands));

            store.commit(GROUP, STREAM, PARTITION, 99L, EPOCH).await();

            assertThat(proposed.get()).isInstanceOfSatisfying(KVCommand.Put.class,
                                                              put -> assertThat((StreamCursorCheckpointValue) put.value())
                                                                      .extracting(StreamCursorCheckpointValue::committedOffset,
                                                                                  StreamCursorCheckpointValue::token)
                                                                      .containsExactly(99L, SELF_TOKEN));
        }

        /// #1873 (KIP-320): the owner epoch the consumer read under travels into the committed checkpoint, and a resume gets it
        /// back with the cursor, so the first read after a restart is validated by the partition's owner.
        @Test
        void commit_recordsTheOwnerEpoch_andTheResumeCursorCarriesItBack() {
            var proposed = new AtomicReference<KVCommand<AetherKey>>();
            var owner = Epoch.epoch(1L, 2L, 7L);
            var store = storeWith(recordingLocal(new AtomicReference<>()), _ -> Option.none(), commands -> capture(proposed, commands));

            store.commit(GROUP, STREAM, PARTITION, 99L, EPOCH, RewindEpoch.NONE, owner).await();

            assertThat(proposed.get()).isInstanceOfSatisfying(KVCommand.Put.class,
                                                              put -> assertThat(((StreamCursorCheckpointValue) put.value()).ownerEpoch()).isEqualTo(owner));
            assertThat(ClusterCursorStore.toCursor(StreamCursorCheckpointValue.streamCursorCheckpointValue(99L, SELF_TOKEN, RewindEpoch.NONE, owner)).ownerEpoch())
                    .isEqualTo(owner);
        }

        @Test
        void fetch_composesLocalAndClusterCursors() {
            var store = storeWith(fixedLocal(Option.some(10L)), _ -> Option.some(checkpoint(70L, SELF_TOKEN)), _ -> Promise.unitPromise());

            store.fetch(GROUP, STREAM, PARTITION, EPOCH)
                 .await()
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(offset -> assertThat(offset).isEqualTo(Option.some(70L)));
        }

        /// #3726 verification m11: `fetch(group, stream, partition)` (the unfenced pull API) keeps its LOCAL half. A commit that went LocalOnly leaves the
        /// local offset ahead of the committed one, and the fetch must return it; the cluster-ahead case above does not see the local half at all.
        @Test
        void fetchUnfenced_keepsTheLocalOffset_whenItIsAheadOfTheCommittedOne() {
            var store = storeWith(fixedLocal(Option.some(90L)), _ -> Option.some(checkpoint(70L, SELF_TOKEN)), _ -> Promise.unitPromise());

            assertThat(store.fetch(GROUP, STREAM, PARTITION).await()).isEqualTo(Result.success(Option.some(90L)));
        }

        /// The cluster half of the same unfenced fetch: a committed offset ahead of the local one wins.
        @Test
        void fetchUnfenced_takesTheCommittedOffset_whenItIsAheadOfTheLocalOne() {
            var store = storeWith(fixedLocal(Option.some(10L)), _ -> Option.some(checkpoint(70L, SELF_TOKEN)), _ -> Promise.unitPromise());

            assertThat(store.fetch(GROUP, STREAM, PARTITION).await()).isEqualTo(Result.success(Option.some(70L)));
        }

        /// #3726 verification m12: `fetchCursor` (the fenced resume) keeps its LOCAL half through the store, not only through the static `resumeCursor`. Local
        /// and cluster are at the same (absent) rewind epoch, local ahead, so the local cursor is the later one.
        @Test
        void fetchCursor_keepsTheLocalCursor_whenItIsAheadOfTheCommittedOne() {
            var store = storeWith(fixedLocal(Option.some(90L)), _ -> Option.some(checkpoint(70L, SELF_TOKEN)), _ -> Promise.unitPromise());

            assertThat(store.fetchCursor(GROUP, STREAM, PARTITION, EPOCH).await().map(cursor -> cursor.map(Cursor::offset)))
                    .isEqualTo(Result.success(Option.some(90L)));
            assertThat(store.fetch(GROUP, STREAM, PARTITION, EPOCH).await()).isEqualTo(Result.success(Option.some(90L)));
        }

        /// #1271: under an assignment, the local half of `max(local, cluster)` counts only when written
        /// under THAT assignment's epoch — a local cursor from an earlier tenure can be ahead of what the
        /// successor committed, and resuming from it would skip events.
        @Test
        void fetch_underAnAssignment_ignoresTheLocalCursorFromAnotherTenure() {
            var store = storeWith(tenureAwareLocal(900L), _ -> Option.some(checkpoint(70L, SELF_TOKEN)), _ -> Promise.unitPromise());

            store.fetch(GROUP, STREAM, PARTITION, EPOCH)
                 .await()
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(offset -> assertThat(offset).describedAs("the committed cursor, not the stale local 900")
                                                        .isEqualTo(Option.some(70L)));
        }

        @Test
        void commit_stillSucceedsLocally_whenConsensusProposalFails() {
            var localOffset = new AtomicReference<Long>();
            var store = storeWith(recordingLocal(localOffset), _ -> Option.none(), _ -> CheckpointRejected.INSTANCE.promise());

            store.commit(GROUP, STREAM, PARTITION, 5L, EPOCH)
                 .await()
                 .onFailure(cause -> Assertions.fail(cause.message()));

            assertThat(localOffset.get())
                    .describedAs("a consensus hiccup degrades the failover bound but must not fail the local checkpoint")
                    .isEqualTo(5L);
        }

        /// #654 round 2 / #1239: `commit(...)`'s own Promise settles successfully even though the
        /// consensus publish failed — its OUTCOME is how the runtime still learns that, since `onFailure`
        /// on `commit(...)` never fires for this case.
        @Test
        void commit_reportsLocalOnly_carryingTheCause_whenConsensusProposalFails() {
            var store = storeWith(recordingLocal(new AtomicReference<>()), _ -> Option.none(), _ -> CheckpointRejected.INSTANCE.promise());

            assertThat(store.commit(GROUP, STREAM, PARTITION, 5L, EPOCH).await())
                    .describedAs("the recovered failure travels on this commit's own outcome")
                    .isEqualTo(Result.success(CommitOutcome.localOnly(CheckpointRejected.INSTANCE)));
        }

        @Test
        void commit_reportsPersisted_whenTheCommittedCheckpointCarriesOurToken() {
            var store = storeWith(recordingLocal(new AtomicReference<>()),
                                  _ -> Option.some(checkpoint(5L, SELF_TOKEN)),
                                  _ -> Promise.unitPromise());

            assertThat(store.commit(GROUP, STREAM, PARTITION, 5L, EPOCH).await())
                    .isEqualTo(Result.success(CommitOutcome.persisted()));
        }

        /// #1239 (review claim P2): two overlapping commits for ONE key. A's publish fails LATE, B's
        /// succeeds EARLY. The per-key side map this replaces let B report A's cause (misattribution) or
        /// let B's success clear A's entry before A read it (loss). Each commit must carry only its own
        /// outcome.
        @Test
        void overlappingCommits_forOneKey_eachReportOnlyTheirOwnOutcome() {
            Promise<Unit> publishA = Promise.promise();
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var store = storeWith(recordingLocal(new AtomicReference<>()),
                                  _ -> Option.some(checkpoint(6L, SELF_TOKEN)),
                                  _ -> calls.incrementAndGet() == 1 ? publishA : Promise.unitPromise());

            var commitA = store.commit(GROUP, STREAM, PARTITION, 5L, EPOCH);
            var commitB = store.commit(GROUP, STREAM, PARTITION, 6L, EPOCH);

            assertThat(commitB.await()).describedAs("B succeeded early and reports its own success")
                                      .isEqualTo(Result.success(CommitOutcome.persisted()));
            publishA.fail(CheckpointRejected.INSTANCE);
            assertThat(commitA.await()).describedAs("A failed late and reports its own cause, not lost to B")
                                      .isEqualTo(Result.success(CommitOutcome.localOnly(CheckpointRejected.INSTANCE)));
        }
    }

    /// #1333 against the REAL applier: the checkpoint key is `AssignmentGuarded` (#1271) AND its value is
    /// `EpochBearing` on the rewind epoch (#1333). The applier ORs its fence arms, so a write lands only when
    /// BOTH admit it — pinned as a conjunction, in both directions, rather than as an evaluation order
    /// (the arms are pure predicates; which one runs first cannot change the verdict).
    @Nested
    class RewindAndAssignmentFencesCompose {
        private static final RewindEpoch REWOUND = RewindEpoch.rewindEpoch(0L, 1L, 1L);
        private KVStore<AetherKey, AetherValue> kv;

        @BeforeEach
        void setUp() {
            kv = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        }

        private ConsumerCursorStore storeFor(NodeId node) {
            return ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                         node,
                                                         key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                         assignmentsIn(kv),
                                                         commands -> {
                                                             kv.process(kv.createBatch(commands));

                                                             return Promise.unitPromise();
                                                         },
                                                         () -> false);
        }

        private void assign(NodeId assignee, Epoch epoch) {
            kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(ASSIGNMENT_KEY,
                                                                                       ConsumerAssignmentValue.consumerAssignmentValue(assignee,
                                                                                                                                       epoch,
                                                                                                                                       epoch.localCounter(),
                                                                                                                                       HlcTimestamp.ZERO)))));
        }

        private void put(StreamCursorCheckpointValue value) {
            kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(CHECKPOINT_KEY, value))));
        }

        private Option<StreamCursorCheckpointValue> committed() {
            return kv.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class);
        }

        /// Correct token, stale rewind epoch → refused by the rewind arm, whatever the assignment says.
        @Test
        void checkpoint_withTheCommittedAssignmentToken_isRefused_whenItsRewindEpochIsStale() {
            assign(SELF, EPOCH);
            put(StreamCursorCheckpointValue.rewindRecord(0L, SELF_TOKEN, REWOUND));
            var rewind = committed();

            var outcome = storeFor(SELF).commit(GROUP, STREAM, PARTITION, 100L, EPOCH, RewindEpoch.NONE).await();

            assertThat(committed()).describedAs("the rewind record stands; the pre-rewind checkpoint never landed")
                                   .isEqualTo(rewind);
            assertThat(outcome.map(o -> o instanceof CommitOutcome.LocalOnly local && local.cause()
                                                                                          .message()
                                                                                          .contains("rewound to epoch " + REWOUND)))
                    .describedAs("reported as rewound past (retryable; the manager restarts the consumer), not as a lagging mirror")
                    .isEqualTo(Result.success(true));
        }

        /// Strictly newer rewind epoch, wrong token → refused by the assignment guard, whatever the epoch says.
        @Test
        void rewindRecord_atAStrictlyNewerEpoch_isRefused_whenItsTokenIsNotTheCommittedAssignees() {
            assign(SELF, EPOCH);
            put(StreamCursorCheckpointValue.streamCursorCheckpointValue(7L, SELF_TOKEN));
            var before = committed();

            put(StreamCursorCheckpointValue.rewindRecord(0L, PEER_TOKEN, REWOUND));

            assertThat(committed()).describedAs("a rebuild on a node the assignment does not name cannot rewind the group")
                                   .isEqualTo(before);
        }

        /// #3857: a node that was cut off keeps delivering for a bounded time after the majority named another assignee. Its late
        /// commit, made under its own old assignment, is refused before the successor has written anything, so the cursor the
        /// successor resumes from does not move.
        @Test
        void checkpoint_ofTheDeposedAssignee_isRefused_beforeTheSuccessorsFirstCommit() {
            assign(SELF, EPOCH);
            put(StreamCursorCheckpointValue.streamCursorCheckpointValue(7L, SELF_TOKEN));
            var before = committed();

            assign(PEER, NEXT_EPOCH);
            put(StreamCursorCheckpointValue.streamCursorCheckpointValue(50L, SELF_TOKEN));

            assertThat(committed()).describedAs("the successor resumes from the last cursor committed before the move")
                                   .isEqualTo(before);
        }

        /// Both admit: the committed assignee's checkpoint at the committed rewind epoch lands and is Persisted.
        @Test
        void checkpoint_withTheCommittedToken_atTheCommittedRewindEpoch_isPersisted() {
            assign(SELF, EPOCH);
            put(StreamCursorCheckpointValue.rewindRecord(0L, SELF_TOKEN, REWOUND));

            assertThat(storeFor(SELF).commit(GROUP, STREAM, PARTITION, 5L, EPOCH, REWOUND).await())
                    .isEqualTo(Result.success(CommitOutcome.persisted()));
            assertThat(committed().map(value -> List.<Object>of(value.committedOffset(), value.token(), value.rewindEpoch(), value.rewind())))
                    .isEqualTo(Option.some(List.<Object>of(5L, SELF_TOKEN, REWOUND, false)));
        }

        /// The fenced resume ranks local against cluster by `(rewind epoch, offset)`: a rewind record at
        /// offset 0 outranks a local cursor at 10 written before the rewind.
        @Test
        void fetchCursor_underAnAssignment_prefersTheRewoundClusterCursor_overAHigherUnrewoundLocalOne() {
            assign(SELF, EPOCH);
            put(StreamCursorCheckpointValue.rewindRecord(0L, SELF_TOKEN, REWOUND));
            var store = ClusterCursorStore.clusterCursorStore(fixedLocal(Option.some(10L)),
                                                              SELF,
                                                              key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                              assignmentsIn(kv),
                                                              _ -> Promise.unitPromise(),
                                                              () -> false);

            assertThat(store.fetchCursor(GROUP, STREAM, PARTITION, EPOCH).await())
                    .isEqualTo(Result.success(Option.some(Cursor.cursor(0L, REWOUND))));
            assertThat(store.fetch(GROUP, STREAM, PARTITION, EPOCH).await()).isEqualTo(Result.success(Option.some(0L)));
        }
    }

    /// #1271 against the REAL applier fence: a `KVStore` whose `staleWrite` includes the assignment guard.
    @Nested
    class AssignmentFence {
        private KVStore<AetherKey, AetherValue> kv;

        @BeforeEach
        void setUp() {
            kv = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        }

        private ConsumerCursorStore storeFor(NodeId node, boolean forwarding, List<KVCommand<AetherKey>> sent) {
            return ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                         node,
                                                         key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                         assignmentsIn(kv),
                                                         commands -> applyAndRecord(commands, sent),
                                                         () -> forwarding);
        }

        private Promise<Unit> applyAndRecord(List<KVCommand<AetherKey>> commands, List<KVCommand<AetherKey>> sent) {
            sent.addAll(commands);
            kv.process(kv.createBatch(commands));

            return Promise.unitPromise();
        }

        private void assign(NodeId assignee, Epoch epoch) {
            kv.process(kv.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(ASSIGNMENT_KEY,
                                                                                       ConsumerAssignmentValue.consumerAssignmentValue(assignee,
                                                                                                                                       epoch,
                                                                                                                                       epoch.localCounter(),
                                                                                                                                       HlcTimestamp.ZERO)))));
        }

        private Option<StreamCursorCheckpointValue> committed() {
            return kv.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class);
        }

        @Test
        void commit_isPersisted_whenThisNodeIsTheCommittedAssignee() {
            assign(SELF, EPOCH);

            assertThat(storeFor(SELF, false, new ArrayList<>()).commit(GROUP, STREAM, PARTITION, 100L, EPOCH).await())
                    .isEqualTo(Result.success(CommitOutcome.persisted()));
            assertThat(committed().map(StreamCursorCheckpointValue::committedOffset)).isEqualTo(Option.some(100L));
        }

        /// The acceptance property: after the assignment moves, the deposed node's commits are refused —
        /// whether they would advance or regress the cursor — and it learns so from the outcome.
        @Test
        void commit_isFenced_andNeverRegressesTheCursor_whenTheAssignmentMovedAway() {
            var deposed = storeFor(SELF, false, new ArrayList<>());
            var successor = storeFor(PEER, false, new ArrayList<>());

            assign(SELF, EPOCH);
            deposed.commit(GROUP, STREAM, PARTITION, 100L, EPOCH).await();
            assign(PEER, NEXT_EPOCH);
            successor.commit(GROUP, STREAM, PARTITION, 100L, NEXT_EPOCH).await();

            assertThat(deposed.commit(GROUP, STREAM, PARTITION, 40L, EPOCH).await()).describedAs("a regressing deposed commit")
                                                                                      .isEqualTo(Result.success(CommitOutcome.fenced("checkpoint " + CHECKPOINT_KEY
                                                                                                                                     + " refused for " + SELF
                                                                                                                                     + " at " + EPOCH)));
            assertThat(deposed.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                              .map(outcome -> outcome instanceof CommitOutcome.Fenced)).describedAs("an advancing deposed commit")
                                                                                         .isEqualTo(Result.success(true));
            assertThat(committed().map(checkpoint -> List.<Object>of(checkpoint.committedOffset(), checkpoint.token())))
                    .describedAs("the successor's checkpoint stands")
                    .isEqualTo(Option.some(List.<Object>of(100L, PEER_TOKEN)));
        }

        /// Refused BEFORE the successor has written anything — the window a per-key epoch fence leaves open.
        @Test
        void commit_isFenced_beforeTheSuccessorsFirstCheckpoint() {
            var deposed = storeFor(SELF, false, new ArrayList<>());

            assign(SELF, EPOCH);
            deposed.commit(GROUP, STREAM, PARTITION, 100L, EPOCH).await();
            assign(PEER, NEXT_EPOCH);

            assertThat(deposed.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                              .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
            assertThat(committed().map(StreamCursorCheckpointValue::committedOffset)).isEqualTo(Option.some(100L));
        }

        /// A→B→A: the node's FIRST tenure is fenced out even though it is the assignee again — only the
        /// current epoch's token passes.
        @Test
        void commit_isFenced_forAnEarlierTenureOfTheSameNode() {
            var node = storeFor(SELF, false, new ArrayList<>());

            assign(SELF, EPOCH);
            assign(PEER, NEXT_EPOCH);
            assign(SELF, Epoch.epoch(0L, 1L, 3L));

            assertThat(node.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                           .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
        }

        @Test
        void commit_sendsNoopBarrierBeforeTheVerdict_onlyWhenForwarding() {
            var forwardingSent = new ArrayList<KVCommand<AetherKey>>();
            var coreSent = new ArrayList<KVCommand<AetherKey>>();

            assign(SELF, EPOCH);
            storeFor(SELF, true, forwardingSent).commit(GROUP, STREAM, PARTITION, 1L, EPOCH).await();
            storeFor(SELF, false, coreSent).commit(GROUP, STREAM, PARTITION, 2L, EPOCH).await();

            assertThat(forwardingSent).hasSize(2);
            assertThat(forwardingSent.get(1)).isInstanceOf(KVCommand.Noop.class);
            assertThat(coreSent).hasSize(1);
        }

        /// A commit made without an assignment cannot pass the guard, so it is not published at all.
        @Test
        void commitWithoutAssignment_isFenced_andPublishesNothing() {
            var sent = new ArrayList<KVCommand<AetherKey>>();

            assign(SELF, EPOCH);

            assertThat(storeFor(SELF, false, sent).commit(GROUP, STREAM, PARTITION, 1L).await()
                                                .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
            assertThat(sent).isEmpty();
        }

        /// rev1335d M2: the `rabiaTerm` half of the token equality. A record for THIS node at a higher term but
        /// the same counter — the record was absent and re-minted by a later leader — does not admit a token
        /// minted under the earlier term. Unreachable through today's writer (it never removes a record);
        /// pinned so a tolerant comparison cannot creep in.
        @Test
        void commit_isFenced_whenTheRecordCarriesTheSameCounterUnderALaterTerm() {
            var node = storeFor(SELF, false, new ArrayList<>());

            assign(SELF, Epoch.epoch(0L, 2L, 1L));

            assertThat(node.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                           .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
        }

        /// rev1335d NIT-1: the counter half, one step apart on the SAME node. Reachable only through the writer's
        /// same-epoch residual (a lagging leader mirror re-minting PEER and SELF at one epoch): A@(1,1) → B@(1,2)
        /// → A@(1,2). The (1,1) tenure is fenced even though it is one counter behind.
        @Test
        void commit_isFenced_whenTheRecordIsOneCounterAhead_forTheSameNode() {
            var node = storeFor(SELF, false, new ArrayList<>());

            assign(SELF, EPOCH);
            assign(PEER, NEXT_EPOCH);
            assign(SELF, NEXT_EPOCH);
            assertThat(kv.getTyped(ASSIGNMENT_KEY, ConsumerAssignmentValue.class).map(ConsumerAssignmentValue::token))
                    .describedAs("precondition: the equal-epoch rewrite landed (the epoch fence accepts EQUAL)")
                    .isEqualTo(Option.some(AssignmentToken.assignmentToken(SELF, NEXT_EPOCH)));

            assertThat(node.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                           .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
        }

        /// The assignment record itself is gone: the applier admits nobody, and a record that names nobody
        /// does not name this node — Fenced, not the retryable verdict a lagging mirror gets (#1335 B1). The
        /// record is `EpochBearing`, so deleting it takes the committed value as witness; a witnessless
        /// remove is refused and the assignment stands (`KVStore.staleRemove`).
        @Test
        void commit_isFenced_whenTheAssignmentRecordIsGone() {
            var node = storeFor(SELF, false, new ArrayList<>());

            assign(SELF, EPOCH);
            node.commit(GROUP, STREAM, PARTITION, 100L, EPOCH).await();
            var record = kv.getTyped(ASSIGNMENT_KEY, ConsumerAssignmentValue.class);

            kv.process(kv.createBatch(List.of(new KVCommand.Remove<AetherKey>(ASSIGNMENT_KEY, record.map(value -> (Object) value)))));
            assertThat(kv.getTyped(ASSIGNMENT_KEY, ConsumerAssignmentValue.class)).describedAs("precondition: the witnessed remove landed")
                                                                                   .isEqualTo(Option.none());

            assertThat(node.commit(GROUP, STREAM, PARTITION, 150L, EPOCH).await()
                           .map(outcome -> outcome instanceof CommitOutcome.Fenced)).isEqualTo(Result.success(true));
            assertThat(committed().map(StreamCursorCheckpointValue::committedOffset)).isEqualTo(Option.some(100L));
        }
    }

    /// #1335 B1: a FORWARDING (worker) node's publish resolves on a core peer's reply, and its verdict reads
    /// its OWN committed-state mirror, which can trail that reply by a decision. `core` is the applier that
    /// admits or refuses; `mirror` is what the worker reads; `mirrorLags` withholds the latest decision from
    /// the mirror, which is the window the barrier narrows but does not close.
    @Nested
    class WorkerMirrorLag {
        private KVStore<AetherKey, AetherValue> core;
        private KVStore<AetherKey, AetherValue> mirror;
        private final AtomicBoolean mirrorLags = new AtomicBoolean(false);
        /// The decisions the core took while the mirror lagged, in order — replayed by [#mirrorCatchesUp].
        private final List<KVCommand<AetherKey>> withheld = new ArrayList<>();

        @BeforeEach
        void setUp() {
            core = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            mirror = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        }

        private ConsumerCursorStore worker() {
            return ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                         SELF,
                                                         key -> mirror.getTyped(key, StreamCursorCheckpointValue.class),
                                                         assignmentsIn(mirror),
                                                         this::applyOnCoreThenMirror,
                                                         () -> true);
        }

        private Promise<Unit> applyOnCoreThenMirror(List<KVCommand<AetherKey>> commands) {
            core.process(core.createBatch(commands));
            if (mirrorLags.get()) {
                withheld.addAll(commands);
            } else {
                mirror.process(mirror.createBatch(commands));
            }

            return Promise.unitPromise();
        }

        /// Every decision the core took while the mirror lagged reaches the mirror now, in log order — the
        /// commands as they were actually sent (rev1335d NIT-4), not a hand-built stand-in.
        private void mirrorCatchesUp() {
            mirrorLags.set(false);
            mirror.process(mirror.createBatch(List.copyOf(withheld)));
            withheld.clear();
        }

        /// A decision taken on the core by SOMEONE ELSE (the leader's reassignment) while the mirror lagged.
        private void coreDecidesWhileMirrorLags(KVCommand<AetherKey> decision) {
            core.process(core.createBatch(List.of(decision)));
            withheld.add(decision);
        }

        private void assignEverywhere(NodeId assignee, Epoch epoch) {
            var command = assignment(assignee, epoch);

            core.process(core.createBatch(List.of(command)));
            mirror.process(mirror.createBatch(List.of(command)));
        }

        private Option<Long> coreCheckpoint() {
            return core.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class)
                       .map(StreamCursorCheckpointValue::committedOffset);
        }

        /// The defect (rev1335 B1): the applier ADMITTED the checkpoint, the mirror still shows this node's
        /// own previous one — same token, older offset — and the base called that Fenced, which is terminal
        /// and stops delivery on the node the record still names. The verdict must be retryable, and the
        /// retry must persist once the mirror shows the decision.
        @Test
        void commit_onAWorkerWhoseMirrorLagsTheCoreReply_isLocalOnly_notFenced() {
            var worker = worker();

            assignEverywhere(SELF, EPOCH);
            assertThat(worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await())
                    .describedAs("control: with a caught-up mirror the same commit is Persisted")
                    .isEqualTo(Result.success(CommitOutcome.persisted()));

            mirrorLags.set(true);
            var lagging = worker.commit(GROUP, STREAM, PARTITION, 20L, EPOCH).await();

            assertThat(coreCheckpoint()).describedAs("control: the authoritative applier ADMITTED the worker's checkpoint")
                                        .isEqualTo(Option.some(20L));
            assertThat(lagging.map(outcome -> outcome instanceof CommitOutcome.LocalOnly))
                    .describedAs("a checkpoint the applier admitted is retryable, never the terminal Fenced; got %s", lagging)
                    .isEqualTo(Result.success(true));

            mirrorCatchesUp();
            assertThat(worker.commit(GROUP, STREAM, PARTITION, 20L, EPOCH).await())
                    .describedAs("the retry persists once the mirror shows the decision")
                    .isEqualTo(Result.success(CommitOutcome.persisted()));
        }

        /// The other direction of the same lag: the assignment MOVED on the core, which refused the write,
        /// and the mirror has not shown the move yet. The verdict is delayed by one retry, not skipped — the
        /// applier stays the authority, and the retry is Fenced the moment the mirror shows the reassignment.
        @Test
        void commit_onAWorkerWhoseMirrorLagsAReassignment_isFencedOnTheRetry_notBypassed() {
            var worker = worker();

            assignEverywhere(SELF, EPOCH);
            worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();
            mirrorLags.set(true);
            coreDecidesWhileMirrorLags(assignment(PEER, NEXT_EPOCH));

            var lagging = worker.commit(GROUP, STREAM, PARTITION, 20L, EPOCH).await();

            assertThat(coreCheckpoint()).describedAs("control: the applier REFUSED the deposed write")
                                        .isEqualTo(Option.some(10L));
            assertThat(lagging.map(outcome -> outcome instanceof CommitOutcome.LocalOnly))
                    .describedAs("the mirror still names this node, so the loser cannot yet tell refused from not-yet-visible")
                    .isEqualTo(Result.success(true));

            mirrorCatchesUp();
            assertThat(worker.commit(GROUP, STREAM, PARTITION, 20L, EPOCH).await()
                             .map(outcome -> outcome instanceof CommitOutcome.Fenced))
                    .describedAs("the retry is refused again, and now the mirror shows why")
                    .isEqualTo(Result.success(true));
            assertThat(coreCheckpoint()).describedAs("the retry bypassed nothing").isEqualTo(Option.some(10L));
        }
    }

    /// TW-O11 of the worker-replica-feed design (W-OBS): the target design excludes the cursor checkpoints from a worker's replica,
    /// so a worker's committed-state mirror NEVER shows its own checkpoint. `WorkerMirrorLag` above models a mirror that is one decision
    /// behind; this models one that holds the assignment and will never hold the cursor. The verdict used to compare the committed cursor
    /// read back from that mirror, so a forwarded commit the core admitted was `LocalOnly` forever (#2596).
    @Nested
    class WorkerMirrorWithoutCursors {
        private KVStore<AetherKey, AetherValue> core;
        private KVStore<AetherKey, AetherValue> mirror;

        @BeforeEach
        void setUp() {
            core = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            mirror = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            var assignment = assignment(SELF, EPOCH);

            core.process(core.createBatch(List.of(assignment)));
            mirror.process(mirror.createBatch(List.of(assignment)));
        }

        private ConsumerCursorStore worker() {
            return ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                         SELF,
                                                         key -> mirror.getTyped(key, StreamCursorCheckpointValue.class),
                                                         assignmentsIn(mirror),
                                                         this::applyOnCoreAndTheMirrorWithoutCursors,
                                                         () -> true);
        }

        /// The core applies everything; the mirror applies everything except a cursor checkpoint, the key class the replica excludes.
        private Promise<Unit> applyOnCoreAndTheMirrorWithoutCursors(List<KVCommand<AetherKey>> commands) {
            core.process(core.createBatch(commands));
            mirror.process(mirror.createBatch(commands.stream().filter(command -> !excludedFromTheReplica(command)).toList()));

            return Promise.unitPromise();
        }

        private static boolean excludedFromTheReplica(KVCommand<AetherKey> command) {
            return command instanceof KVCommand.Put<AetherKey, ?> put && put.key() instanceof StreamCursorCheckpointKey;
        }

        private Option<Long> coreCheckpoint() {
            return core.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class)
                       .map(StreamCursorCheckpointValue::committedOffset);
        }

        @Test
        void commit_onAWorkerWhoseMirrorNeverHoldsTheCursor_isPersisted() {
            var worker = worker();

            var first = worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();
            var retry = worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();

            assertThat(coreCheckpoint()).describedAs("control: the authoritative applier ADMITTED the checkpoint").isEqualTo(Option.some(10L));
            assertThat(List.of(first, retry)).describedAs("#2596 (TW-O11): the mirror has no cursor, yet an admitted commit is Persisted")
                                             .isEqualTo(List.of(Result.success(CommitOutcome.persisted()), Result.success(CommitOutcome.persisted())));
        }

        /// Control for the test above: the identical fixture with a mirror that does receive the cursor is `Persisted`, so the
        /// `LocalOnly` above is the missing cursor and nothing else.
        @Test
        void commit_onAWorkerWhoseMirrorHoldsTheCursor_isPersisted() {
            var holding = ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                                SELF,
                                                                key -> core.getTyped(key, StreamCursorCheckpointValue.class),
                                                                assignmentsIn(mirror),
                                                                commands -> {
                                                                    core.process(core.createBatch(commands));

                                                                    return Promise.unitPromise();
                                                                },
                                                                () -> true);

            assertThat(holding.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await()).isEqualTo(Result.success(CommitOutcome.persisted()));
        }

        @Test
        void commit_onAForwardingNode_isPersistedWithNoCursorMirror() {
            var outcome = worker().commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();

            assertThat(outcome).describedAs("the core admitted the checkpoint and the assignment record still names this node, so the commit is Persisted without any cursor mirror; got %s", outcome)
                               .isEqualTo(Result.success(CommitOutcome.persisted()));
        }
    }

    /// #2596 (#2590 P0.2): a worker-hosted consumer's checkpoint never reaches `Persisted`. Unlike `WorkerMirrorWithoutCursors`, the
    /// worker's view here is cut by the PRODUCTION [ReplicaFilter]: a core's commit ring and replica snapshot drop every key it excludes,
    /// `StreamCursorCheckpointKey` among them, so the worker's `kvStore` never holds a cursor the core committed. `core` is the real
    /// applier the forwarded batches land on; the assignment names [#SELF] at [#EPOCH] on both sides.
    @Nested
    class WorkerForwarding {
        private KVStore<AetherKey, AetherValue> core;
        private final List<KVCommand<AetherKey>> sent = new ArrayList<>();

        @BeforeEach
        void setUp() {
            core = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            core.process(core.createBatch(List.of(assignment(SELF, EPOCH))));
        }

        private ConsumerCursorStore worker() {
            return ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                         SELF,
                                                         this::workerReplicaRead,
                                                         assignedToSelf(),
                                                         this::forwardToCore,
                                                         () -> true);
        }

        private Promise<Unit> forwardToCore(List<KVCommand<AetherKey>> commands) {
            sent.addAll(commands);
            core.process(core.createBatch(commands));

            return Promise.unitPromise();
        }

        /// What a worker replica holds of the core's committed state: nothing the replica filter excludes.
        private Option<StreamCursorCheckpointValue> workerReplicaRead(StreamCursorCheckpointKey key) {
            return ReplicaFilter.replicaFilter().excludes(key)
                   ? Option.none()
                   : core.getTyped(key, StreamCursorCheckpointValue.class);
        }

        private Option<Long> coreCheckpoint() {
            return core.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class)
                       .map(StreamCursorCheckpointValue::committedOffset);
        }

        /// The command kinds one commit attempt sent, in order; clears the record for the next attempt.
        private List<String> attemptKinds() {
            var kinds = sent.stream().map(command -> command.getClass().getSimpleName()).toList();

            sent.clear();

            return kinds;
        }

        @Test
        void commit_forwardingWorker_landedOnCore_reportsPersisted() {
            var outcome = worker().commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();

            assertThat(workerReplicaRead(CHECKPOINT_KEY)).describedAs("control: the worker's replica read of the cursor key is empty").isEqualTo(Option.none());
            assertThat(coreCheckpoint()).isEqualTo(Option.some(10L));
            assertThat(outcome).describedAs("#2596: the core holds this worker's checkpoint, so the commit is Persisted; got %s", outcome)
                               .isEqualTo(Result.success(CommitOutcome.persisted()));
        }

        /// #2596: a worker whose assignment moved to a peer is still Fenced, not Persisted, even though its replica cannot show the cursor.
        @Test
        void commit_forwardingWorker_assignmentMovedToPeer_reportsFenced() {
            core.process(core.createBatch(List.of(assignment(PEER, NEXT_EPOCH))));
            var fencedWorker = ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                                     SELF,
                                                                     this::workerReplicaRead,
                                                                     assignmentsIn(core),
                                                                     this::forwardToCore,
                                                                     () -> true);

            var outcome = fencedWorker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();

            assertThat(outcome).describedAs("#2596: a deposed worker must not read Persisted; got %s", outcome)
                               .matches(r -> r.map(o -> o instanceof CommitOutcome.Fenced).or(false));
        }

        /// #2596: the blind path is for a forwarding node only. A node that does not forward reads the authoritative state, so an
        /// empty read of the cursor while the assignment still names it is a write that has not landed: LocalOnly, never Persisted.
        @Test
        void commit_nonForwardingNode_cursorNotYetReadable_staysLocalOnly() {
            var local = ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                              SELF,
                                                              this::workerReplicaRead,
                                                              assignedToSelf(),
                                                              _ -> Promise.unitPromise(),
                                                              () -> false);

            var outcome = local.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();

            assertThat(outcome).describedAs("#2596: nothing was applied and the node does not forward, so it is not Persisted; got %s", outcome)
                               .matches(r -> r.map(o -> o instanceof CommitOutcome.LocalOnly).or(false));
        }

        /// #2596 guess: the assignment mirror a blind worker consults lags the core by one decision. The core already moved the
        /// assignment to a peer and refused the Put, yet the worker reports Persisted. The consequence is a redelivery, never a skip:
        /// the core holds no checkpoint, so the successor resumes before the offset, and once the mirror catches up the same commit is Fenced.
        @Test
        void commit_forwardingWorker_laggingAssignmentMirror_persistedForRefusedWriteIsARedeliveryNotASkip() {
            var mirror = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            mirror.process(mirror.createBatch(List.of(assignment(SELF, EPOCH))));
            core.process(core.createBatch(List.of(assignment(PEER, NEXT_EPOCH))));
            var laggingWorker = ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                                      SELF,
                                                                      this::workerReplicaRead,
                                                                      assignmentsIn(mirror),
                                                                      this::forwardToCore,
                                                                      () -> true);

            var lagging = laggingWorker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();
            var successor = ClusterCursorStore.clusterCursorStore(recordingLocal(new AtomicReference<>()),
                                                                  PEER,
                                                                  key -> core.getTyped(key, StreamCursorCheckpointValue.class),
                                                                  assignmentsIn(core),
                                                                  this::forwardToCore,
                                                                  () -> false);

            assertThat(lagging).describedAs("the lagging mirror still names this node, so the refused write reads Persisted (the guess)")
                               .isEqualTo(Result.success(CommitOutcome.persisted()));
            assertThat(coreCheckpoint()).describedAs("control: the applier REFUSED the write, nothing is checkpointed").isEqualTo(Option.none());
            assertThat(successor.fetchCursor(GROUP, STREAM, PARTITION, NEXT_EPOCH).await())
                    .describedAs("the successor resumes from no cursor, so offset 10 is re-read, not skipped")
                    .isEqualTo(Result.success(Option.none()));

            mirror.process(mirror.createBatch(List.of(assignment(PEER, NEXT_EPOCH))));

            assertThat(laggingWorker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await()
                                    .map(outcome -> outcome instanceof CommitOutcome.Fenced))
                    .describedAs("once the mirror catches up the same commit is Fenced")
                    .isEqualTo(Result.success(true));
        }

        /// #2596: every attempt of a forwarding worker costs two consensus commands, the `Put` and the `Noop` barrier, and a
        /// worker's checkpoint now settles as `Persisted` on the first attempt, so the pair is no longer repeated per retry.
        @Test
        void commit_forwardingWorker_eachAttemptSendsPutAndNoop() {
            var worker = worker();

            worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();
            var first = attemptKinds();
            worker.commit(GROUP, STREAM, PARTITION, 10L, EPOCH).await();
            var retry = attemptKinds();

            assertThat(List.of(first, retry)).describedAs("commands per attempt (#2590 P2 drops the Noop barrier: when it lands, delete this characterisation)")
                                             .isEqualTo(List.of(List.of("Put", "Noop"), List.of("Put", "Noop")));
        }
    }

    /// #2590 (moved from P0.3 to P1): a consumed stream destroyed and re-created under the same name. Nothing removes its
    /// cluster cursor today -- review R2.2a found 35 `Remove` sites and none for `StreamCursorCheckpointKey` -- so the new
    /// stream's consumer resumes from the old life's offset and skips `[0, offset)` of the new log. The destroy here is
    /// PRODUCTION's: [StreamPartitionManager#destroyStream] publishes its commands to a cluster node whose applier is the
    /// real [KVStore] holding the checkpoint. A destroy that also removed the cursor key turns the tripwire red. P2
    /// carries the stream incarnation in every persisted cursor and discards one that does not match.
    @Nested
    class StreamRecreate {
        private KVStore<AetherKey, AetherValue> kv;
        private List<KVCommand<AetherKey>> issued;
        private StreamPartitionManager manager;

        @BeforeEach
        void setUp() {
            kv = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            issued = new ArrayList<>();
            manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE,
                                                                    EvictionListener.NOOP,
                                                                    ReplicationManager.NONE,
                                                                    ApplyingClusterNode.applyingClusterNode(kv, issued));
            kv.process(kv.createBatch(List.of(assignment(SELF, EPOCH), new KVCommand.Put<AetherKey, AetherValue>(CHECKPOINT_KEY, checkpoint(70L, SELF_TOKEN)))));
        }

        @AfterEach
        void tearDown() {
            manager.close();
        }

        private void createStream() {
            manager.createStream(StreamConfig.streamConfig(STREAM))
                   .onFailure(cause -> Assertions.fail(cause.message()));
        }

        private Option<Long> fetchAfterRecreate() {
            createStream();
            assertThat(kv.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class).isPresent()).as("control: the checkpoint is committed before the destroy").isTrue();
            manager.destroyStream(STREAM).onFailure(cause -> Assertions.fail(cause.message()));
            assertThat(issued).as("control: the production destroy published its commands to the applier")
                              .anyMatch(command -> command instanceof KVCommand.Remove<AetherKey> remove && remove.key() instanceof AetherKey.StreamConfigKey);
            assertThat(issued).as("the production destroy publishes no removal of a cursor key (the applier may or may not honour one: this is what the destroy ASKS for)")
                              .noneMatch(command -> command instanceof KVCommand.Remove<AetherKey> remove && remove.key() instanceof StreamCursorCheckpointKey);
            createStream();

            return storeWith(fixedLocal(Option.none()),
                             key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                             _ -> Promise.unitPromise()).fetch(GROUP, STREAM, PARTITION, EPOCH)
                                                        .await()
                                                        .onFailure(cause -> Assertions.fail(cause.message()))
                                                        .or(Option.none());
        }

        /// Tripwire, enabled: asserts today's behaviour. Mutation: StreamPartitionManager.applyRemoveCommand also removes
        /// the stream's cursor key.
        @Test
        void fetchCursor_streamDestroyedAndRecreated_returnsOldLifeCursor() {
            assertThat(fetchAfterRecreate()).describedAs("#2590 tripwire: the old life's cursor is no longer returned after the stream was "
                                                         + "re-created. If #2590 P2 has landed, enable fetchCursor_streamDestroyedAndRecreated_discardsOldLifeCursor "
                                                         + "and delete this tripwire.")
                                            .isEqualTo(Option.some(70L));
        }

        @Disabled("#2590 P2: a persisted cursor carries the stream incarnation; one from another life is discarded")
        @Test
        void fetchCursor_streamDestroyedAndRecreated_discardsOldLifeCursor() {
            assertThat(fetchAfterRecreate()).describedAs("a cursor of the destroyed stream must not position the new one")
                                            .isEqualTo(Option.none());
        }
    }

    /// #2590 P0.3 (X-4): a late stale checkpoint against the real applier. The enabled tripwire of the old behaviour was deleted when
    /// the overhaul's PR-5a (#1961) made the cursor checkpoint advance-only inside its `(rewind epoch, owner epoch)` scope; the
    /// assertion below checks the committed offset only, so #2590 P2's `Covered` outcome vocabulary is not asserted here.
    @Nested
    class TodaysCursorExposures {
        /// The owner epoch both commits were admitted under (a consumer's reads come back stamped with it, as `ConsumerState#storedOwnerEpoch`
        /// then checkpoints it); the scoped advance-only arm compares offsets only inside one `(rewind epoch, owner epoch)` scope.
        private static final Epoch OWNER_EPOCH = Epoch.epoch(1L, 2L, 7L);
        private KVStore<AetherKey, AetherValue> kv;

        @BeforeEach
        void setUp() {
            kv = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            kv.process(kv.createBatch(List.of(assignment(SELF, EPOCH))));
        }

        private void apply(KVCommand<AetherKey> command) {
            kv.process(kv.createBatch(List.of(command)));
        }

        private Option<Long> committedOffset() {
            return kv.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class)
                     .map(StreamCursorCheckpointValue::committedOffset);
        }

        /// X-4: a checkpoint delayed in flight lands after a later one, under the same token and the same rewind epoch; the scoped
        /// advance-only arm refuses it and the higher cursor stands.
        @Test
        void apply_lateStaleCheckpointSameEpochs_isRefused() {
            apply(ClusterCursorStore.checkpointCommand(CHECKPOINT_KEY, 200L, SELF_TOKEN, RewindEpoch.NONE, OWNER_EPOCH));
            apply(ClusterCursorStore.checkpointCommand(CHECKPOINT_KEY, 100L, SELF_TOKEN, RewindEpoch.NONE, OWNER_EPOCH));

            assertThat(committedOffset()).describedAs("a committed cursor never regresses").isEqualTo(Option.some(200L));
        }
    }

    /// NT-167 (#1960 after #1961): the detach-wait bound lets a re-subscribed successor start while the old consumer's
    /// flush commit is still in flight. That commit lands late, after the successor's higher one, under the same token and
    /// scope; the real applier refuses it and the resume keeps the successor's cursor, even though the node-local cursor
    /// ref (a plain replace) was lowered by the late write. Green since #1961's scoped advance-only arm; red without it.
    @Nested
    class LateDetachFlushAfterTheWaitBound {
        @Test
        void lateOldFlushCommit_afterTheSuccessorsCommit_isRefused_andTheResumeKeepsTheSuccessorsCursor() {
            var kv = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
            var held = new java.util.ArrayList<List<KVCommand<AetherKey>>>();
            var holding = new java.util.concurrent.atomic.AtomicBoolean(true);
            var localOffset = new AtomicReference<Long>();
            var local = recordingLocal(localOffset);

            kv.process(kv.createBatch(List.of(assignment(SELF, EPOCH))));

            var store = ClusterCursorStore.clusterCursorStore(local,
                                                              SELF,
                                                              key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                              assignmentsIn(kv),
                                                              commands -> holdOrApply(kv, holding, held, commands),
                                                              () -> false);

            store.commit(GROUP, STREAM, PARTITION, 1L, EPOCH);
            holding.set(false);
            store.commit(GROUP, STREAM, PARTITION, 1000L, EPOCH).await();
            held.forEach(commands -> kv.process(kv.createBatch(commands)));
            local.commit(GROUP, STREAM, PARTITION, 1L).await();

            assertThat(held).as("the old flush's proposal was held past the successor's commit").hasSize(1);
            assertThat(kv.getTyped(CHECKPOINT_KEY, StreamCursorCheckpointValue.class).map(StreamCursorCheckpointValue::committedOffset))
                .as("the late lower checkpoint is refused").isEqualTo(Option.some(1000L));
            store.fetch(GROUP, STREAM, PARTITION, EPOCH)
                 .await()
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(offset -> assertThat(offset).as("the resume keeps the successor's cursor, not the lowered local 1")
                                                        .isEqualTo(Option.some(1000L)));
        }

        private static Promise<Unit> holdOrApply(KVStore<AetherKey, AetherValue> kv,
                                                 java.util.concurrent.atomic.AtomicBoolean holding,
                                                 List<List<KVCommand<AetherKey>>> held,
                                                 List<KVCommand<AetherKey>> commands) {
            if (holding.get()) {
                held.add(commands);

                return Promise.promise();
            }
            kv.process(kv.createBatch(commands));

            return Promise.unitPromise();
        }
    }

    /// A cluster node whose consensus is the real applier: every batch is applied to `kv` and recorded.
    private record ApplyingClusterNode(KVStore<AetherKey, AetherValue> kv, List<KVCommand<AetherKey>> issued) implements ClusterNode<KVCommand<AetherKey>> {
        static ApplyingClusterNode applyingClusterNode(KVStore<AetherKey, AetherValue> kv, List<KVCommand<AetherKey>> issued) {
            return new ApplyingClusterNode(kv, issued);
        }

        @Override
        public NodeId self() {
            return SELF;
        }

        @Override
        public TopologyManager topologyManager() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            issued.addAll(commands);
            kv.process(kv.createBatch(commands));

            return (Promise<List<R>>) (Promise<?>) Promise.success(List.of());
        }
    }

    private static KVCommand.Put<AetherKey, AetherValue> assignment(NodeId assignee, Epoch epoch) {
        return new KVCommand.Put<>(ASSIGNMENT_KEY,
                                   ConsumerAssignmentValue.consumerAssignmentValue(assignee,
                                                                                   epoch,
                                                                                   epoch.localCounter(),
                                                                                   HlcTimestamp.ZERO));
    }

    /// The committed consumer assignments as `kv` holds them — the same read the manager's admission makes.
    private static CommittedAssignments assignmentsIn(KVStore<AetherKey, AetherValue> kv) {
        return (stream, partition, group) -> kv.getTyped(ConsumerAssignmentKey.consumerAssignmentKey(stream, partition, group),
                                                         ConsumerAssignmentValue.class);
    }

    /// The steady state for the stubbed-reader tests: this node IS the committed assignee at [#EPOCH].
    private static CommittedAssignments assignedToSelf() {
        return (_, _, _) -> Option.some(ConsumerAssignmentValue.consumerAssignmentValue(SELF, EPOCH, 1L, HlcTimestamp.ZERO));
    }

    private static StreamCursorCheckpointValue checkpoint(long offset, AssignmentToken token) {
        return StreamCursorCheckpointValue.streamCursorCheckpointValue(offset, token);
    }

    private static ConsumerCursorStore storeWith(ConsumerCursorStore local,
                                                 Fn1<Option<StreamCursorCheckpointValue>, StreamCursorCheckpointKey> reader,
                                                 Fn1<Promise<Unit>, List<KVCommand<AetherKey>>> writer) {
        return ClusterCursorStore.clusterCursorStore(local, SELF, reader, assignedToSelf(), writer, () -> false);
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                throw new UnsupportedOperationException("never snapshotted in this test");
            }
        };
    }

    private static Promise<Unit> capture(AtomicReference<KVCommand<AetherKey>> sink, List<KVCommand<AetherKey>> commands) {
        sink.set(commands.getFirst());

        return Promise.unitPromise();
    }

    private static ConsumerCursorStore recordingLocal(AtomicReference<Long> sink) {
        record recordingLocal(AtomicReference<Long> sink) implements ConsumerCursorStore {
            @Override
            public Promise<CommitOutcome> commit(String consumerGroup, String streamName, int partition, long offset) {
                sink.set(offset);

                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition) {
                return Promise.success(Option.option(sink.get()));
            }
        }

        return new recordingLocal(sink);
    }

    private static ConsumerCursorStore fixedLocal(Option<Long> offset) {
        record fixedLocal(Option<Long> offset) implements ConsumerCursorStore {
            @Override
            public Promise<CommitOutcome> commit(String consumerGroup, String streamName, int partition, long value) {
                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition) {
                return Promise.success(offset);
            }
        }

        return new fixedLocal(offset);
    }

    /// A local store holding a cursor from ANOTHER tenure: visible to the unfenced (pull-API) fetch, not
    /// to a fetch under the current assignment epoch — what the disk store's epoch record gives.
    private static ConsumerCursorStore tenureAwareLocal(long staleOffset) {
        record tenureAwareLocal(long staleOffset) implements ConsumerCursorStore {
            @Override
            public Promise<CommitOutcome> commit(String consumerGroup, String streamName, int partition, long value) {
                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition) {
                return Promise.success(Option.some(staleOffset));
            }

            @Override
            public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition, Epoch epoch) {
                return Promise.success(Option.none());
            }
        }

        return new tenureAwareLocal(staleOffset);
    }

    private enum CheckpointRejected implements Cause {
        INSTANCE;

        @Override
        public String message() {
            return "no quorum";
        }
    }
}
