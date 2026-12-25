// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import org.pragmatica.aether.node.stream.StreamCatalogWriter;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.stream.replication.PartitionBackfill;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;


/// The three routes that start the stream catalog writer (#4470), driven through the entries [StreamAssembly#wireStreamCatalogWriter] registers.
/// The writer's own test calls its hooks by hand, so a route missing here would leave every test there green. Each test first shows that the
/// commit alone moves nothing, so what follows is the work of the route.
class StreamCatalogWiringTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String ORDERS = "shop:orders:1.0.0";
    private static final StreamConfigKey ORDERS_CONFIG = StreamConfigKey.streamConfigKey(ORDERS);

    private static final StreamConfigValue ORDERS_VALUE = StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(ORDERS).withIncarnation(11L),
                                                                                              77L);

    private final List<MessageRouter.Entry<?>> entries = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private StreamCatalogWriter writer;

    @BeforeEach
    void setUp() {
        kvStore = emptyStore();
        commitLeader();
        writer = StreamCatalogWriter.streamCatalogWriter(SELF, kvStore, this::applyToStore, OperatorWarningSink.logOnly());
        StreamAssembly.wireStreamCatalogWriter(entries, writer);
    }

    @Test
    void gainedLeadership_writesTheRowsOfExistingStreams() {
        process(putOrders());
        assertThat(isResolved()).as("control: the commit alone writes no catalog row").isFalse();
        fire(LeaderNotification.leaderChange(Option.some(SELF), true));
        assertThat(isResolved()).isTrue();
    }

    @Test
    void committedConfiguration_startsAPassOfTheLeader() {
        fire(LeaderNotification.leaderChange(Option.some(SELF), true));
        process(putOrders());
        assertThat(isResolved()).as("control: the commit alone writes no catalog row").isFalse();
        fire(new ValuePut<AetherKey, AetherValue>(putOrders(), Option.none()));
        assertThat(isResolved()).isTrue();
    }

    @Test
    void removedConfiguration_startsAPassOfTheLeader() {
        process(putOrders());
        fire(LeaderNotification.leaderChange(Option.some(SELF), true));
        var uid = StreamCatalog.resolve(kvStore, ORDERS).unwrap();
        var removal = new KVCommand.Remove<AetherKey>(ORDERS_CONFIG);

        process(removal);
        assertThat(kvStore.get(nameKey()).isPresent()).as("control: the removal alone leaves the name row").isTrue();
        fire(new ValueRemove<AetherKey, AetherValue>(removal, Option.some(ORDERS_VALUE)));
        assertThat(kvStore.get(nameKey())).isEqualTo(Option.none());
        assertThat(StreamCatalog.definition(StreamCatalog.rows(kvStore), uid).unwrap().state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
    }

    /// `gainedLeadership_writesTheRowsOfExistingStreams` is the control: the same leadership writes the rows when nothing was stopped.
    @Test
    void stoppedReplication_endsTheWriter_andALaterLeadershipStartsNothing() {
        process(putOrders());
        StreamAssembly.stopStreamReplication(writer,
                                             mock(ReplicaSetController.class),
                                             mock(PartitionBackfill.class),
                                             mock(ExecutorService.class));
        fire(LeaderNotification.leaderChange(Option.some(SELF), true));
        assertThat(isResolved()).as("a stopped writer writes no catalog row").isFalse();
    }

    /// The message router's dispatch: every route entry registered for this message's class.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void fire(Message message) {
        entries.stream()
               .flatMap(MessageRouter.Entry::entries)
               .filter(tuple -> tuple.first()
                                     .isInstance(message))
               .forEach(tuple -> ((Consumer) tuple.last()).accept(message));
    }

    private boolean isResolved() {
        return StreamCatalog.resolve(kvStore, ORDERS).isSuccess();
    }

    private static StreamNameIndexKey nameKey() {
        return StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress(ORDERS).unwrap());
    }

    private static KVCommand.Put<AetherKey, AetherValue> putOrders() {
        return new KVCommand.Put<>(ORDERS_CONFIG, ORDERS_VALUE);
    }

    private Promise<List<Object>> applyToStore(List<KVCommand<AetherKey>> commands) {
        return Promise.success(kvStore.process(kvStore.createBatch(commands)));
    }

    private void process(KVCommand<AetherKey> command) {
        kvStore.process(kvStore.createBatch(List.of(command)));
    }

    /// A `LeaderKey` is not an `AetherKey`, so the batch is raw.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader() {
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LeaderValue.leaderValue(SELF, 1L)))));
    }

    private static KVStore<AetherKey, AetherValue> emptyStore() {
        return new KVStore<>(MessageRouter.mutable(),
                             new Serializer() {
                                 @Override
                                 public <T> void write(ByteBuf buffer, T value) {}
                             },
                             new Deserializer() {
                                 @Override
                                 public <T> T read(ByteBuf buffer) {
                                     return null;
                                 }
                             });
    }
}
