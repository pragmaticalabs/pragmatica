// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// #4334: another node's write of the same stream config, minted later than this node's create, commits first, so the applier
/// refuses this create by its stamp. Invariant pinned here: the create then answers from the committed config, as it did when the
/// life fence judged the late create: another life is a duplicate create, its own life is a success, and a removal is neither.
/// A removal refused the same way is made again from the committed state (#4460): after a destroy the config is gone unless another life committed.
/// The fixture is a real [KVStore], whose own applier judges both batches.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class StreamConcurrentCreateTest {
    private static final String STREAM = "orders";
    private static final StreamConfigKey KEY = StreamConfigKey.streamConfigKey(STREAM);
    private static final long OTHER_LIFE = 5L;
    private static final String ENTITY_LOG = "entity:orders";
    private static final EntityCheckpointKey POINTER = EntityCheckpointKey.entityCheckpointKey("orders", 0);

    private final AtomicLong pointerOffset = new AtomicLong();

    private MessageRouter.MutableRouter router;
    private KVStore<AetherKey, AetherValue> store;
    private RacedNode node;
    private StreamPartitionManager manager;

    @BeforeEach
    void setUp() {
        router = MessageRouter.mutable();
        store = new KVStore<>(router, NO_SERIALIZER, NO_DESERIALIZER);
        node = new RacedNode(store);
        manager = streamPartitionManager(Long.MAX_VALUE, node);
        wireNotifications();
    }

    @AfterEach
    void tearDown() {
        manager.close();
        store.close();
    }

    @Test
    void createStream_reportsADuplicate_whenAnotherNodesNewerCreateCommittedFirst() {
        node.raceWith(_ -> put(config().withIncarnation(OTHER_LIFE)));

        manager.createStream(config())
               .onSuccess(_ -> fail("the other node's life was committed, not this one"))
               .onFailure(cause -> assertThat(cause).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS));
        assertThat(node.refusals).as("the life fence refuses the older create before its stamp is judged").isZero();
        assertThat(node.puts).as("a create that lost to another life is not submitted again").isEqualTo(1);
        assertThat(committedLife()).isEqualTo(OTHER_LIFE);
    }

    @Test
    void createStream_commitsItsLife_whenANewerRemovalCommittedFirst() {
        node.raceWith(_ -> new KVCommand.Remove<>(KEY));

        manager.createStream(config())
               .onFailure(cause -> fail("a removed stream does not exist, so the create must commit: " + cause.message()));
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.puts).isEqualTo(2);
        assertThat(committedLife()).as("the create's own life is committed").isNotEqualTo(-1L);
    }

    @Test
    void createStream_succeeds_whenANewerWriteOfItsOwnLifeCommittedFirst() {
        node.raceWith(own -> own);

        manager.createStream(config())
               .onFailure(cause -> fail("the create's own life is committed: " + cause.message()));
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.puts).isEqualTo(1);
    }

    @Test
    void destroyStream_removesTheConfig_whenANewerRepublishOfTheDestroyedLifeCommittedFirst() {
        createOwnLife();
        node.raceWith(_ -> put(committedConfig()));

        manager.destroyStream(STREAM)
               .onFailure(cause -> fail(cause.message()));
        awaitSettled(manager);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(2);
        assertThat(committedLife()).as("the destroyed life is not left committed").isEqualTo(-1L);
    }

    @Test
    void destroyStream_leavesAnotherLife_thatCommittedFirst() {
        createOwnLife();
        node.raceWithAll(List.of(new KVCommand.Remove<>(KEY), put(config().withIncarnation(OTHER_LIFE))));

        manager.destroyStream(STREAM)
               .onFailure(cause -> fail(cause.message()));
        awaitSettled(manager);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(1);
        assertThat(committedLife()).as("a life created after the destroyed one is never removed").isEqualTo(OTHER_LIFE);
    }

    @Test
    void destroyUnmaterialized_removesTheAppliedLife_whenItsNewerRepublishCommittedFirst() {
        createOwnLife();
        node.raceWith(_ -> put(committedConfig()));

        manager.destroyUnmaterialized(STREAM);
        awaitSettled(manager);
        assertThat(node.removes).isEqualTo(2);
        assertThat(committedLife()).isEqualTo(-1L);
    }

    /// #4460: a node that never applied the config learns the destroyed life from the committed state, not from its own.
    @Test
    void destroyUnmaterialized_removesTheCommittedLife_whenItsNewerRepublishCommittedFirst_andThisNodeNeverAppliedIt() {
        createOwnLife();
        node.raceWith(_ -> put(committedConfig()));

        destroyAtABareNode(STREAM);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(2);
        assertThat(committedLife()).isEqualTo(-1L);
    }

    /// #4460: the pointers of an entity log go in the submission of its config (#1657), so a newer pointer refuses the config removal too.
    @Test
    void destroyUnmaterialized_removesTheConfig_whenANewerPointerCommittedFirst_andThisNodeNeverAppliedIt() {
        createLife(ENTITY_LOG);
        node.raceWith(_ -> newerPointer());

        destroyAtABareNode(ENTITY_LOG);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(2);
        assertThat(committedLife(ENTITY_LOG)).as("the caller was told the stream is destroyed").isEqualTo(-1L);
        assertThat(pointerIsCommitted()).as("the pointers go with the config").isFalse();
    }

    @Test
    void destroyUnmaterialized_leavesAnotherLife_thatCommittedFirst_andThisNodeNeverAppliedOne() {
        createOwnLife();
        node.raceWithAll(List.of(new KVCommand.Remove<>(KEY), put(config().withIncarnation(OTHER_LIFE))));

        destroyAtABareNode(STREAM);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(1);
        assertThat(committedLife()).as("a stream created again is never removed").isEqualTo(OTHER_LIFE);
    }

    @Test
    void destroyUnmaterialized_leavesALife_thatCommittedAfterNoneWasThere() {
        node.raceWith(_ -> put(config().withIncarnation(OTHER_LIFE)));

        destroyAtABareNode(STREAM);
        assertThat(node.refusals).isEqualTo(1);
        assertThat(node.removes).isEqualTo(1);
        assertThat(committedLife()).as("nothing was there to destroy, so this life is a new one").isEqualTo(OTHER_LIFE);
    }

    /// Neither this node's mirror nor its own state names the partition count.
    @Test
    void destroyUnmaterialized_removesThePointers_whenOnlyTheCommittedReadNamesThePartitions() {
        createLife(ENTITY_LOG);
        node.commitRival(newerPointer());
        var bare = streamPartitionManager(Long.MAX_VALUE, node);

        bare.destroyUnmaterialized(ENTITY_LOG);
        awaitSettled(bare);
        bare.close();
        assertThat(committedLife(ENTITY_LOG)).isEqualTo(-1L);
        assertThat(pointerIsCommitted()).isFalse();
    }

    /// The first removal knows no partition count (no mirror is wired); the second one is made from the config read after the refusal.
    @Test
    void destroyUnmaterialized_removesThePointersOfTheConfigReadAfterTheRefusal() {
        createLife(ENTITY_LOG);
        node.commitRival(newerPointer());
        node.raceWith(_ -> put(committedConfig(ENTITY_LOG)));

        manager.destroyUnmaterialized(ENTITY_LOG);
        awaitSettled(manager);
        assertThat(node.removes).isEqualTo(2);
        assertThat(committedLife(ENTITY_LOG)).isEqualTo(-1L);
        assertThat(pointerIsCommitted()).isFalse();
    }

    /// The repeated destroy takes the path of the delete route: this node dropped its entry, so the committed config is what it destroys.
    @Test
    void destroyStream_warnsWhenEverySubmissionIsRefused_andARepeatedDestroyFinishes() {
        var lines = Collections.synchronizedList(new ArrayList<String>());
        var detach = LogCapture.warningsOf(StreamPartitionManager.class, lines);

        try {
            createLife(ENTITY_LOG);
            manager.committedConfigSource(this::mirroredConfig);
            node.raceEveryTimeWith(_ -> newerPointer());
            manager.destroyStream(ENTITY_LOG)
                   .onFailure(cause -> fail(cause.message()));
            awaitSettled(manager);
        } finally {
            detach.run();
        }
        assertThat(node.refusals).isEqualTo(3);
        assertThat(committedLife(ENTITY_LOG)).as("premise: the stream stays").isNotEqualTo(-1L);
        assertThat(lines).anyMatch(line -> line.contains(ENTITY_LOG) && line.contains("destroy it again"));

        node.stopRacing();
        manager.destroyStream(ENTITY_LOG)
               .onSuccess(_ -> fail("this node dropped its entry"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(StreamError.StreamNotFound.class));
        manager.destroyUnmaterialized(ENTITY_LOG);
        awaitSettled(manager);
        assertThat(committedLife(ENTITY_LOG)).isEqualTo(-1L);
        assertThat(pointerIsCommitted()).isFalse();
    }

    /// A node that applied no config, with its mirror of the committed state wired as in production.
    private void destroyAtABareNode(String name) {
        var bare = streamPartitionManager(Long.MAX_VALUE, node);

        bare.committedConfigSource(this::mirroredConfig);
        bare.destroyUnmaterialized(name);
        awaitSettled(bare);
        bare.close();
    }

    private Option<StreamConfig> mirroredConfig(String name) {
        return store.getTyped(StreamConfigKey.streamConfigKey(name), StreamConfigValue.class)
                    .map(StreamConfigValue::config);
    }

    private KVCommand<AetherKey> newerPointer() {
        return new KVCommand.Put<AetherKey, AetherValue>(POINTER,
                                                         EntityFoldCheckpointValue.entityFoldCheckpointValue(pointerOffset.incrementAndGet(),
                                                                                                             "ab"));
    }

    private boolean pointerIsCommitted() {
        return store.getTyped(POINTER, EntityFoldCheckpointValue.class).isPresent();
    }

    private void createOwnLife() {
        createLife(STREAM);
    }

    private void createLife(String name) {
        manager.createStream(config(name))
               .onFailure(cause -> fail("premise: " + cause.message()));
        assertThat(committedLife(name)).as("premise").isNotEqualTo(-1L);
    }

    private StreamConfig committedConfig() {
        return committedConfig(STREAM);
    }

    private StreamConfig committedConfig(String name) {
        return mirroredConfig(name).unwrap();
    }

    /// The removal is submitted beside the answer of the destroy.
    private static void awaitSettled(StreamPartitionManager destroyer) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

        while (destroyer.commitLaneCount() > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(destroyer.commitLaneCount()).as("the removal has settled").isZero();
    }

    private long committedLife() {
        return committedLife(STREAM);
    }

    private long committedLife(String name) {
        return mirroredConfig(name).map(StreamConfig::incarnation)
                                   .or(-1L);
    }

    private static KVCommand<AetherKey> put(StreamConfig config) {
        return new KVCommand.Put<AetherKey, AetherValue>(StreamConfigKey.streamConfigKey(config.name()),
                                                         StreamConfigValue.streamConfigValue(config));
    }

    private static StreamConfig config() {
        return config(STREAM);
    }

    private static StreamConfig config(String name) {
        return StreamConfig.streamConfig(name, 1, RetentionPolicy.retentionPolicy(1000, 1024 * 1024, 600_000), "earliest");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void wireNotifications() {
        Consumer<ValuePut<StreamConfigKey, StreamConfigValue>> put = manager::onStreamConfigPut;
        Consumer<ValueRemove<StreamConfigKey, StreamConfigValue>> remove = manager::onStreamConfigRemove;

        router.addRoute((Class) ValuePut.class, onConfigKey(put, ValuePut::cause));
        router.addRoute((Class) ValueRemove.class, onConfigKey(remove, ValueRemove::cause));
    }

    /// The stream manager is notified of config keys only, as its routes are in production; a pointer has another handler.
    @SuppressWarnings("rawtypes")
    private static <T> Consumer onConfigKey(Consumer<T> handler, Function<T, KVCommand<?>> cause) {
        return (Consumer<T>) notification -> notifyOfConfig(notification, handler, cause);
    }

    private static <T> void notifyOfConfig(T notification, Consumer<T> handler, Function<T, KVCommand<?>> cause) {
        if (cause.apply(notification).key() instanceof StreamConfigKey) {
            handler.accept(notification);
        }
    }

    private static final Serializer NO_SERIALIZER = new Serializer() {
        @Override
        public <T> void write(ByteBuf byteBuf, T object) {}
    };

    private static final Deserializer NO_DESERIALIZER = new Deserializer() {
        @Override
        public <T> T read(ByteBuf byteBuf) {
            throw new UnsupportedOperationException("unused");
        }
    };

    /// Both nodes mint before either write is decided: this node's first `Put` is the older one, and consensus orders it last.
    private static final class RacedNode implements ClusterNode<KVCommand<AetherKey>> {
        private final KVStore<AetherKey, AetherValue> store;
        private Function<KVCommand<AetherKey>, List<KVCommand<AetherKey>>> rival = List::of;
        private boolean raced = true;
        private boolean everyTime;
        private long slot;
        private int puts;
        private int removes;
        private int refusals;

        RacedNode(KVStore<AetherKey, AetherValue> store) {
            this.store = store;
        }

        void raceWith(UnaryOperator<KVCommand<AetherKey>> newer) {
            rival = own -> List.of(newer.apply(own));
            raced = false;
        }

        void raceEveryTimeWith(UnaryOperator<KVCommand<AetherKey>> newer) {
            raceWith(newer);
            everyTime = true;
        }

        void stopRacing() {
            raced = true;
        }

        void raceWithAll(List<KVCommand<AetherKey>> newer) {
            rival = _ -> newer;
            raced = false;
        }

        @SuppressWarnings("unchecked")
        @Override
        public synchronized <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            var own = store.createBatch(commands);

            if (commands.getFirst() instanceof KVCommand.Put<?, ?>) {
                puts++;
                commitRivalOnce(commands.getFirst());
            }

            if (commands.getFirst() instanceof KVCommand.Remove<?>) {
                removes++;
                commitRivalOnce(commands.getFirst());
            }

            return (Promise<List<R>>) (Promise<?>) store.<Object> applyCommitted(own, ++slot)
                                                        .onFailure(_ -> refusals++)
                                                        .async();
        }

        private void commitRivalOnce(KVCommand<AetherKey> own) {
            if (!raced) {
                raced = !everyTime;
                rival.apply(own)
                     .forEach(this::commitRival);
            }
        }

        private void commitRival(KVCommand<AetherKey> newer) {
            store.<Object> applyCommitted(store.createBatch(List.of(newer)), ++slot)
                 .onFailure(cause -> fail("the other node's write must be applied: " + cause.message()));
        }

        @Override
        public NodeId self() {
            return NodeId.nodeId("node-raced").unwrap();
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
    }
}
