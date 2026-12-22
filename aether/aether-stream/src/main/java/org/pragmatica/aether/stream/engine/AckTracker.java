// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.stream.engine.AckReevaluation.ackReevaluation;
import static org.pragmatica.aether.stream.engine.AckResolution.OutcomeUnknown.outcomeUnknown;
import static org.pragmatica.aether.stream.engine.AckResolution.Published.published;
import static org.pragmatica.aether.stream.engine.AckWaiter.ackWaiter;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// The parked appends of one owner in one epoch, and the replicas it is adding to its in-sync set (streams spec 5.1). Immutable: every
/// operation returns the next tracker.
///
/// `waiters` holds one entry per appended offset, in offset order. `pendingFrom` holds, for each replica in the first phase of an ISR
/// expand, the owner's high offset when that phase began: every later append already waits for the replica, so it may join the in-sync set
/// once it holds everything up to there.
public record AckTracker(List<AckWaiter> waiters, Map<StorageId, Long> pendingFrom) {
    public AckTracker {
        waiters = List.copyOf(waiters);
        pendingFrom = Map.copyOf(pendingFrom);
    }

    public static AckTracker ackTracker(List<AckWaiter> waiters, Map<StorageId, Long> pendingFrom) {
        return new AckTracker(waiters, pendingFrom);
    }

    public static AckTracker ackTracker() {
        return new AckTracker(List.of(), Map.of());
    }

    /// Parks the append at `offset`, which must be above every offset already parked.
    public AckTracker register(long offset, long deadlineMs, OwnerView view) {
        return withWaiters(Stream.concat(waiters.stream(), Stream.of(ackWaiter(offset, deadlineMs, requiredPeers(view)))));
    }

    /// The replicas a new append waits for: every other in-sync member and every replica being added. With `cf == 1` the owner's own durable
    /// copy is the only one required.
    Set<StorageId> requiredPeers(OwnerView view) {
        return view.cf() == 1
               ? Set.of()
               : others(view);
    }

    /// Replica `peer` holds every record up to `durableOffset`. The caller has matched the ack to this owner's stream life and epoch.
    public AckTracker acked(StorageId peer, long durableOffset) {
        return withWaiters(waiters.stream().map(waiter -> waiter.acked(peer, durableOffset)));
    }

    /// First phase of an ISR expand: from now on every append also waits for `candidate`. The records up to `highOffset`, the owner's high
    /// offset now, do not, which is why [#mayFinishExpand] asks for them.
    public AckTracker beginExpand(StorageId candidate, long highOffset) {
        var pending = new HashMap<>(pendingFrom);

        pending.put(candidate, highOffset);

        return ackTracker(waiters, pending);
    }

    /// Whether `candidate`, durable up to `candidateDurable`, holds every record that could already have been published without it: it is
    /// being added, and has reached both the high watermark and the high offset its expand began at.
    public boolean mayFinishExpand(StorageId candidate, long candidateDurable, long highWatermark) {
        return option(pendingFrom.get(candidate)).filter(from -> candidateDurable >= Math.max(highWatermark, from))
                     .isPresent();
    }

    /// Decides every parked append against `view`. Called in the same step as anything that changes the view: a local sync, an ack, applied
    /// metadata, a lease change, a clock tick.
    ///
    /// A replica that committed metadata removed is no longer waited for, and a replica being added that is now in the in-sync set has
    /// finished its expand. Both follow from `view.isr()` alone, so there is no separate removal that could be forgotten.
    public AckReevaluation reevaluate(OwnerView view) {
        var current = appliedIsr(view.isr());

        return ackReevaluation(current.withWaiters(current.waiters.stream()
                                                                  .filter(waiter -> tryResolve(waiter, view).isEmpty())),
                               current.waiters.stream().flatMap(waiter -> tryResolve(waiter, view).stream()).toList());
    }

    /// How `waiter` ends now, or none while it stays parked.
    ///
    /// `|isr| >= cf` is checked at resolution and not only at admission: a removal may take the in-sync set below `cf` after the remaining
    /// members acknowledged. Such an append ends at once as unknown, because no later ack could publish it before the set is rebuilt.
    static Option<AckResolution> tryResolve(AckWaiter waiter, OwnerView view) {
        return view.isr()
                   .size() < view.cf()
               ? some(outcomeUnknown(waiter.offset()))
               : outcomeAtCf(waiter, view);
    }

    private static Option<AckResolution> outcomeAtCf(AckWaiter waiter, OwnerView view) {
        return isConfirmed(waiter, view)
               ? some(published(waiter.offset()))
               : outcomeAtDeadline(waiter, view);
    }

    private static Option<AckResolution> outcomeAtDeadline(AckWaiter waiter, OwnerView view) {
        return view.nowMs() >= waiter.deadlineMs()
               ? some(outcomeUnknown(waiter.offset()))
               : none();
    }

    private static boolean isConfirmed(AckWaiter waiter, OwnerView view) {
        return waiter.requiredPeers()
                     .isEmpty()
               && view.durableOffset() >= waiter.offset()
               && view.unfenced()
               && view.leaseHeld();
    }

    private AckTracker appliedIsr(Set<StorageId> isr) {
        var stillPending = new HashMap<>(pendingFrom);
        var relevant = new HashSet<>(isr);

        stillPending.keySet().removeAll(isr);
        relevant.addAll(pendingFrom.keySet());

        return ackTracker(waiters.stream().map(waiter -> waiter.waitingOnlyFor(relevant)).toList(),
                          stillPending);
    }

    private AckTracker withWaiters(Stream<AckWaiter> next) {
        return ackTracker(next.toList(), pendingFrom);
    }

    private Set<StorageId> others(OwnerView view) {
        var peers = new HashSet<>(view.isr());

        peers.addAll(pendingFrom.keySet());
        peers.remove(view.self());

        return peers;
    }
}
