// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskClaimKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskClaimValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The writes of a [ScheduledClaimStore] against the applier's submission stamps (#4334): the applier refuses a batch without a stamp
/// and a write stamped below the last one of its key, and the store drops the refusal, so each write is checked by its row.
class ScheduledClaimStoreTest {
    private static final NodeId A = new NodeId("a");
    private static final ScheduledTaskClaimKey KEY =
        ScheduledTaskClaimKey.scheduledTaskClaimKey("s",
                                                    Artifact.artifact("org.example:scheduled-slice:1.0.0").unwrap(),
                                                    MethodName.methodName("cleanup").unwrap());
    /// Enough writes for many of them to share a millisecond, where only the monotonic part of the stamp orders them.
    private static final int WRITES = 2_000;

    private final ScheduledClaimStore store = ScheduledClaimStore.inMemory();

    private ScheduledTaskClaimValue writeSuccessor(int index) {
        var claim = ScheduledTaskClaimValue.claimed(store.read(KEY), A, 1, "t" + index, index);

        store.write(new KVCommand.Put<>(KEY, claim)).await().unwrap();

        return claim;
    }

    @Test
    void write_ofOneKeyAgainAndAgain_isAdmittedEveryTime() {
        for (int i = 0; i < WRITES; i++) {
            var claim = writeSuccessor(i);

            assertThat(store.read(KEY)).as("write %d", i).isEqualTo(Option.some(claim));
        }
    }

    /// After a removal the key has no value, so the stamp the removal left behind judges the next write.
    @Test
    void write_afterTheKeyWasRemoved_isAdmitted() {
        for (int i = 0; i < WRITES; i++) {
            var claim = writeSuccessor(i);

            assertThat(store.read(KEY)).as("write %d", i).isEqualTo(Option.some(claim));
            store.write(new KVCommand.Remove<>(KEY)).await().unwrap();
            assertThat(store.read(KEY)).as("removal %d", i).isEqualTo(Option.none());
        }
    }
}
