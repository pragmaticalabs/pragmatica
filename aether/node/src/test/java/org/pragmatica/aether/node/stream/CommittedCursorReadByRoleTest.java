// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285: [CommittedCursorRead#byRole] chooses the arm per read, by the role at that read: the consensus read on a forwarding node, the
/// node's own committed state on a core. A core never pays a consensus read, a worker never answers from a mirror that holds no checkpoint.
class CommittedCursorReadByRoleTest {
    private static final StreamCursorCheckpointKey KEY = StreamCursorCheckpointKey.streamCursorCheckpointKey("orders", 0, "group");

    private final AtomicBoolean forwarding = new AtomicBoolean(false);
    private final AtomicInteger localReads = new AtomicInteger();
    private final AtomicInteger remoteReads = new AtomicInteger();
    private final CommittedCursorRead read = CommittedCursorRead.byRole(forwarding::get, this::local, this::remote);

    private Option<StreamCursorCheckpointValue> local(StreamCursorCheckpointKey key) {
        localReads.incrementAndGet();
        return Option.none();
    }

    private Promise<Option<StreamCursorCheckpointValue>> remote(StreamCursorCheckpointKey key) {
        remoteReads.incrementAndGet();
        return Promise.success(Option.none());
    }

    /// Mutation: take the remote arm whatever the role; a core then issues a consensus read per cursor read.
    @Test
    void aCore_readsItsOwnCommittedState_andNeverTheRemoteArm() {
        read.read(KEY).await();

        assertThat(localReads.get()).as("the core's own read").isEqualTo(1);
        assertThat(remoteReads.get()).as("no consensus read on a core").isZero();
    }

    /// Mutation: take the local arm whatever the role; a worker then reads a mirror that holds no checkpoint.
    @Test
    void aForwardingNode_takesTheRemoteArm_andNeverItsOwnMirror() {
        forwarding.set(true);
        read.read(KEY).await();

        assertThat(remoteReads.get()).as("the consensus read").isEqualTo(1);
        assertThat(localReads.get()).as("never the local mirror on a worker").isZero();
    }

    /// The role is asked at every read: a core switched to forwarding at runtime reads remotely from its next read on.
    @Test
    void theRole_isAskedAtEachRead_soARuntimeSwitchChangesTheArm() {
        read.read(KEY).await();
        forwarding.set(true);
        read.read(KEY).await();

        assertThat(localReads.get()).isEqualTo(1);
        assertThat(remoteReads.get()).isEqualTo(1);
    }
}
