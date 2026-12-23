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

    /// Parks the append at `offset`. The caller must pass an offset above every offset already parked; this is not checked.
    ///
    /// This is the `pend` part of the model's `OwnerAppend`, which is on [PartitionEngine] with its admission guard.
    public AckTracker register(long offset, long deadlineMs, OwnerView view) {
        return withWaiters(Stream.concat(waiters.stream(), Stream.of(ackWaiter(offset, deadlineMs, requiredPeers(view)))));
    }

    /// The replicas a new append waits for: every other in-sync member and every replica being added, whatever `cf` is. A member of the in-sync
    /// set holds every published record, so a later raise of `cf` finds the copies already there. Empty only while the owner is alone in the
    /// in-sync set and nothing is being added.
    Set<StorageId> requiredPeers(OwnerView view) {
        var peers = new HashSet<>(view.isr());

        peers.addAll(pendingFrom.keySet());
        peers.remove(view.self());

        return peers;
    }

    /// Replica `peer` holds every record of the owner's log up to `alignedOffset`. The caller has matched the ack to this owner's stream life
    /// and epoch.
    ///
    /// **Aligned** means: `alignedOffset` is no further than the replica's log follows the owner's epoch starts, as the replica acknowledged in
    /// the current epoch after aligning its log against an owner history that includes the start of that epoch. The replica's bare log length
    /// is never an aligned offset, and an equal epoch number alone does not make it one. This class cannot check alignment: passing an aligned
    /// offset is the caller's duty.
    ///
    /// This is the `pend` part of the step. [PartitionEngine] holds the guard on role, stream life and epoch.
    ///
    /// ```tla StreamPartition:OwnerReceiveAck
    /// OwnerReceiveAck(o, msg) ==
    ///   /\ up[o]
    ///   /\ msg \in msgs /\ msg.type = "ReplicateAck" /\ msg.to = o
    ///   /\ role[o] = "Owner"
    ///   /\ (Mut = "no_uid" \/ msg.uid = localUid[o])
    ///   /\ msg.ep = localEp[o]
    ///   /\ pend' = { IF p.owner = o /\ p.uid = msg.uid /\ p.ep = msg.ep /\ p.off <= msg.off
    ///                THEN [p EXCEPT !.reqPeers = @ \ {msg.from}]
    ///                ELSE p : p \in pend }
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt,
    ///                  leaseAnc, floor, nodeFloor, msgs, acked, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
    public AckTracker acked(StorageId peer, long alignedOffset) {
        return withWaiters(waiters.stream().map(waiter -> waiter.acked(peer, alignedOffset)));
    }

    /// First phase of an ISR expand: from now on every append also waits for `candidate`. The records up to `highOffset`, the owner's high
    /// offset now, do not, which is why [#mayFinishExpand] asks for them.
    ///
    /// The keys of `pendingFrom` are the model's `pendingIsr`. [PartitionEngine] holds the guards: the role, life and epoch as for any ack, and
    /// `durable[cand] >= hw[o]`, which it checks on the offset of the ack that begins the expand, aligned as [#acked] defines it.
    ///
    /// ```tla StreamPartition:BeginIsrExpand
    /// \* Phase 1 enters pendingIsr once durable[cand] >= hw[o] and records
    /// \* pendingFrom[o][cand] = Len(log[o]) so records appended before Begin must reach cand before Finish.
    /// BeginIsrExpand(o, cand) ==
    ///   /\ AllowIsrChange
    ///   /\ up[o] /\ role[o] = "Owner"
    ///   /\ cand \notin View(o).isr /\ cand \notin pendingIsr[o]
    ///   /\ IF OwnHistory THEN AckKnown(o, cand, hw[o])
    ///      ELSE /\ up[cand] /\ role[cand] \in {"FollowerCatchup", "FollowerInSync"}
    ///           /\ localUid[o] = localUid[cand] /\ localEp[o] = localEp[cand]
    ///           /\ Counted(o, cand) >= hw[o]
    ///   /\ pendingIsr' = [pendingIsr EXCEPT ![o] = @ \cup {cand}]
    ///   /\ pendingFrom' = [pendingFrom EXCEPT ![o][cand] = Len(log[o])]
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, hw, cutGen, promoStart, fencedAt, leaseAnc, floor,
    ///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
    public AckTracker beginExpand(StorageId candidate, long highOffset) {
        var pending = new HashMap<>(pendingFrom);

        pending.put(candidate, highOffset);

        return ackTracker(waiters, pending);
    }

    /// Whether `candidate`, aligned and durable up to `candidateAlignedOffset`, holds every record that could already have been published
    /// without it: it is being added, and has reached both the high watermark and the high offset its expand began at.
    ///
    /// `candidateAlignedOffset` is aligned as [#acked] defines it. The candidate's bare log length must not be passed: a log as long as the
    /// owner's may end in records of an older epoch. This class cannot tell the two apart.
    ///
    /// This is the `pendingIsr` and `durable` guard of the step. The committed step is admitted by the expand row of `PartitionMetaTransitions`;
    /// [PartitionEngine] joins the two with a proposal.
    ///
    /// ```tla StreamPartition:FinishIsrExpand
    /// \* Phase 2 commits cand into PartitionMeta.isr once durable >= Max2(hw, pendingFrom)
    /// \* and immediately advances owner's applied index so subsequent appends see cand in View(o).isr.
    /// FinishIsrExpand(o, cand) ==
    ///   /\ AllowIsrChange /\ ~AsyncExpand
    ///   /\ Len(hist) < MaxHist - 1
    ///   /\ up[o] /\ role[o] = "Owner"
    ///   /\ applied[o] = Len(hist)
    ///   /\ cand \in Nodes /\ cand # o /\ cand \notin LastMeta.isr
    ///   /\ (Mut = "expand_no_pending" \/
    ///         (cand \in pendingIsr[o] /\ LET need == Max2(hw[o], pendingFrom[o][cand])
    ///                                     IN IF OwnHistory THEN AckKnown(o, cand, need) ELSE Counted(o, cand) >= need))
    ///   /\ LastMeta.uid = localUid[o] /\ LastMeta.ep = localEp[o]
    ///   /\ hist' = Append(hist, [LastMeta EXCEPT !.isr = @ \cup {cand}])
    ///   /\ applied' = [applied EXCEPT ![o] = Len(hist) + 1]
    ///   /\ pendingIsr' = [pendingIsr EXCEPT ![o] = @ \ {cand}]
    ///   /\ pendingFrom' = [pendingFrom EXCEPT ![o][cand] = 0]
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, up, role, localUid, localEp, log, durable,
    ///                  hw, cutGen, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
    ///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut,
    ///                  crashes>>
    /// ```
    public boolean mayFinishExpand(StorageId candidate, long candidateAlignedOffset, long highWatermark) {
        return option(pendingFrom.get(candidate)).filter(from -> candidateAlignedOffset >= Math.max(highWatermark, from))
                     .isPresent();
    }

    /// Ends the expand of `candidate` without adding it: no append waits for it any more, neither a parked one nor a later one.
    ///
    /// Only for a candidate that no proposed finish can still add. Otherwise it could join the in-sync set without the records published
    /// meanwhile. This class cannot check that; [PartitionEngine] does.
    public AckTracker abandonExpand(StorageId candidate) {
        var pending = new HashMap<>(pendingFrom);

        pending.remove(candidate);

        return ackTracker(waiters.stream().map(waiter -> waiter.without(candidate)).toList(),
                          pending);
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
    ///
    /// The step is the published outcome. An unknown outcome is no step of the model: there the append is never acknowledged. `hw` advances in
    /// [AckReevaluation#highWatermark], which [PartitionEngine] applies in the same step.
    ///
    /// ```tla StreamPartition:CheckLeaseForAck
    /// \* advances hw[owner], enforces fence floor, captures ground-truth LeaseValid
    /// CheckLeaseForAck(p) ==
    ///   /\ p \in pend /\ ~p.checked
    ///   /\ up[p.owner]
    ///   /\ role[p.owner] = "Owner"
    ///   /\ localUid[p.owner] = p.uid
    ///   /\ localEp[p.owner] = p.ep
    ///   /\ localEp[p.owner] >= fencedAt[p.owner] \* fenced owner stops checks
    ///   /\ HolderLeaseOk(p.owner)
    ///   /\ durable[p.owner] >= p.off
    ///   /\ p.reqPeers = {}
    ///   \* Published only while the owner's applied ISR still has >= CF members
    ///   /\ (Mut = "resolve_below_cf" \/ Cardinality(View(p.owner).isr) >= View(p.owner).cf)
    ///   /\ pend' = (pend \ {p}) \cup { [p EXCEPT !.checked = TRUE,
    ///                                            !.validAtCheck = LeaseValid(p.owner),
    ///                                            !.cfAtCheck = (Cardinality(View(p.owner).isr) >= View(p.owner).cf),
    ///                                            !.copiesAtCheck = (damages > 0 \/ p.uid # streamUid \/ Cardinality(HoldersOf(p)) >= View(p.owner).cf)] }
    ///   /\ hw' = [hw EXCEPT ![p.owner] = Max2(@, p.off)]
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc,
    ///                  floor, nodeFloor, msgs, acked, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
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
}
