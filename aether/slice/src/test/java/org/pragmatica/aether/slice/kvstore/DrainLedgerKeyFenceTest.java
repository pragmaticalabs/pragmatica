// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P4: the drain ledger's key is a [LeaderAuthorizedKey], so with the key ABSENT a bare `Put` of a value that does not carry the
/// value marker is dropped (the gap `LeaderAuthorized` on the value cannot close alone: it protects only once a ledger exists).
/// The in-run control puts the same kind of value under a plain key and sees it stored, so the drop is the key's arm and not a blanket refusal.
class DrainLedgerKeyFenceTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private KVStore<AetherKey, AetherValue> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    private static SliceTargetValue unmarkedValue() {
        var version = Version.version("1.0.0").unwrap();

        return new SliceTargetValue(version, 2, 1, TARGET_OWNER, "CORE_ONLY", 1000L);
    }

    private void bareValuePut(AetherKey key) {
        store.process(store.createBatch(List.of(new Put<>(key, unmarkedValue()))));
    }

    @Test
    void theKey_isLeaderAuthorized() {
        assertThat(DrainLedgerKey.INSTANCE).isInstanceOf(LeaderAuthorizedKey.class);
    }

    @Test
    void bareValuePut_underAbsentLedgerKey_isDropped_whileTheSamePutUnderAPlainKeyIsStored() {
        var plainKey = AetherKey.SliceTargetKey.sliceTargetKey(ArtifactBase.artifactBase("com.example:svc").unwrap());

        bareValuePut(plainKey);
        assertThat(store.get(plainKey).isPresent()).as("control: the same put under a plain key is stored").isTrue();

        bareValuePut(DrainLedgerKey.INSTANCE);

        assertThat(store.get(DrainLedgerKey.INSTANCE).isEmpty()).as("a bare put under the absent ledger key is dropped").isTrue();
    }
}
