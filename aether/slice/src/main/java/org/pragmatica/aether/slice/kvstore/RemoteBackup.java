// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.cluster.state.kvstore.KVStore;


/// Whether the cluster has a remote backup, as committed under [BackupRemoteKey] (#2981). [#remoteBackup] answers from the
/// committed value, not from the node's own `[backup]` configuration.
///
/// Three answers, and no caller may fold two of them together: [#ABSENT] is not [#NO_REMOTE].
public enum RemoteBackup {
    /// Nothing readable is committed: no leader has written the key yet, or its value is one this build does not know.
    ABSENT,
    /// The cluster has no remote backup.
    NO_REMOTE,
    /// The cluster has a remote backup.
    REMOTE;
    /// The committed answer. A state this build does not know, or a value of another type, reads as [#ABSENT], never as
    /// [#NO_REMOTE].
    ///
    /// Lock-free ([KVStore#peekTyped]). During a reset or a snapshot install the key can read absent.
    public static RemoteBackup remoteBackup(KVStore<AetherKey, AetherValue> kvStore) {
        return kvStore.peekTyped(BackupRemoteKey.INSTANCE, BackupRemoteValue.class)
                      .map(BackupRemoteValue::state)
                      .map(RemoteBackup::fromState)
                      .or(ABSENT);
    }
    private static RemoteBackup fromState(BackupRemoteState state) {
        return switch (state) {
            case NO_REMOTE -> NO_REMOTE;
            case REMOTE -> REMOTE;
            case UNKNOWN -> ABSENT;
        };
    }
}
