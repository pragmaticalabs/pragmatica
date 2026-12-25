// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// #2981: the committed fact "a remote backup is configured". Invariant: the key and the landing mark describe the backup, so neither is part of
/// one; `BackupEntryCodec.isBackedUp` also decides whether a write makes a backup due. Failing input: either key re-rooted under `ClusterStateKey`.
class BackupRemoteKeyTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), KvstoreCodecsSlice.CODECS);
    private static final String PREFIX = "org.pragmatica.aether.slice.kvstore.";

    private static Object roundTrip(Object value) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, value);

        return CODEC.read(buffer);
    }

    @Test
    void neitherKeyIsBackedUp_whileThePartitionMetaIs() {
        var uid = StreamUid.streamUid(11L, 22L);

        assertThat(BackupEntryCodec.isBackedUp(AetherKey.Streams.PartitionMetaKey.partitionMetaKey(uid, 0).unwrap())).as("control").isTrue();
        assertThat(BackupEntryCodec.isBackedUp(BackupRemoteKey.INSTANCE)).isFalse();
        assertThat(BackupEntryCodec.isBackedUp(AetherKey.Streams.LandingMarkKey.landingMarkKey(uid, 0).unwrap())).isFalse();
    }

    @Test
    void key_isLeaderAuthorized_andParsesOnlyItsOwnText() {
        assertThat(BackupRemoteKey.INSTANCE).isInstanceOf(LeaderAuthorizedKey.class);
        assertThat(BackupRemoteKey.INSTANCE.asString()).isEqualTo("backup-remote/current");
        assertThat(BackupRemoteKey.backupRemoteKey("backup-remote/current").unwrap()).isEqualTo(BackupRemoteKey.INSTANCE);
        assertThat(BackupRemoteKey.backupRemoteKey("backup-remote/other").isFailure()).isTrue();
    }

    @Test
    void types_holdTheirPinnedTags() {
        assertThat(SystemTags.tagFor(PREFIX + "AetherKey.BackupRemoteKey")).isEqualTo(3213);
        assertThat(SystemTags.tagFor(PREFIX + "AetherValue.BackupRemoteValue")).isEqualTo(3214);
        assertThat(SystemTags.tagFor(PREFIX + "AetherValue.BackupRemoteState")).isEqualTo(3215);
        assertThat(SystemTags.tagFor(PREFIX + "AetherValue.Streams.LandingMarkValue")).isEqualTo(3217);
    }

    @Test
    void key_roundTripsThroughTheCodec() {
        assertThat(roundTrip(BackupRemoteKey.INSTANCE)).isEqualTo(BackupRemoteKey.INSTANCE);
    }

    @Test
    void value_roundTripsThroughTheCodec_inEveryState() {
        assertThat(BackupRemoteState.values()).extracting(BackupRemoteValue::backupRemoteValue)
                                              .allSatisfy(value -> assertThat(roundTrip(value)).isEqualTo(value));
    }
}
