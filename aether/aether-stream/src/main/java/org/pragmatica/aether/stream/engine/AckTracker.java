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
    /// This is the `pend` part of the step. The log append, the replication messages and the admission guard (role, fence, lease,
    /// `|isr| >= cf`) are PENDING-CODE Wave 2.
    ///
    /// ```tla StreamPartition:OwnerAppend
    /// OwnerAppend(o, v) ==
    ///   /\ up[o]
    ///   /\ role[o] = "Owner"
    ///   /\ localEp[o] >= fencedAt[o] \* fenced owner stops admitting new appends
    ///   /\ HolderLeaseOk(o)
    ///   /\ Cardinality(View(o).isr) >= CF
    ///   /\ Len(log[o]) < MaxLog
    ///   /\ LET u       == localUid[o]
    ///          ep      == localEp[o]
    ///          prevOff == Len(log[o])
    ///          prevEp  == LastEpOf(log[o])
    ///          off     == prevOff + 1
    ///          rec     == [uid |-> u, v |-> v, ep |-> ep]
    ///          req     == ReqPeers(o, View(o).isr, pendingIsr[o])
    ///          targets == (View(o).isr \cup pendingIsr[o]) \ {o}
    ///      IN /\ log' = [log EXCEPT ![o] = Append(@, rec)]
    ///         /\ pend' = pend \cup { [uid |-> u, owner |-> o, ep |-> ep, off |-> off,
    ///                                 v |-> v, reqPeers |-> req, checked |-> FALSE,
    ///                                 validAtCheck |-> FALSE, cfAtCheck |-> FALSE] }
    ///         /\ msgs' = msgs \cup { [type |-> "ReplicateAppend", uid |-> u, ep |-> ep,
    ///                                 from |-> o, to |-> q, prevOff |-> prevOff,
    ///                                 prevEp |-> prevEp, off |-> off, rec |-> rec,
    ///                                 leaderHw |-> hw[o], prefix |-> log'[o]] : q \in targets }
    ///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, durable,
    ///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
    ///                  nodeFloor, acked, readSnap, servedReads, servedAfterCut,
    ///                  crashes>>
    /// ```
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

    /// Replica `peer` holds every record of the owner's log up to `alignedOffset`. The caller has matched the ack to this owner's stream life
    /// and epoch.
    ///
    /// **Aligned** means: `alignedOffset` is no further than the replica's log follows the owner's epoch starts, as the replica acknowledged in
    /// the current epoch after aligning its log against an owner history that includes the start of that epoch. The replica's bare log length
    /// is never an aligned offset, and an equal epoch number alone does not make it one. This class cannot check alignment: passing an aligned
    /// offset is the caller's duty.
    ///
    /// This is the `pend` part of the step. The guard on role, stream life and epoch is PENDING-CODE Wave 2: a later step puts it in the caller.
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
    ///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
    /// The keys of `pendingFrom` are the model's `pendingIsr`. The guard `durable[cand] >= hw[o]` and the role, life and epoch guards are
    /// PENDING-CODE Wave 2: a later step puts them in the caller. The offset that guard compares is the candidate's aligned one, as [#acked]
    /// defines it.
    ///
    /// ```tla StreamPartition:BeginIsrExpand
    /// \* Phase 1 enters pendingIsr once durable[cand] >= hw[o] and records
    /// \* pendingFrom[o][cand] = Len(log[o]) so records appended before Begin must reach cand before Finish.
    /// BeginIsrExpand(o, cand) ==
    ///   /\ AllowIsrChange
    ///   /\ up[o] /\ up[cand]
    ///   /\ role[o] = "Owner" /\ role[cand] \in {"FollowerCatchup", "FollowerInSync"}
    ///   /\ localUid[o] = localUid[cand] /\ localEp[o] = localEp[cand]
    ///   /\ cand \notin View(o).isr /\ cand \notin pendingIsr[o]
    ///   /\ durable[cand] >= hw[o]
    ///   /\ pendingIsr' = [pendingIsr EXCEPT ![o] = @ \cup {cand}]
    ///   /\ pendingFrom' = [pendingFrom EXCEPT ![o][cand] = Len(log[o])]
    ///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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
    /// the proposal that joins the two is PENDING-CODE Wave 2.
    ///
    /// ```tla StreamPartition:FinishIsrExpand
    /// \* Phase 2 commits cand into PartitionMeta.isr once durable >= Max2(hw, pendingFrom)
    /// \* and immediately advances owner's applied index so subsequent appends see cand in View(o).isr.
    /// FinishIsrExpand(o, cand) ==
    ///   /\ AllowIsrChange
    ///   /\ Len(hist) < MaxHist - 1
    ///   /\ up[o] /\ role[o] = "Owner"
    ///   /\ applied[o] = Len(hist)
    ///   /\ cand \in Nodes /\ cand # o /\ cand \notin LastMeta.isr
    ///   /\ (Mut = "expand_no_pending" \/
    ///         (cand \in pendingIsr[o] /\ durable[cand] >= Max2(hw[o], pendingFrom[o][cand])))
    ///   /\ LastMeta.uid = localUid[o] /\ LastMeta.ep = localEp[o]
    ///   /\ hist' = Append(hist, [LastMeta EXCEPT !.isr = @ \cup {cand}])
    ///   /\ applied' = [applied EXCEPT ![o] = Len(hist) + 1]
    ///   /\ pendingIsr' = [pendingIsr EXCEPT ![o] = @ \ {cand}]
    ///   /\ pendingFrom' = [pendingFrom EXCEPT ![o][cand] = 0]
    ///   /\ UNCHANGED <<damaged, damages, streamUid, up, role, localUid, localEp, log, durable,
    ///                  hw, cutGen, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
    ///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut,
    ///                  crashes>>
    /// ```
    public boolean mayFinishExpand(StorageId candidate, long candidateAlignedOffset, long highWatermark) {
        return option(pendingFrom.get(candidate)).filter(from -> candidateAlignedOffset >= Math.max(highWatermark, from))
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
    ///
    /// The step is the published outcome. An unknown outcome is no step of the model: there the append is never acknowledged. Advancing `hw` is
    /// PENDING-CODE Wave 2.
    ///
    /// ```tla StreamPartition:CheckLeaseForAck
    /// \* Advances hw[owner], enforces fence floor, captures ground-truth LeaseValid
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
    ///   /\ (Mut = "resolve_below_cf" \/ Cardinality(View(p.owner).isr) >= CF)
    ///   /\ pend' = (pend \ {p}) \cup { [p EXCEPT !.checked = TRUE,
    ///                                            !.validAtCheck = LeaseValid(p.owner),
    ///                                            !.cfAtCheck = (Cardinality(View(p.owner).isr) >= CF)] }
    ///   /\ hw' = [hw EXCEPT ![p.owner] = Max2(@, p.off)]
    ///   /\ UNCHANGED <<damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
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

    private Set<StorageId> others(OwnerView view) {
        var peers = new HashSet<>(view.isr());

        peers.addAll(pendingFrom.keySet());
        peers.remove(view.self());

        return peers;
    }
}
