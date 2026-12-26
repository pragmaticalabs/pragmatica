// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia.infrastructure;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

import org.pragmatica.cluster.metrics.MetricsCodecs;
import org.pragmatica.cluster.net.local.LocalNetwork;
import org.pragmatica.cluster.net.local.LocalNetwork.FaultInjector;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KvstoreCodecs;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.net.NetCodecs;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.rabia.ConsensusMetrics;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.rabia.RabiaCodecs;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage;
import org.pragmatica.consensus.rabia.ResponderState;
import org.pragmatica.consensus.rabia.SyncedState;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster.StringKey;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.TcpCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;

/// A real three-node Rabia cluster (real engines, real `KVStore`, in-process `LocalNetwork`) that can be stopped and
/// restarted from an OLDER checkpoint, which is the crash scenario the worker-replica-feed design's anchor exists for.
///
/// A node keeps no consensus state across a restart, so a crashed cluster is rebuilt from a copy of its state that is older than
/// its last commit, and the slots after that copy are gone from its history. Restarting
/// every node from such a checkpoint and committing different values reuses slots with different content under the SAME cluster
/// (there is no incarnation key in this harness, as in a crash restart where none is written).
///
/// Usage: start a generation, commit, [pauseAndCheckpoint] at the chosen moment, resume, commit more, [close] (the crash), then
/// start a second generation seeded with the checkpoints and commit different values. Every node's store records what it applied as
/// `(slot, batchId, commands)`, so the histories of the two generations can be compared slot by slot.
public final class OlderCheckpointCluster {
    private static final String LINEAGE = "one-lineage";

    public static final int SIZE = 3;
    private static final long BOUND_MILLIS = 15_000;

    /// One applied batch as a core recorded it: the slot, the batch id, the commands.
    public record Applied(long slot, String batchId, List<KVCommand<StringKey>> commands) {}

    /// A `KVStore` that records every committed batch. Recording at `processCommitted` is the position the real ring appends at.
    public static final class RecordingStore extends KVStore<StringKey, String> {
        private final List<Applied> applied = new CopyOnWriteArrayList<>();

        /// One cluster identity across both generations: a constant tag, so a restart is a restart under the SAME incarnation (the scenario the
        /// replica anchor exists for). The replica ring records and serves under it.
        private static final org.pragmatica.cluster.state.kvstore.IncarnationSource ONE_IDENTITY = new org.pragmatica.cluster.state.kvstore.IncarnationSource() {
            @Override
            public org.pragmatica.cluster.state.kvstore.IncarnationTag read(java.util.function.Function<StructuredKey, Object> lookup) {
                return org.pragmatica.cluster.state.kvstore.IncarnationTag.incarnationTag(1, "one-identity", LINEAGE);
            }

            @Override
            public boolean isIncarnationKey(StructuredKey key) {
                return false;
            }
        };

        RecordingStore(MessageRouter router, SliceCodec codec) {
            super(router, codec, codec, org.pragmatica.cluster.state.kvstore.ReplicaKeyFilter.includeAll(), ONE_IDENTITY, org.pragmatica.cluster.state.kvstore.CommitRing.DEFAULT_BUDGET_BYTES);
        }

        @Override
        public <R> List<R> processCommitted(Batch<KVCommand<StringKey>> batch, long nextSlot) {
            var results = super.<R> processCommitted(batch, nextSlot);

            // Recorded after the store (revision, ring) has the batch: the cluster's commit() waits on this list, and callers then read the ring.
            applied.add(new Applied(nextSlot - 1, batch.id().toString(), batch.commands()));

            return results;
        }

        public List<Applied> applied() {
            return List.copyOf(applied);
        }
    }

    /// One node of a generation.
    public record Node(NodeId id,
                       RabiaEngine<KVCommand<StringKey>> engine,
                       RecordingStore store,
                       MessageRouter.MutableRouter router) {}

    private final LocalNetwork network;
    private final Map<NodeId, Node> nodes = new LinkedHashMap<>();
    private final Map<NodeId, MessageRouter.MutableRouter> routers = new LinkedHashMap<>();
    private final Map<NodeId, SyncedState<KVCommand<StringKey>>> seeds;
    /// The last sync answer each node gave while [#answersHeld].
    private final Map<NodeId, SyncedState<KVCommand<StringKey>>> heldAnswers = new ConcurrentHashMap<>();
    /// While set, sync answers are kept in [#heldAnswers] and reach no engine: the harness reads a checkpoint from them, and a
    /// restarted node hears only its seed, never the empty answer of a peer that is not seeded yet.
    private volatile boolean answersHeld;

    private OlderCheckpointCluster(Map<NodeId, SyncedState<KVCommand<StringKey>>> seeds) {
        this.seeds = seeds;
        answersHeld = !seeds.isEmpty();
        network = new LocalNetwork(topology(NodeInfo.nodeInfo(NodeId.randomNodeId(), nodeAddress("localhost", 8090).unwrap())),
                                   routers,
                                   new FaultInjector());
        for (var i = 1; i <= SIZE; i++) {
            addNode(NodeId.nodeId("node-" + i).unwrap());
        }
        network.start();
    }

    /// A first generation: empty nodes.
    public static OlderCheckpointCluster fresh() {
        return new OlderCheckpointCluster(Map.of());
    }

    /// A restarted generation: every node starts from the given checkpoint (the state its cluster is rebuilt from).
    public static OlderCheckpointCluster restartedFrom(Map<NodeId, SyncedState<KVCommand<StringKey>>> checkpoints) {
        return new OlderCheckpointCluster(Map.copyOf(checkpoints));
    }

    /// All three nodes are core members. The stock `TestTopologyManager` reports only itself as a core node, which makes every engine a
    /// one-voter electorate that decides alone; a cluster that is to agree needs the electorate to be the three of them.
    private static TopologyManager topology(NodeInfo self) {
        var ids = java.util.stream.IntStream.rangeClosed(1, SIZE).mapToObj(index -> NodeId.nodeId("node-" + index).unwrap()).toList();

        return new TopologyManager() {
            @Override
            public NodeInfo self() {
                return self;
            }

            @Override
            public Option<NodeInfo> get(NodeId id) {
                return Option.some(NodeInfo.nodeInfo(id, nodeAddress("localhost", 8090).unwrap()));
            }

            @Override
            public int clusterSize() {
                return SIZE;
            }

            @Override
            public Option<NodeId> reverseLookup(java.net.SocketAddress socketAddress) {
                return Option.none();
            }

            @Override
            public org.pragmatica.lang.Promise<Unit> start() {
                return org.pragmatica.lang.Promise.unitPromise();
            }

            @Override
            public org.pragmatica.lang.Promise<Unit> stop() {
                return org.pragmatica.lang.Promise.unitPromise();
            }

            @Override
            public org.pragmatica.lang.io.TimeSpan pingInterval() {
                return timeSpan(1).seconds();
            }

            @Override
            public org.pragmatica.lang.io.TimeSpan helloTimeout() {
                return timeSpan(5).seconds();
            }

            @Override
            public Option<NodeState> getState(NodeId id) {
                return Option.some(NodeState.discovered(self));
            }

            @Override
            public List<NodeId> topology() {
                return ids;
            }
        };
    }

    private void addNode(NodeId id) {
        var router = MessageRouter.mutable();
        var codec = codec();
        var store = new RecordingStore(router, codec);
        var engine = new RabiaEngine<>(topology(NodeInfo.nodeInfo(id, nodeAddress("localhost", 8090).unwrap())),
                                       network,
                                       store,
                                       ProtocolConfig.testConfig(),
                                       ConsensusMetrics.noop(),
                                       false);

        router.addRoute(ClusterStateNotification.class, engine::clusterState);
        routers.put(id, router);
        nodes.put(id, new Node(id, engine, store, router));
        network.addNode(id, handler(engine));
    }

    @SuppressWarnings("unchecked")
    private Consumer<RabiaProtocolMessage> handler(RabiaEngine<KVCommand<StringKey>> engine) {
        return message -> {
            switch (message) {
                case RabiaProtocolMessage.Synchronous.Propose<?> propose -> engine.processPropose((RabiaProtocolMessage.Synchronous.Propose<KVCommand<StringKey>>) propose);
                case RabiaProtocolMessage.Synchronous.VoteRound1 vote -> engine.processVoteRound1(vote);
                case RabiaProtocolMessage.Synchronous.VoteRound2 vote -> engine.processVoteRound2(vote);
                case RabiaProtocolMessage.Synchronous.Decision<?> decision -> engine.processDecision((RabiaProtocolMessage.Synchronous.Decision<KVCommand<StringKey>>) decision);
                case RabiaProtocolMessage.Synchronous.SyncResponse<?> response -> deliverAnswer(engine, (RabiaProtocolMessage.Synchronous.SyncResponse<KVCommand<StringKey>>) response);
                case RabiaProtocolMessage.Asynchronous.SyncRequest request -> engine.handleSyncRequest(request);
                case RabiaProtocolMessage.Asynchronous.SyncRejected rejected -> engine.handleSyncRejected(rejected);
                case RabiaProtocolMessage.Asynchronous.RoundRequest request -> engine.handleRoundRequest(request);
                case RabiaProtocolMessage.Asynchronous.ReconfigurationRequest request -> engine.reconfigurationRequest(request);
                case RabiaProtocolMessage.Asynchronous.GenesisAnnouncement announcement -> engine.genesisAnnouncement(announcement);
                case RabiaProtocolMessage.Asynchronous.NewBatch<?> newBatch -> engine.handleNewBatch((RabiaProtocolMessage.Asynchronous.NewBatch<KVCommand<StringKey>>) newBatch);
                case RabiaProtocolMessage.Asynchronous.BatchCommitted committed -> engine.handleBatchCommitted(committed);
                // Rabia W1 RG records: not routed until the engine wave.
                case RabiaProtocolMessage.Asynchronous.VoterHeartbeat _, RabiaProtocolMessage.Asynchronous.SyncMetaReq _,
                     RabiaProtocolMessage.Asynchronous.SyncMetaResp _, RabiaProtocolMessage.Asynchronous.SnapshotReq _,
                     RabiaProtocolMessage.Asynchronous.SnapshotResp _ -> {}
            }
        };
    }

    private void deliverAnswer(RabiaEngine<KVCommand<StringKey>> engine, RabiaProtocolMessage.Synchronous.SyncResponse<KVCommand<StringKey>> response) {
        if (answersHeld) {
            heldAnswers.put(response.sender(), response.state());
        } else {
            engine.processSyncResponse(response);
        }
    }

    private static SliceCodec codec() {
        var codecs = new ArrayList<SliceCodec.TypeCodec<?>>();

        codecs.addAll(ConsensusCodecs.CODECS);
        codecs.addAll(RabiaCodecs.CODECS);
        codecs.addAll(NetCodecs.CODECS);
        codecs.addAll(TcpCodecs.CODECS);
        codecs.addAll(KvstoreCodecs.CODECS);
        codecs.addAll(MetricsCodecs.CODECS);
        codecs.addAll(InfrastructureCodecs.CODECS);

        return SliceCodec.sliceCodec(frameworkCodecs(), codecs);
    }

    public Node node(int index) {
        return nodes.get(NodeId.nodeId("node-" + index).unwrap());
    }

    public Collection<Node> nodes() {
        return List.copyOf(nodes.values());
    }

    /// Starts every engine and waits until all are active.
    public OlderCheckpointCluster awaitActive() {
        nodes.values().forEach(node -> node.engine().start());
        awaitCondition("every node is active", this::seededAndActive);
        answersHeld = false;

        return this;
    }

    private boolean seededAndActive() {
        nodes.values().stream().filter(node -> !node.engine().isActive()).forEach(this::offerSeed);

        return nodes.values().stream().allMatch(node -> node.engine().isActive());
    }

    /// Hands a restarted node its checkpoint as the COLD answer of both peers. Offered until the node is active: an engine drops
    /// answers that arrive before its sync round is open.
    private void offerSeed(Node node) {
        Option.option(seeds.get(node.id()))
              .onPresent(seed -> peersOf(node).forEach(peer -> node.engine()
                                                                   .processSyncResponse(new RabiaProtocolMessage.Synchronous.SyncResponse<>(peer, seed, ResponderState.COLD))));
    }

    private List<NodeId> peersOf(Node node) {
        return nodes.keySet().stream().filter(id -> !id.equals(node.id())).toList();
    }

    /// Commits one `Put` through `node-1` and waits until every node has applied it.
    public OlderCheckpointCluster commit(String key, String value) {
        var before = node(1).store().applied().size();

        node(1).engine()
               .apply(List.of(new KVCommand.Put<>(new StringKey(key), value)))
               .await(timeSpan(10).seconds())
               .onFailure(cause -> {
                   throw new AssertionError("commit failed: " + cause);
               });
        awaitCondition(() -> "every node applied the batch; applied counts " + appliedCounts(),
                       () -> nodes.values().stream().allMatch(node -> node.store().applied().size() > before));

        return this;
    }

    private String appliedCounts() {
        return nodes.values().stream().map(node -> node.id().id() + "=" + node.store().applied().size() + (node.engine().isActive() ? " active" : " inactive")).toList().toString();
    }

    /// Asks every node for its state on behalf of a peer, and checks the answers received so far.
    private boolean checkpointsDescribeTheFrontier() {
        nodes.values().forEach(node -> node.engine().handleSyncRequest(new RabiaProtocolMessage.Asynchronous.SyncRequest(peersOf(node).getFirst())));

        return nodes.values().stream().allMatch(node -> answeredPhase(node) == frontier(node));
    }

    private long answeredPhase(Node node) {
        return Option.option(heldAnswers.get(node.id())).map(state -> state.lastCommittedPhase().value()).or(-1L);
    }

    private static long frontier(Node node) {
        var applied = node.store().applied();

        return applied.isEmpty() ? 0 : applied.getLast().slot() + 1;
    }

    private String frontiers() {
        return nodes.values().stream().map(node -> node.id().id() + " applied-frontier=" + frontier(node) + " answered=" + answeredPhase(node)).toList().toString();
    }

    /// Pauses every node (quorum loss), reads each node's state from its sync answer, and resumes.
    /// The checkpoints are the engines' own states at this moment, which a later restart is seeded with.
    public Map<NodeId, SyncedState<KVCommand<StringKey>>> pauseAndCheckpoint() {
        heldAnswers.clear();
        answersHeld = true;
        routers.values().forEach(router -> router.route(ClusterStateNotification.passive()));
        awaitCondition("every node paused", () -> nodes.values().stream().allMatch(node -> node.engine().isPaused()));
        // A commit may still be settling when the pause lands: wait for the answers to describe the applied frontier.
        awaitCondition(() -> "every node answered with its pause-time state; frontiers " + frontiers(), this::checkpointsDescribeTheFrontier);
        var checkpoints = Map.copyOf(heldAnswers);

        answersHeld = false;
        routers.values().forEach(router -> router.route(ClusterStateNotification.active()));
        awaitCondition("every node resumed", () -> nodes.values().stream().allMatch(node -> node.engine().isActive()));

        return checkpoints;
    }

    /// The crash: the engines stop; the checkpoints were taken earlier.
    public void close() {
        nodes.values().forEach(node -> node.engine().stop().await(timeSpan(10).seconds()));
    }

    public static void awaitCondition(String what, BooleanSupplier condition) {
        awaitCondition(() -> what, condition);
    }

    public static void awaitCondition(java.util.function.Supplier<String> what, BooleanSupplier condition) {
        var deadline = System.nanoTime() + BOUND_MILLIS * 1_000_000L;

        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting: " + what.get());
            }
            LockSupport.parkNanos(5_000_000L);
        }
    }
}
