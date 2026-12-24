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
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// #4334: another node's write of the same stream config, minted later than this node's create, commits first, so the applier
/// refuses this create by its stamp. Invariant pinned here: the create then answers from the committed config, as it did when the
/// life fence judged the late create: another life is a duplicate create, its own life is a success, and a removal is neither.
/// The fixture is a real [KVStore], whose own applier judges both batches.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class StreamConcurrentCreateTest {
    private static final String STREAM = "orders";
    private static final StreamConfigKey KEY = StreamConfigKey.streamConfigKey(STREAM);
    private static final long OTHER_LIFE = 5L;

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

    /// This node never applied the config, so after the refusal it cannot tell whether the committed life is the one to destroy.
    @Test
    void destroyUnmaterialized_leavesTheCommittedLife_whenThisNodeNeverAppliedOne() {
        createOwnLife();
        var life = committedLife();
        var bare = streamPartitionManager(Long.MAX_VALUE, node);

        node.raceWith(_ -> put(committedConfig()));
        bare.destroyUnmaterialized(STREAM);
        awaitSettled(bare);
        bare.close();
        assertThat(node.removes).isEqualTo(1);
        assertThat(committedLife()).isEqualTo(life);
    }

    private void createOwnLife() {
        manager.createStream(config())
               .onFailure(cause -> fail("premise: " + cause.message()));
        assertThat(committedLife()).as("premise").isNotEqualTo(-1L);
    }

    private StreamConfig committedConfig() {
        return store.getTyped(KEY, StreamConfigValue.class)
                    .map(StreamConfigValue::config)
                    .unwrap();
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
        return store.getTyped(KEY, StreamConfigValue.class)
                    .map(value -> value.config().incarnation())
                    .or(-1L);
    }

    private static KVCommand<AetherKey> put(StreamConfig config) {
        return new KVCommand.Put<AetherKey, AetherValue>(KEY, StreamConfigValue.streamConfigValue(config));
    }

    private static StreamConfig config() {
        return StreamConfig.streamConfig(STREAM, 1, RetentionPolicy.retentionPolicy(1000, 1024 * 1024, 600_000), "earliest");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void wireNotifications() {
        Consumer<ValuePut<StreamConfigKey, StreamConfigValue>> put = manager::onStreamConfigPut;
        Consumer<ValueRemove<StreamConfigKey, StreamConfigValue>> remove = manager::onStreamConfigRemove;

        router.addRoute((Class) ValuePut.class, (Consumer) put);
        router.addRoute((Class) ValueRemove.class, (Consumer) remove);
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
                raced = true;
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
