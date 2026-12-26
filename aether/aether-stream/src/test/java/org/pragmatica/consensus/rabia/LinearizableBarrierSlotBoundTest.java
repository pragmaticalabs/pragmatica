// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.stream.LinearizableBarrier;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.SlotCostStubs.TestClusterNetwork;
import org.pragmatica.consensus.rabia.SlotCostStubs.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.GenesisAnnouncement;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.ReconfigurationRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.RoundRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Bound of the shared no-op rounds (#4333, am5): what concurrent linearizable reads of one arc on one node cost in
/// consensus slots, and how many barrier rounds one read waits for. Joining the round in flight would also meet these
/// bounds; that it must not happen is pinned as a stale read by `LinearizableBarrierCoalescingTest`.
///
/// Real `LinearizableBarrier.noOpRound`, three real `RabiaEngine`s, each with the real `KVStore`. Slots are the distinct
/// phases of the `Decision`s the engines broadcast; barrier rounds are counted at the barrier's applier when submitted, and
/// at voter 0's store when applied. Nothing is derived from elapsed time: after a step that applied a round, the harness
/// waits for the reads of that round, so a slow thread cannot make a completed read look like one that waits longer (#4828).
///
/// SIMULATED: the network and the serializer. One network step delivers every message emitted before it, once each, in
/// emission order, without loss; what a delivery provokes goes into the next step. Readers are closed-loop, all on voter
/// 0: a reader issues its next read in the first step after its previous one completed. The serializer only encodes
/// commands (by `toString`) for the batch id.
class LinearizableBarrierSlotBoundTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int READS_PER_READER = 40;
    /// About ten times what the bounded case needs. A run that reaches it stops, and is judged on the slots it used.
    private static final int MAX_STEPS = 5_000;
    /// Pace of the start and the final drain, where an engine may be waiting for a timer.
    private static final long QUIESCE_MILLIS = 10;
    private static final TimeSpan READ_TIMEOUT = timeSpan(120).seconds();
    private static final TimeSpan SETTLE_TIMEOUT = timeSpan(30).seconds();

    enum Arrival {
        /// Every reader issues its first read in step 0.
        TOGETHER,
        /// Reader `i` issues its first read in step `i % stepsPerSoloRead`.
        SPREAD
    }

    record Measure(int readers, Arrival arrival, int succeeded, List<String> failures, int slots, int barrierRounds,
                   int maxRoundsPerWait, int steps) {
        double slotsPerRead() {
            return (double) slots / succeeded;
        }
    }

    @Test
    void concurrentReadsOfOneArc_shareRounds_withinTheSlotAndWaitBounds() {
        var control = measure(1, Arrival.TOGETHER, 1);

        assertThat(control.slots()).as("CONTROL: one reader costs one slot per read: %s", control).isEqualTo(READS_PER_READER);
        assertThat(control.maxRoundsPerWait()).as("CONTROL: a lone read waits for its own round only: %s", control).isEqualTo(1);

        var stepsPerSoloRead = Math.max(1, control.steps() / READS_PER_READER);
        var measured = new ArrayList<>(List.of(control));

        for (var arrival : Arrival.values()) {
            measured.add(assertWithinBounds(measure(8, arrival, stepsPerSoloRead), 0.5));
            measured.add(assertWithinBounds(measure(64, arrival, stepsPerSoloRead), 0.1));
        }

        measured.forEach(measure -> System.out.println("SLOT-BOUND " + measure));
    }

    private static Measure assertWithinBounds(Measure measured, double maxSlotsPerRead) {
        assertThat(measured.slotsPerRead()).as("SLOT BOUND: slots per read: %s", measured).isLessThanOrEqualTo(maxSlotsPerRead);
        assertThat(measured.maxRoundsPerWait()).as("WAIT BOUND: the round in flight and the read's own: %s", measured)
                  .isLessThanOrEqualTo(2);
        assertThat(measured.failures()).as("no read fails or times out: %s", measured).isEmpty();
        assertThat(measured.succeeded()).as("every read completes: %s", measured)
                  .isEqualTo(measured.readers() * READS_PER_READER);

        return measured;
    }

    private static Measure measure(int readers, Arrival arrival, int stepsPerSoloRead) {
        var cluster = new Cluster();

        cluster.start();

        try {
            return drive(cluster, readers, arrival, stepsPerSoloRead);
        } finally {
            cluster.stop();
        }
    }

    private static Measure drive(Cluster cluster, int readers, Arrival arrival, int stepsPerSoloRead) {
        var engine = cluster.engines.getFirst();
        var submittedRounds = new AtomicInteger();
        var barrier = LinearizableBarrier.noOpRound(commands -> {
            submittedRounds.incrementAndGet();

            return engine.apply(commands);
        }, READ_TIMEOUT);
        var open = new ArrayList<Option<Promise<Unit>>>();
        var issuedBy = new int[readers];
        var appliedAtIssue = new int[readers];
        var ownRound = new int[readers];
        var failures = new ArrayList<String>();
        var succeeded = 0;
        var maxRoundsPerWait = 0;
        var step = 0;

        IntStream.range(0, readers).forEach(_ -> open.add(Option.none()));

        while (succeeded + failures.size() < readers * READS_PER_READER && step < MAX_STEPS) {
            for (int reader = 0; reader < readers; reader++) {
                var firstStep = arrival == Arrival.TOGETHER ? 0 : reader % stepsPerSoloRead;

                if (open.get(reader).isEmpty() && issuedBy[reader] < READS_PER_READER && step >= firstStep) {
                    appliedAtIssue[reader] = cluster.appliedRounds();
                    ownRound[reader] = submittedRounds.get() + 1;
                    open.set(reader, Option.some(barrier.awaitRound("arc", 0)));
                    issuedBy[reader]++;
                }
            }

            cluster.exchange();
            step++;

            var appliedRounds = cluster.appliedRounds();

            for (int reader = 0; reader < readers; reader++) {
                if (ownRound[reader] <= appliedRounds) {
                    open.get(reader).onPresent(LinearizableBarrierSlotBoundTest::awaitCompletion);
                }

                var read = open.get(reader).filter(Promise::isResolved);

                if (read.isPresent()) {
                    var failuresBefore = failures.size();

                    read.onPresent(promise -> promise.await().onFailure(cause -> failures.add(cause.message())));
                    open.set(reader, Option.none());
                    succeeded += failures.size() == failuresBefore ? 1 : 0;
                    maxRoundsPerWait = Math.max(maxRoundsPerWait, appliedRounds - appliedAtIssue[reader]);
                }
            }
        }

        cluster.drainToQuiet();

        return new Measure(readers, arrival, succeeded, List.copyOf(failures), cluster.decidedSlots(), submittedRounds.get(),
                           maxRoundsPerWait, step);
    }

    /// The first round submitted after the read was issued is applied, so only continuations stand between the read and its
    /// end. A read that needs a further round fails here: that round takes steps, and no step runs during this wait.
    /// The outcome is left to the caller, which records a failed read.
    private static void awaitCompletion(Promise<Unit> read) {
        read.await(SETTLE_TIMEOUT);
        assertThat(read.isResolved()).as("WAIT BOUND: a read ends with the first round submitted after it was issued").isTrue();
    }

    private record Delivery(int source, int target, ProtocolMessage message) {}

    private static final class CountingStore extends KVStore<AetherKey, AetherValue> {
        final AtomicInteger appliedBatches = new AtomicInteger();

        CountingStore() {
            super(MessageRouter.mutable(), TO_STRING_BYTES, UNUSED_DESERIALIZER);
        }

        @Override
        public <R> Result<List<R>> applyCommitted(Batch<KVCommand<AetherKey>> batch, long nextSlot) {
            appliedBatches.incrementAndGet();

            return super.applyCommitted(batch, nextSlot);
        }
    }

    private static final Serializer TO_STRING_BYTES = new Serializer() {
        @Override
        public <T> void write(ByteBuf byteBuf, T object) {
            byteBuf.writeBytes(String.valueOf(object).getBytes(StandardCharsets.UTF_8));
        }
    };

    private static final Deserializer UNUSED_DESERIALIZER = new Deserializer() {
        @Override
        public <T> T read(ByteBuf byteBuf) {
            throw new UnsupportedOperationException("unused");
        }
    };

    static final class Cluster {
        final List<RabiaEngine<KVCommand<AetherKey>>> engines = new ArrayList<>();
        private final List<CountingStore> stores = new ArrayList<>();
        private final List<NodeId> members = IntStream.range(0, CLUSTER_SIZE)
                                                      .mapToObj(index -> nodeId("voter-" + index).unwrap())
                                                      .toList();
        private final ConcurrentLinkedQueue<Delivery> emitted = new ConcurrentLinkedQueue<>();
        private final List<Decision<?>> decisions = new CopyOnWriteArrayList<>();

        Cluster() {
            IntStream.range(0, CLUSTER_SIZE).forEach(this::addNode);
        }

        private void addNode(int self) {
            var store = new CountingStore();
            var topology = new TestTopologyManager(members.get(self), CLUSTER_SIZE) {
                @Override
                public Set<NodeId> coreNodes() {
                    return Set.copyOf(members);
                }

                @Override
                public boolean isConsensusMember(NodeId id) {
                    return members.contains(id);
                }

                @Override
                public List<NodeId> topology() {
                    return members;
                }
            };
            var network = new TestClusterNetwork() {
                @Override
                public Set<NodeId> connectedPeers() {
                    return Set.copyOf(members);
                }

                @Override
                public <M extends ProtocolMessage> Unit broadcast(M message) {
                    IntStream.range(0, CLUSTER_SIZE)
                             .filter(target -> target != self)
                             .forEach(target -> emit(new Delivery(self, target, message)));

                    return Unit.unit();
                }

                @Override
                public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId id, M message) {
                    emit(new Delivery(self, members.indexOf(id), message));

                    return Promise.success(new WriteOutcome.Sent(id));
                }

                @Override
                public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId id, M message, TimeSpan offlineTtl) {
                    return send(id, message);
                }
            };
            var config = ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds())
                                       .withDecisionGapTimeout(ProtocolConfig.DEFAULT_DECISION_GAP_TIMEOUT);
            var engine = new RabiaEngine<KVCommand<AetherKey>>(topology, network, store, config, ConsensusMetrics.noop(), false,
                                                               RabiaPersistence.inMemory(), RabiaEngine.DEFAULT_PHASE_STALL_CHECK,
                                                               _ -> {});

            assertThat(engine.initializeVoters(new VoterConfiguration(0, new ClusterConfig(members))).isSuccess()).isTrue();
            stores.add(store);
            engines.add(engine);
        }

        private void emit(Delivery delivery) {
            if (delivery.message() instanceof Decision<?> decision) {
                decisions.add(decision);
            }

            emitted.add(delivery);
        }

        void start() {
            engines.forEach(engine -> engine.clusterState(ClusterStateNotification.active()));
            pumpUntil(() -> engines.stream().allMatch(RabiaEngine::isActive));
            drainToQuiet();
            decisions.clear();
            stores.forEach(store -> store.appliedBatches.set(0));
        }

        private void pumpUntil(BooleanSupplier completed) {
            for (int step = 0; step < 1_000 && !completed.getAsBoolean(); step++) {
                round();
            }

            assertThat(completed.getAsBoolean()).as("cluster starts").isTrue();
        }

        void drainToQuiet() {
            var quiet = 0;

            for (int step = 0; step < 1_000 && quiet < 3; step++) {
                round();
                quiet = emitted.isEmpty() ? quiet + 1 : 0;
            }

            assertThat(quiet).as("cluster goes quiet").isEqualTo(3);
        }

        /// For the start and the final drain, where an engine may be waiting for a timer: always pauses.
        void round() {
            exchange();
            quiesce();
        }

        /// Rounds applied on the readers' node. Exact after a step: the store applies on the engine's own thread, and a step
        /// ends with that thread settled.
        int appliedRounds() {
            return stores.getFirst().appliedBatches.get();
        }

        void exchange() {
            settle();

            var inFlight = new ArrayList<Delivery>();

            for (var delivery = emitted.poll(); delivery != null; delivery = emitted.poll()) {
                inFlight.add(delivery);
            }

            inFlight.forEach(this::deliver);
            settle();
        }

        private void settle() {
            engines.forEach(Cluster::settle);
        }

        private static void settle(RabiaEngine<KVCommand<AetherKey>> engine) {
            for (int pass = 0; pass < 8; pass++) {
                assertThat(engine.settleForTesting().await(SETTLE_TIMEOUT).isSuccess()).as("engine settles").isTrue();
            }
        }

        private static void quiesce() {
            Promise.<Unit>promise().timeout(timeSpan(QUIESCE_MILLIS).millis()).await();
        }

        @SuppressWarnings("unchecked")
        private void deliver(Delivery delivery) {
            var engine = engines.get(delivery.target());

            switch (delivery.message()) {
                case Propose<?> message -> engine.processPropose((Propose<KVCommand<AetherKey>>) message);
                case VoteRound1 message -> engine.processVoteRound1(message);
                case VoteRound2 message -> engine.processVoteRound2(message);
                case Decision<?> message -> engine.processDecision((Decision<KVCommand<AetherKey>>) message);
                case NewBatch<?> message -> engine.handleNewBatch(message);
                case SyncRequest message -> engine.handleSyncRequest(message);
                case RoundRequest message -> engine.handleRoundRequest(message);
                case ReconfigurationRequest message -> engine.reconfigurationRequest(message);
                case GenesisAnnouncement message -> engine.genesisAnnouncement(message);
                case SyncResponse<?> message -> engine.processSyncResponse((SyncResponse<KVCommand<AetherKey>>) message);
                case BatchCommitted message -> engine.handleBatchCommitted(message);
                default -> {}
            }

            // What the delivery provokes in the other engines is only emitted here; it reaches them in the next step.
            settle(engine);
        }

        /// Distinct phases decided so far, cross-checked against the batches every replica applied.
        int decidedSlots() {
            var decided = decisions.stream().map(decision -> decision.phase().value()).distinct().count();
            var withBatch = decisions.stream()
                                     .filter(decision -> !decision.value().commands().isEmpty())
                                     .map(decision -> decision.phase().value())
                                     .distinct()
                                     .count();

            stores.forEach(store -> assertThat((long) store.appliedBatches.get())
                .as("every replica applied exactly the decided batch slots")
                .isEqualTo(withBatch));

            return (int) decided;
        }

        void stop() {
            engines.forEach(engine -> engine.stop().await());
        }
    }
}
