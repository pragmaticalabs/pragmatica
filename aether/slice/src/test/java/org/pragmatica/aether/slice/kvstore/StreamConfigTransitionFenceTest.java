// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3564: the settings of an existing stream that no write may change are refused by the APPLIER, driven here through a real [KVStore] with
/// plain `Put`s, the only command the stream manager writes. Each refusal is paired with the change it must not refuse.
class StreamConfigTransitionFenceTest {
    private static final StreamConfigKey KEY = StreamConfigKey.streamConfigKey("orders");
    private static final long LIFE = 7L;

    private KVStore<AetherKey, AetherValue> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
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

    @Test
    void replicationFactor_changedEitherWay_isRefused() {
        assertRefused(config().withReplication(new ReplicationFactors(4, 2)));
        assertRefused(config().withReplication(new ReplicationFactors(2, 2)));
    }

    @Test
    void confirmationFactor_changedEitherWay_isRefused() {
        assertRefused(config().withReplication(new ReplicationFactors(3, 3)));
        assertRefused(config().withReplication(new ReplicationFactors(3, 1)));
    }

    @Test
    void partitionCount_changedEitherWay_isRefused() {
        assertRefused(config().withPartitions(8));
        assertRefused(config().withPartitions(2));
    }

    @Test
    void immutableKeys_changed_areRefused() {
        assertRefused(rebuilt(retention(1_000), 2_097_152, Option.none()));
        assertRefused(rebuilt(retention(1_000), config().maxEventSizeBytes(), Option.some("key-2")));
        assertRefused(config().withDeclaration(StreamDeclaration.streamDeclaration(Option.none(),
                                                                                   Option.some(TruncationDeclaration.truncationDeclaration(Option.none(),
                                                                                                                                           Option.some(60_000L))),
                                                                                   Option.none(),
                                                                                   Option.none())));
    }

    /// A refused change is refused whole: the retention that rides with it is not committed either.
    @Test
    void retentionRidingWithAFactorChange_isRefused() {
        assertRefused(rebuilt(retention(5_000), config().maxEventSizeBytes(), Option.none()).withReplication(new ReplicationFactors(3,
                                                                                                                                    1)));
    }

    /// The life fence protects no committed incarnation of 0, so this refusal is the transition rule's alone.
    @Test
    void factorChange_overACommittedLifeOfZero_isRefused() {
        var unborn = config().withIncarnation(0L);

        put(unborn);
        put(unborn.withReplication(new ReplicationFactors(3, 1)).withIncarnation(LIFE));
        assertThat(stored()).isEqualTo(unborn);
    }

    @Test
    void retentionHotAndIngress_changed_areAdmitted() {
        put(config());
        assertAdmitted(rebuilt(retention(5_000), config().maxEventSizeBytes(), Option.none()));
        assertAdmitted(config().withDeclaration(StreamDeclaration.streamDeclaration(Option.none(),
                                                                                    Option.none(),
                                                                                    Option.none(),
                                                                                    Option.some(1_000_000L))));
        assertAdmitted(config());
    }

    @Test
    void removalThenANewLifeWithOtherFactors_isAdmitted() {
        put(config());
        store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(KEY))));
        assertThat(store.get(KEY).isEmpty()).as("a stream can be destroyed").isTrue();
        assertAdmitted(config().withReplication(new ReplicationFactors(5, 1))
                             .withPartitions(8)
                             .withIncarnation(LIFE + 1));
    }

    private void assertAdmitted(StreamConfig incoming) {
        put(incoming);
        assertThat(stored()).isEqualTo(incoming);
    }

    private void assertRefused(StreamConfig incoming) {
        put(config());
        assertThat(put(incoming)).as("a refused Put answers the committed value").isEqualTo(Option.some(config()));
        assertThat(stored()).as("the committed config is untouched by %s", incoming).isEqualTo(config());
    }

    private Option<StreamConfig> put(StreamConfig config) {
        var results = store.<Option<StreamConfigValue>> process(store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(KEY,
                                                                                                                                    StreamConfigValue.streamConfigValue(config)))));

        return results.getFirst()
                      .map(StreamConfigValue::config);
    }

    private StreamConfig stored() {
        return store.getTyped(KEY, StreamConfigValue.class)
                    .map(StreamConfigValue::config)
                    .unwrap();
    }

    private static RetentionPolicy retention(long maxCount) {
        return RetentionPolicy.retentionPolicy(maxCount, 8L * 1024 * 1024, 600_000);
    }

    private static StreamConfig config() {
        return StreamConfig.streamConfig("orders",
                                         4,
                                         retention(1_000),
                                         "earliest")
                           .withReplication(new ReplicationFactors(3, 2))
                           .withIncarnation(LIFE);
    }

    private static StreamConfig rebuilt(RetentionPolicy retention, long maxEventSize, Option<String> encryptionKey) {
        var base = config();

        return new StreamConfig(base.name(),
                                base.partitions(),
                                retention,
                                base.autoOffsetReset(),
                                maxEventSize,
                                base.consistencyMode(),
                                base.replicationFactor(),
                                base.confirmationFactor(),
                                base.compression(),
                                encryptionKey,
                                base.incarnation(),
                                base.declaration());
    }
}
