// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.RetentionDeclaration;
import org.pragmatica.aether.slice.RetentionDimensions;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// What a stored stream name means and when it resolves to a uid (#4470), against rows a real [KVStore] applier committed.
///
/// Invariant: a name resolves only while configuration, name row and an active definition agree on one incarnation that is not 0. Enforcer:
/// [StreamCatalog#resolve].
class StreamCatalogTest {
    private static final LeaderValue LEADER = new LeaderValue(NodeId.nodeId("core-7").unwrap(), 5L);
    private static final String ORDERS = "shop:orders:1.0.0";
    private static final StreamAddress ORDERS_ADDRESS = StreamAddress.streamAddress(ORDERS).unwrap();
    private static final StreamUid UID = StreamUid.streamUid(1L, 2L);
    private static final long INCARNATION = 11L;

    private KVStore<AetherKey, AetherValue> kvStore;
    private int sequence;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        });
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LEADER))));
    }

    @Test
    void bareAlias_isTheDefaultAddress() {
        assertThat(StreamCatalog.streamAddress("orders").map(StreamAddress::asString).unwrap()).isEqualTo("default:orders:1.0.0");
    }

    @Test
    void fullNames_ofEveryKind_areReadAsTheyAre() {
        for (var name : List.of(ORDERS, "topic:shop:orders:1.0.0", "shop:orders:1.0.0.dlq", "entity:carts")) {
            assertThat(StreamCatalog.streamAddress(name).map(StreamAddress::asString).unwrap()).isEqualTo(name);
        }
    }

    @Test
    void namesThatFitNoAddress_areRefused() {
        for (var name : List.of("My_Orders", "orders.dlq", "", "shop:orders", "topic:orders:1.0.0")) {
            assertThat(StreamCatalog.streamAddress(name).isFailure()).as("'%s'", name).isTrue();
        }
    }

    /// Every name listed for an address reads back to it, and the alias is listed only for the address it means.
    @Test
    void configNames_areTheInverseOfTheAddress() {
        assertThat(StreamCatalog.configNames(address("orders"))).containsExactly("default:orders:1.0.0", "orders");
        assertThat(StreamCatalog.configNames(address("default:orders:2.0.0"))).containsExactly("default:orders:2.0.0");
        assertThat(StreamCatalog.configNames(address(ORDERS))).containsExactly(ORDERS);
        assertThat(StreamCatalog.configNames(address("topic:default:orders:1.0.0"))).containsExactly("topic:default:orders:1.0.0");
    }

    @Test
    void resolve_answersTheUid_whenAllRowsAgree() {
        commitConfig(ORDERS, INCARNATION);
        commitCatalog(definition(INCARNATION));

        assertThat(StreamCatalog.resolve(kvStore, ORDERS).unwrap()).isEqualTo(UID);
    }

    @Test
    void resolve_isNotYet_withoutAConfiguration() {
        commitCatalog(definition(INCARNATION));

        assertNotYet();
    }

    @Test
    void resolve_isNotYet_withoutANameRow() {
        commitConfig(ORDERS, INCARNATION);

        assertNotYet();
    }

    @Test
    void resolve_isNotYet_forATombstonedDefinition() {
        commitConfig(ORDERS, INCARNATION);
        commitCatalog(definition(INCARNATION));
        commit(mutation(StreamDefKey.streamDefKey(UID), definition(INCARNATION), StreamCatalog.tombstoned(definition(INCARNATION))));

        assertNotYet();
    }

    /// The stream was deleted and created again, and the leader has not replaced the rows yet.
    @Test
    void resolve_isNotYet_whileTheDefinitionIsOfAnotherIncarnation() {
        commitConfig(ORDERS, INCARNATION + 1);
        commitCatalog(definition(INCARNATION));

        assertNotYet();
    }

    /// Equal incarnations of 0 say nothing: no create gave the stream one.
    @Test
    void resolve_isNotYet_forIncarnationZero() {
        commitConfig(ORDERS, StreamConfig.NO_INCARNATION);
        commitCatalog(definition(StreamConfig.NO_INCARNATION));

        assertNotYet();
    }

    @Test
    void definition_carriesTheConfiguration_andOnlyDeclaredLimits() {
        var declaration = StreamDeclaration.streamDeclaration(Option.some(RetentionDeclaration.retentionDeclaration(Option.some(5L),
                                                                                                                    Option.some(6L),
                                                                                                                    Option.none(),
                                                                                                                    Option.some(RetentionMode.ANY))),
                                                              Option.some(TruncationDeclaration.truncationDeclaration(Option.some(TruncationPolicy.UNTIL_CONSUMED),
                                                                                                                      Option.none())),
                                                              Option.none(),
                                                              Option.none());
        var retention = RetentionPolicy.retentionPolicy(100L, 200L, 300L, RetentionMode.ALL).withDeclared(RetentionDimensions.AGE);
        var config = StreamConfig.streamConfig(ORDERS,
                                               3,
                                               retention,
                                               "earliest",
                                               4096L,
                                               ConsistencyMode.STRONG,
                                               5,
                                               2,
                                               StreamCompression.NONE,
                                               Option.some("key-1"))
                                 .withIncarnation(INCARNATION)
                                 .withDeclaration(declaration);

        var definition = StreamCatalog.activeDefinition(ORDERS_ADDRESS, config, "streams", 77L);

        assertThat(definition).isEqualTo(StreamDefValue.streamDefValue(ORDERS_ADDRESS,
                                                                       3,
                                                                       5,
                                                                       2,
                                                                       "streams",
                                                                       Streams.RetentionPolicy.retentionPolicy(Option.some(300L),
                                                                                                               Option.none(),
                                                                                                               Option.none(),
                                                                                                               true,
                                                                                                               RetentionCombinator.ALL),
                                                                       StreamLifecycleState.ACTIVE,
                                                                       77L,
                                                                       INCARNATION,
                                                                       Streams.StreamSettings.streamSettings(4096L,
                                                                                                             ConsistencyMode.STRONG,
                                                                                                             StreamCompression.NONE,
                                                                                                             Option.some("key-1"),
                                                                                                             Option.some(declaration))));
    }

    @Test
    void definition_ofAStreamThatDeclaresNothing_hasNoLimit() {
        assertThat(definition(INCARNATION).retention()).isEqualTo(Streams.RetentionPolicy.retentionPolicy(Option.none(),
                                                                                                         Option.none(),
                                                                                                         Option.none(),
                                                                                                         false,
                                                                                                         RetentionCombinator.ANY));
    }

    private void assertNotYet() {
        StreamCatalog.resolve(kvStore, ORDERS)
                     .onSuccess(uid -> assertThat(uid).as("the name must not resolve").isNull())
                     .onFailure(cause -> assertThat(cause).isEqualTo(StreamCatalog.NotYetResolved.notYetResolved(ORDERS)))
                     .onFailure(cause -> assertThat(cause.isTransient()).isTrue());
    }

    private static StreamAddress address(String configName) {
        return StreamCatalog.streamAddress(configName).unwrap();
    }

    private static StreamDefValue definition(long incarnation) {
        return StreamCatalog.activeDefinition(ORDERS_ADDRESS, StreamConfig.streamConfig(ORDERS).withIncarnation(incarnation), "streams", 77L);
    }

    private void commitConfig(String name, long incarnation) {
        var value = StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(name).withIncarnation(incarnation), 77L);

        kvStore.process(kvStore.createBatch(List.<KVCommand<AetherKey>> of(new KVCommand.Put<>(StreamConfigKey.streamConfigKey(name), value))));
        assertThat(kvStore.get(StreamConfigKey.streamConfigKey(name))).as("precondition: the config commits").isEqualTo(Option.some(value));
    }

    private void commitCatalog(StreamDefValue definition) {
        commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(UID), Option.none(), Option.some(definition)),
               new KVCommand.Mutation<>(StreamNameIndexKey.streamNameIndexKey(ORDERS_ADDRESS),
                                        Option.none(),
                                        Option.some(StreamNameIndexValue.streamNameIndexValue(UID))));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> mutation(AetherKey key, AetherValue expected, AetherValue replacement) {
        return new KVCommand.Mutation<>(key, Option.some(expected), Option.some(replacement));
    }

    @SafeVarargs
    private void commit(KVCommand.Mutation<AetherKey, AetherValue>... mutations) {
        var transaction = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutations[0].key(),
                                                                                  "tx-" + sequence++,
                                                                                  LEADER,
                                                                                  List.of(),
                                                                                  List.of(mutations));

        kvStore.process(kvStore.createBatch(List.<KVCommand<AetherKey>> of(transaction)));
        assertThat(kvStore.get(mutations[0].key())).as("precondition: the rows commit").isEqualTo(mutations[0].replacement());
    }
}
