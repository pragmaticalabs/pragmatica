// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionEpochValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The one reader of the committed fact "a remote backup is configured" (#2981). The invariant: what cannot be read as a known state reads as
/// absent, never as "no remote", because "no remote" ends every wait for a backup.
///
/// The committed state is installed as a snapshot, the one path by which a value the applier would refuse can reach a store.
class RemoteBackupTest {
    private static RemoteBackup readWith(Map<AetherKey, AetherValue> committed) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), new NoSerializer(), new Installs(committed));

        assertThat(store.restoreSnapshot(new byte[0]).unwrap()).as("precondition: the snapshot installs").isEqualTo(Unit.unit());
        assertThat(store.snapshot()).as("precondition: the store holds it").isEqualTo(committed);

        return RemoteBackup.remoteBackup(store);
    }

    private static RemoteBackup readWith(AetherValue value) {
        return readWith(Map.of(BackupRemoteKey.INSTANCE, value));
    }

    @Test
    void noCommittedKey_readsAbsent() {
        assertThat(readWith(Map.of())).isEqualTo(RemoteBackup.ABSENT);
    }

    @Test
    void committedNoRemote_readsNoRemote() {
        assertThat(readWith(BackupRemoteValue.backupRemoteValue(BackupRemoteState.NO_REMOTE))).isEqualTo(RemoteBackup.NO_REMOTE);
    }

    @Test
    void committedRemote_readsRemote() {
        assertThat(readWith(BackupRemoteValue.backupRemoteValue(BackupRemoteState.REMOTE))).isEqualTo(RemoteBackup.REMOTE);
    }

    @Test
    void unknownState_readsAbsent() {
        assertThat(readWith(BackupRemoteValue.backupRemoteValue(BackupRemoteState.UNKNOWN))).isEqualTo(RemoteBackup.ABSENT);
    }

    @Test
    void valueOfAnotherType_readsAbsent() {
        assertThat(readWith(AdmissionEpochValue.admissionEpochValue(7L))).isEqualTo(RemoteBackup.ABSENT);
    }

    private record NoSerializer() implements Serializer {
        @Override
        public <T> void write(ByteBuf buffer, T value) {}
    }

    private record Installs(Map<AetherKey, AetherValue> committed) implements Deserializer {
        @SuppressWarnings("unchecked")
        @Override
        public <T> T read(ByteBuf buffer) {
            return (T) committed;
        }
    }
}
