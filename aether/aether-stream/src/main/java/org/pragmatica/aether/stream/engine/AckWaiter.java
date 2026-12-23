// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.HashSet;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.StorageId;


/// One parked append: the record at `offset` still waits for a durable copy on every replica in `requiredPeers`, and its client stops
/// waiting at `deadlineMs`.
public record AckWaiter(long offset, long deadlineMs, Set<StorageId> requiredPeers) {
    public AckWaiter {
        requiredPeers = Set.copyOf(requiredPeers);
    }

    public static AckWaiter ackWaiter(long offset, long deadlineMs, Set<StorageId> requiredPeers) {
        return new AckWaiter(offset, deadlineMs, requiredPeers);
    }

    /// `peer` holds every record up to `alignedOffset`, aligned as [AckTracker#acked] defines it.
    AckWaiter acked(StorageId peer, long alignedOffset) {
        return offset <= alignedOffset
               ? without(peer)
               : this;
    }

    /// Stops waiting for every replica that is not in `replicas`.
    AckWaiter waitingOnlyFor(Set<StorageId> replicas) {
        var kept = new HashSet<>(requiredPeers);

        kept.retainAll(replicas);

        return new AckWaiter(offset, deadlineMs, kept);
    }

    /// Stops waiting for `peer`, whatever it holds.
    AckWaiter without(StorageId peer) {
        var kept = new HashSet<>(requiredPeers);

        kept.remove(peer);

        return new AckWaiter(offset, deadlineMs, kept);
    }
}
