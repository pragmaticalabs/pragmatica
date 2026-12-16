// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.dht.OwnerEpochSource;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Behavioural parity for the [FencedDurableEntity]: over a fence-free engine ([OwnerEpochSource#zero]
/// + the no-op-gated [MemoryStorageEngine]) it must honour the same create / get / update / delete
/// and typed-failure contract as [InMemoryDurableEntity], proving the fenced impl is a faithful
/// [DurableEntity] independent of the epoch fence (which [FencedDurableEntityFenceTest] proves
/// separately).
class FencedDurableEntityTest {
    private static final TimeSpan AWAIT = timeSpan(5).seconds();
    private static final String KEYSPACE = "orders";

    private static DurableEntity<String, Integer, IntOp> entity() {
        return FencedDurableEntity.fencedDurableEntity(MemoryStorageEngine.memoryStorageEngine(),
                                                       OwnerEpochSource.zero(),
                                                       intSerializer(),
                                                       intDeserializer(),
                                                       KEYSPACE);
    }

    private static Serializer intSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {
                byteBuf.writeInt((Integer) object);
            }
        };
    }

    private static Deserializer intDeserializer() {
        return new Deserializer() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T read(ByteBuf byteBuf) {
                return (T) Integer.valueOf(byteBuf.readInt());
            }
        };
    }

    @Nested
    class HappyPath {
        @Test
        void create_returnsInitialState_whenKeyAbsent() {
            entity().create("a", 7)
                    .await(AWAIT)
                    .onFailure(FencedDurableEntityTest::failCause)
                    .onSuccess(state -> assertThat(state).isEqualTo(7));
        }

        @Test
        void get_returnsState_whenKeyPresent() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.get("a")
                  .await(AWAIT)
                  .onFailure(FencedDurableEntityTest::failCause)
                  .onSuccess(state -> assertThat(state.or(-1)).isEqualTo(7));
        }

        @Test
        void get_returnsEmpty_whenKeyAbsent() {
            entity().get("absent")
                    .await(AWAIT)
                    .onFailure(FencedDurableEntityTest::failCause)
                    .onSuccess(state -> assertThat(state.isPresent()).isFalse());
        }

        @Test
        void update_appliesMutatorAndReturnsNewState_whenKeyPresent() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.update("a", new IntOp.Multiply(3))
                  .await(AWAIT)
                  .onFailure(FencedDurableEntityTest::failCause)
                  .onSuccess(state -> assertThat(state).isEqualTo(21));
        }

        @Test
        void update_commitsState_soSubsequentGetSeesIt() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);
            entity.update("a", new IntOp.Add(1)).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.get("a")
                  .await(AWAIT)
                  .onFailure(FencedDurableEntityTest::failCause)
                  .onSuccess(state -> assertThat(state.or(-1)).isEqualTo(8));
        }

        @Test
        void delete_removesState_soSubsequentGetIsEmpty() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);
            entity.delete("a").await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.get("a")
                  .await(AWAIT)
                  .onFailure(FencedDurableEntityTest::failCause)
                  .onSuccess(state -> assertThat(state.isPresent()).isFalse());
        }
    }

    @Nested
    class FailurePaths {
        @Test
        void create_fails_whenKeyAlreadyExists() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.create("a", 9)
                  .await(AWAIT)
                  .onSuccess(state -> fail("expected EntityAlreadyExists, got " + state))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(EntityError.EntityAlreadyExists.class));
        }

        @Test
        void update_fails_whenKeyNotFound() {
            entity().update("absent", new IntOp.Add(1))
                    .await(AWAIT)
                    .onSuccess(state -> fail("expected EntityNotFound, got " + state))
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EntityError.EntityNotFound.class));
        }

        @Test
        void delete_fails_whenKeyNotFound() {
            entity().delete("absent")
                    .await(AWAIT)
                    .onSuccess(state -> fail("expected EntityNotFound, got " + state))
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EntityError.EntityNotFound.class));
        }
    }

    /// [FencedDurableEntity] does not override [DurableEntity#get(Object, ReadConsistency)], so these pin the
    /// interface default (#3924): no owner proof, so a LINEARIZABLE read refuses and never serves the local copy.
    @Nested
    class InterfaceDefaultConsistency {
        @Test
        void get_linearizable_refusesLinearizableUnavailable_whenNotOverridden() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.get("a", ReadConsistency.LINEARIZABLE)
                  .await(AWAIT)
                  .onSuccess(state -> fail("an interface-default LINEARIZABLE read must refuse, got " + state))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(EntityError.LinearizableUnavailable.class))
                  .onFailure(cause -> assertThat(cause.isTransient()).isTrue());
        }

        @Test
        void get_boundedStale_servesLocalRead_whenNotOverridden() {
            var entity = entity();

            entity.create("a", 7).await(AWAIT).onFailure(FencedDurableEntityTest::failCause);

            entity.get("a", ReadConsistency.BOUNDED_STALE)
                  .await(AWAIT)
                  .onFailure(FencedDurableEntityTest::failCause)
                  .onSuccess(state -> assertThat(state.or(-1)).isEqualTo(7));
        }
    }

    private static void failCause(Cause cause) {
        fail(cause.message());
    }
}
