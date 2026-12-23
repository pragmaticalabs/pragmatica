// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.engine.PartitionEvent.AppendRequested;
import org.pragmatica.aether.stream.engine.PartitionEvent.FenceProbed;
import org.pragmatica.aether.stream.engine.PartitionEvent.LeaseExpired;
import org.pragmatica.aether.stream.engine.PartitionEvent.LeaseRenewed;
import org.pragmatica.aether.stream.engine.PartitionEvent.LocalSyncDone;
import org.pragmatica.aether.stream.engine.PartitionEvent.LogDamaged;
import org.pragmatica.aether.stream.engine.PartitionEvent.MetaCommitted;
import org.pragmatica.aether.stream.engine.PartitionEvent.ProbeReplied;
import org.pragmatica.aether.stream.engine.PartitionEvent.RangeFetched;
import org.pragmatica.aether.stream.engine.PartitionEvent.ReplicaAck;
import org.pragmatica.aether.stream.engine.PartitionEvent.ReplicateAppend;
import org.pragmatica.aether.stream.engine.PartitionEvent.StreamTombstoned;
import org.pragmatica.aether.stream.engine.PartitionEvent.Ticked;
import org.pragmatica.aether.stream.engine.PartitionState.Closed;
import org.pragmatica.aether.stream.engine.PartitionState.Follower;
import org.pragmatica.aether.stream.engine.PartitionState.Owner;
import org.pragmatica.aether.stream.engine.PartitionState.Promoting;
import org.pragmatica.aether.stream.engine.PartitionState.Unproven;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.aether.stream.storage.StoredRecord;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue.partitionMetaValue;
import static org.pragmatica.aether.stream.engine.AckResolution.NotOwner.notOwner;
import static org.pragmatica.aether.stream.engine.OwnerView.ownerView;
import static org.pragmatica.aether.stream.engine.PartitionEffect.AppendLocal.appendLocal;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ClosePartition.closePartition;
import static org.pragmatica.aether.stream.engine.PartitionEffect.CompleteAppends.completeAppends;
import static org.pragmatica.aether.stream.engine.PartitionEffect.EmitReplicateBatch.emitReplicateBatch;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ProposeMeta.proposeMeta;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.PartitionState.Closed.closed;
import static org.pragmatica.aether.stream.engine.PartitionState.Unproven.unproven;
import static org.pragmatica.aether.stream.engine.ReplicaProgress.replicaProgress;
import static org.pragmatica.aether.stream.engine.StepResult.stepResult;
import static org.pragmatica.aether.stream.storage.StoredRecord.storedRecord;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The transition function of one partition replica (streams spec 5.1): the next state and the effects to execute, from the state and one
/// event alone. `self` is the storage this replica lives on; `leaseMarginMs` is what an owner gives up at the end of its lease
/// ([OwnerView]), and is not negative, because a negative one would let it publish past the lease. `isrLagTimeoutMs` is how long an in-sync
/// member may stay behind the owner's log without advancing before its removal is proposed; it is positive, because with none every member
/// would be late the moment a record is appended.
///
/// **Every step of an owner that can change what is published ends in [#settled]**, which decides the parked appends against the state the
/// step leaves behind. No step publishes in any other way, so the conditions of [AckTracker#reevaluate] hold for every published record.
///
/// **Not built yet.** These pairs change nothing and emit nothing:
/// - `Owner` with [ReplicaAck], the part that adds a replica to the in-sync set: an ack is counted, but begins and finishes no expand;
/// - `Owner` with [Ticked], the part that gives up a replica being added, or submits its finish again;
/// - `Owner` with [FenceProbed] and [LogDamaged]: `fencedAt` is respected, but no step sets it;
/// - `Owner` with [ReplicateAppend], [RangeFetched] and [ProbeReplied];
/// - every event in `Unproven`, `Follower` and `Promoting`. In `Closed` that is final.
public record PartitionEngine(StorageId self, long leaseMarginMs, long isrLagTimeoutMs) {
    private static final Cause NEGATIVE_LEASE_MARGIN = Causes.cause("The lease margin must not be negative");
    private static final Cause NON_POSITIVE_LAG_TIMEOUT = Causes.cause("The ISR lag timeout must be positive");

    /// The member furthest behind first; among equals the lowest id, so that the same state always gives the same proposal.
    private static final Comparator<Map.Entry<StorageId, ReplicaProgress>> FURTHEST_BEHIND = Comparator.comparing(PartitionEngine::heldOffset).thenComparing(PartitionEngine::memberId);

    public static Result<PartitionEngine> partitionEngine(StorageId self, long leaseMarginMs, long isrLagTimeoutMs) {
        return Result.all(Verify.ensure(leaseMarginMs, Verify.Is::greaterThanOrEqualTo, 0L, NEGATIVE_LEASE_MARGIN),
                          Verify.ensure(isrLagTimeoutMs, Verify.Is::positive, NON_POSITIVE_LAG_TIMEOUT))
                     .map((margin, timeout) -> new PartitionEngine(self, margin, timeout));
    }

    public StepResult step(PartitionState state, PartitionEvent event) {
        return switch (state) {
            case Owner owner -> ownerStep(owner, event);
            case Unproven _, Follower _, Promoting _, Closed _ -> unchanged(state);
        };
    }

    private StepResult ownerStep(Owner owner, PartitionEvent event) {
        return switch (event) {
            case AppendRequested request -> append(owner, request);
            case LocalSyncDone sync -> synced(owner, sync);
            case ReplicaAck ack -> acked(owner, ack);
            case MetaCommitted committed -> applied(owner, committed);
            case StreamTombstoned _ -> tombstoned(owner);
            case LeaseRenewed renewed -> renewed(owner, renewed);
            case LeaseExpired expired -> expired(owner, expired);
            case Ticked ticked -> ticked(owner, ticked);
            case FenceProbed _, LogDamaged _, ReplicateAppend _, RangeFetched _, ProbeReplied _ -> unchanged(owner);
        };
    }

    private static StepResult unchanged(PartitionState state) {
        return stepResult(state, List.of());
    }

    /// Admits the request or refuses it whole. An admitted batch gets the next offsets, one parked append per record, because each record is
    /// published on its own.
    ///
    /// The model appends one record per step; a batch is as many of its steps in a row. Its `msgs` are the [PartitionEffect.EmitReplicateBatch]
    /// effect, and its log is `highOffset`: the records themselves are written by [PartitionEffect.AppendLocal].
    ///
    /// ```tla StreamPartition:OwnerAppend
    /// OwnerAppend(o, v) ==
    ///   /\ up[o]
    ///   /\ role[o] = "Owner"
    ///   /\ localEp[o] >= fencedAt[o] \* fenced owner stops admitting new appends
    ///   /\ HolderLeaseOk(o)
    ///   /\ Cardinality(View(o).isr) >= View(o).cf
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
    ///                                 validAtCheck |-> FALSE, cfAtCheck |-> FALSE, copiesAtCheck |-> FALSE] }
    ///         /\ msgs' = msgs \cup { [type |-> "ReplicateAppend", uid |-> u, ep |-> ep,
    ///                                 from |-> o, to |-> q, prevOff |-> prevOff,
    ///                                 prevEp |-> prevEp, off |-> off, rec |-> rec,
    ///                                 leaderHw |-> hw[o], prefix |-> log'[o]] : q \in targets }
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, durable,
    ///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
    ///                  nodeFloor, acked, readSnap, servedReads, servedAfterCut,
    ///                  crashes>>
    /// ```
    private StepResult append(Owner owner, AppendRequested request) {
        return refusal(owner, request).fold(() -> admitted(owner, request),
                                            reason -> stepResult(owner,
                                                                 List.of(refuseAppend(request.requestId(), reason))));
    }

    private Option<AppendRefusal> refusal(Owner owner, AppendRequested request) {
        return request.records()
                      .isEmpty()
               ? some(AppendRefusal.NO_RECORDS)
               : ownerRefusal(view(owner, request.nowMs()));
    }

    private static Option<AppendRefusal> ownerRefusal(OwnerView view) {
        if (!view.unfenced()) {
            return some(AppendRefusal.FENCED);
        }

        if (!view.leaseHeld()) {
            return some(AppendRefusal.LEASE_NOT_HELD);
        }

        return view.isr()
                   .size() < view.cf()
               ? some(AppendRefusal.ISR_BELOW_CF)
               : none();
    }

    private StepResult admitted(Owner owner, AppendRequested request) {
        var view = view(owner, request.nowMs());
        var batch = stored(owner, request.records());
        var parked = parked(owner.acks(), batch, request.deadlineMs(), view);

        return settled(owner.withFollowers(restartedClocks(owner,
                                                           request.nowMs()))
                            .appended(batch.getLast().offset(),
                                      parked),
                       request.nowMs(),
                       appendEffects(owner, request, batch, view));
    }

    /// The lag clock of a replica that holds the whole log starts at the append it does not hold yet. Without this a partition that was idle for
    /// longer than the timeout would find every member late at the first tick after an append.
    private static Map<StorageId, ReplicaProgress> restartedClocks(Owner owner, long nowMs) {
        var progress = new HashMap<>(owner.followers());

        progress.replaceAll((_, known) -> restartedClock(known, owner, nowMs));

        return progress;
    }

    private static ReplicaProgress restartedClock(ReplicaProgress known, Owner owner, long nowMs) {
        return isBehind(known, owner)
               ? known
               : replicaProgress(known.durableOffset(), nowMs);
    }

    private static boolean isBehind(ReplicaProgress progress, Owner owner) {
        return progress.durableOffset() < owner.highOffset();
    }

    private static List<StoredRecord> stored(Owner owner, List<RawRecord> records) {
        return IntStream.range(0,
                               records.size())
                        .mapToObj(index -> stored(owner,
                                                  index,
                                                  records.get(index)))
                        .toList();
    }

    private static StoredRecord stored(Owner owner, int index, RawRecord record) {
        return storedRecord(owner.highOffset() + 1 + index, owner.epoch(), record.timestampMs(), record.payload());
    }

    private static AckTracker parked(AckTracker acks, List<StoredRecord> batch, long deadlineMs, OwnerView view) {
        var parked = acks;

        for (var record : batch) {
            parked = parked.register(record.offset(), deadlineMs, view);
        }

        return parked;
    }

    /// The batch goes to exactly the replicas its records wait for.
    private static List<PartitionEffect> appendEffects(Owner owner,
                                                       AppendRequested request,
                                                       List<StoredRecord> batch,
                                                       OwnerView view) {
        var local = appendLocal(request.requestId(),
                                owner.epoch(),
                                batch.getFirst().offset(),
                                request.records());
        var targets = owner.acks().requiredPeers(view);

        return targets.isEmpty()
               ? List.of(local)
               : List.of(local,
                         emitReplicateBatch(owner.epoch(),
                                            targets,
                                            owner.highOffset(),
                                            epochAt(owner, owner.highOffset()),
                                            batch,
                                            owner.highWatermark()));
    }

    /// The epoch that wrote the record at `offset`: the last one that starts at or below it. None for -1, the start of the log.
    private static Option<OwnerEpoch> epochAt(Owner owner, long offset) {
        return Option.from(owner.meta()
                                .epochStarts()
                                .reversed()
                                .stream()
                                .filter(start -> start.startOffset() <= offset)
                                .findFirst()).map(PartitionEpochStart::epoch);
    }

    /// A report above the high offset is cut to it: it would make a record durable before it is appended. A late one never moves the offset back.
    ///
    /// The model lets only an unfenced owner sync. Here the sync has already happened, so its report is taken as the fact it is; a fenced owner
    /// publishes nothing from it.
    ///
    /// ```tla StreamPartition:LocalAhseSync
    /// \* Only an active, unfenced Owner flushes its unsealed owner-append tail.
    /// \* A fenced or demoted ex-owner never makes an uncommitted tail durable for a fenced epoch.
    /// LocalAhseSync(n) ==
    ///   /\ up[n]
    ///   /\ role[n] = "Owner"
    ///   /\ localEp[n] >= fencedAt[n]
    ///   /\ durable[n] < Len(log[n])
    ///   /\ durable' = [durable EXCEPT ![n] = Len(log[n])]
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log, hw,
    ///                  cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
    ///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
    private StepResult synced(Owner owner, LocalSyncDone sync) {
        var durable = Math.max(owner.durableOffset(),
                               Math.min(sync.durableOffset(), owner.highOffset()));

        return settled(owner.withDurableOffset(durable), sync.nowMs(), List.of());
    }

    private StepResult acked(Owner owner, ReplicaAck ack) {
        return isCountable(owner, ack)
               ? settled(acknowledged(owner, ack), ack.nowMs(), List.of())
               : unchanged(owner);
    }

    /// Whether the ack speaks of this owner's log: the same stream life and epoch, from another replica of the partition, and of no record this
    /// owner has not written. That the acknowledged records are the owner's, and not an older epoch's of equal length, is not visible here; it is
    /// what [ReplicaAck] states by contract.
    private boolean isCountable(Owner owner, ReplicaAck ack) {
        return ack.uid()
                  .equals(owner.uid())
               && ack.epoch()
                     .equals(owner.epoch())
               && !ack.from()
                      .equals(self)
               && owner.meta()
                       .replicas()
                       .contains(ack.from())
               && ack.durableOffset() <= owner.highOffset();
    }

    private static Owner acknowledged(Owner owner, ReplicaAck ack) {
        return owner.acknowledged(progressAfter(owner.followers(), ack),
                                  owner.acks().acked(ack.from(), ack.durableOffset()));
    }

    private static Map<StorageId, ReplicaProgress> progressAfter(Map<StorageId, ReplicaProgress> followers,
                                                                 ReplicaAck ack) {
        var progress = new HashMap<>(followers);

        progress.merge(ack.from(),
                       replicaProgress(ack.durableOffset(), ack.nowMs()),
                       PartitionEngine::further);

        return progress;
    }

    private static ReplicaProgress further(ReplicaProgress known, ReplicaProgress reported) {
        return reported.durableOffset() > known.durableOffset()
               ? reported
               : known;
    }

    /// The owner's metadata moves here and nowhere else, so a proposal that was not committed leaves no trace in it. A value that is not newer
    /// than the applied one is a late duplicate and changes nothing.
    private StepResult applied(Owner owner, MetaCommitted committed) {
        return committed.meta()
                        .revision() <= owner.meta()
                                            .revision()
               ? unchanged(owner)
               : appliedNewer(owner, committed);
    }

    /// Another owner or another epoch ends this ownership in the same step: nothing parked is published any more. Otherwise the new in-sync set
    /// and `cf` decide the parked appends at once.
    private StepResult appliedNewer(Owner owner, MetaCommitted committed) {
        var meta = committed.meta();

        if (!meta.owner().equals(self)) {
            return demoted(owner, meta, offset -> notOwner(offset, meta.owner()));
        }

        return meta.epoch()
                   .equals(owner.epoch())
               ? settled(owner.withMeta(meta), committed.nowMs(), List.of())
               : demoted(owner, meta, AckResolution.OutcomeUnknown::outcomeUnknown);
    }

    /// The parked appends end as `ending` says. For a new epoch of this same replica that is an unknown outcome: "not the owner" would name the
    /// replica the client already asked.
    private static StepResult demoted(Owner owner, PartitionMetaValue meta, LongFunction<AckResolution> ending) {
        return stepResult(unproven(owner.uid(), owner.partition(), some(meta)),
                          answering(List.of(), ended(owner, ending)));
    }

    /// The parked appends are answered before the storage closes under them.
    private static StepResult tombstoned(Owner owner) {
        var effects = new ArrayList<>(answering(List.of(), ended(owner, AckResolution.OutcomeUnknown::outcomeUnknown)));

        effects.add(closePartition());

        return stepResult(closed(owner.uid(), owner.partition()),
                          effects);
    }

    private static List<AckResolution> ended(Owner owner, LongFunction<AckResolution> ending) {
        return owner.acks()
                    .waiters()
                    .stream()
                    .map(AckWaiter::offset)
                    .map(ending::apply)
                    .toList();
    }

    /// Appends parked over a lapse of the lease publish here if everything else holds. That is safe only because of what [LeaseRenewed]
    /// promises: the metadata committed before the renewal was applied first, so an owner appointed during the lapse has already ended this one.
    ///
    /// ```tla StreamPartition:RenewLease
    /// RenewLease(n) ==
    ///   /\ up[n]
    ///   /\ role[n] = "Owner"
    ///   /\ applied[n] = Len(hist)
    ///   /\ IF AllowLeaseClock THEN leaseAnc[n] <= Len(hist)
    ///      ELSE leaseAnc[n] < floor + HolderMargin
    ///   /\ leaseAnc' = [leaseAnc EXCEPT ![n] = Len(hist) + 1]
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, floor,
    ///                  nodeFloor, pend, msgs, acked, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
    private StepResult renewed(Owner owner, LeaseRenewed renewed) {
        return settled(owner.withLease(renewed.leaseExpiresAtMs()),
                       renewed.nowMs(),
                       List.of());
    }

    /// The lease ends now at the latest; an expiry never extends it. The parked appends stay parked until a renewal or their deadline.
    private StepResult expired(Owner owner, LeaseExpired expired) {
        return settled(owner.withLease(Math.min(owner.leaseExpiresAtMs(), expired.nowMs())),
                       expired.nowMs(),
                       List.of());
    }

    /// Proposes the removal of a member that lags and ends the appends whose deadline passed. The state keeps no trace of the proposal: until
    /// the metadata without the member is applied, every append still waits for it, and the next tick decides again.
    private StepResult ticked(Owner owner, Ticked ticked) {
        return settled(owner,
                       ticked.nowMs(),
                       shrink(owner, ticked.nowMs()).map(PartitionEngine::proposal).or(List.of()));
    }

    private static List<PartitionEffect> proposal(PartitionMetaValue meta) {
        return List.of(proposeMeta(meta));
    }

    /// The metadata without the member that lags most. None while the in-sync set has no more than `cf` members, whoever lags: fewer could not
    /// confirm an append. One member at a time, because the metadata table admits only that.
    ///
    /// A member is removed by its lag clock alone. That its node cannot be resolved or reached is no reason, and a member that holds the whole
    /// log is kept however long it is silent.
    ///
    /// The model removes the member and commits in one step, on the last committed metadata. Here the step is a proposal built on the applied
    /// metadata; it commits only as the next revision of exactly that value, so anything committed in between (a raise of `cf`, a move)
    /// refuses it. The parked appends stop waiting for the member when the owner applies the commit ([AckTracker#reevaluate]), not before.
    ///
    /// ```tla StreamPartition:IsrShrink
    /// IsrShrink(peer) ==
    ///   /\ AllowIsrChange
    ///   /\ Len(hist) < MaxHist - 1
    ///   /\ peer \in LastMeta.isr \ {LastMeta.owner}
    ///   /\ Cardinality(LastMeta.isr) > LastMeta.cf
    ///   /\ LastMeta.uid = streamUid
    ///   /\ LET rec == [LastMeta EXCEPT !.isr = @ \ {peer}]
    ///      IN /\ hist' = Append(hist, rec)
    ///         /\ pend' = { [p EXCEPT !.reqPeers = @ \ {peer}] : p \in pend }
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
    ///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor,
    ///                  nodeFloor, msgs, acked, readSnap, servedReads, servedAfterCut,
    ///                  crashes>>
    /// ```
    private Option<PartitionMetaValue> shrink(Owner owner, long nowMs) {
        var meta = owner.meta();

        return meta.isr()
                   .size() > meta.cf()
               ? furthestBehind(owner, nowMs).map(member -> without(meta, member))
               : none();
    }

    /// Never the owner: it has no entry among the followers.
    private Option<StorageId> furthestBehind(Owner owner, long nowMs) {
        return Option.from(owner.followers()
                                .entrySet()
                                .stream()
                                .filter(member -> owner.meta()
                                                       .isr()
                                                       .contains(member.getKey()))
                                .filter(member -> isLagging(member.getValue(),
                                                            owner,
                                                            nowMs))
                                .min(FURTHEST_BEHIND)).map(Map.Entry::getKey);
    }

    private static Long heldOffset(Map.Entry<StorageId, ReplicaProgress> member) {
        return member.getValue()
                     .durableOffset();
    }

    private static String memberId(Map.Entry<StorageId, ReplicaProgress> member) {
        return member.getKey()
                     .value();
    }

    private boolean isLagging(ReplicaProgress progress, Owner owner, long nowMs) {
        return isBehind(progress, owner) && nowMs - progress.advancedAtMs() >= isrLagTimeoutMs;
    }

    private static PartitionMetaValue without(PartitionMetaValue meta, StorageId member) {
        var isr = new HashSet<>(meta.isr());

        isr.remove(member);

        return nextWithIsr(meta, isr);
    }

    private static PartitionMetaValue nextWithIsr(PartitionMetaValue meta, Set<StorageId> isr) {
        return partitionMetaValue(meta.owner(),
                                  meta.activeOwner(),
                                  meta.epoch(),
                                  isr,
                                  meta.replicas(),
                                  meta.epochStarts(),
                                  meta.pendingFence(),
                                  meta.cf(),
                                  meta.revision() + 1);
    }

    /// Decides every parked append against the state this step leaves, raises the high watermark over what was published, and answers what
    /// ended, after `effects`. A replica the owner waits for and never heard of starts its lag clock here, so it has the whole timeout to ack.
    ///
    /// The model publishes ([AckTracker#tryResolve]) and answers in two steps; here one step does both, so nothing can come between them.
    ///
    /// ```tla StreamPartition:SendAck
    /// SendAck(p) ==
    ///   /\ p \in pend /\ p.checked
    ///   /\ up[p.owner]
    ///   /\ acked' = acked \cup { [uid |-> p.uid, ep |-> p.ep, off |-> p.off, v |-> p.v,
    ///                             validAtCheck |-> p.validAtCheck, cfAtCheck |-> p.cfAtCheck,
    ///                             copiesAtCheck |-> p.copiesAtCheck] }
    ///   /\ pend' = pend \ {p}
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt,
    ///                  leaseAnc, floor, nodeFloor, msgs, readSnap, servedReads,
    ///                  servedAfterCut, crashes>>
    /// ```
    private StepResult settled(Owner owner, long nowMs, List<PartitionEffect> effects) {
        var outcome = owner.acks().reevaluate(view(owner, nowMs));

        return stepResult(owner.withFollowers(startedClocks(owner, nowMs))
                               .resolved(outcome.highWatermark(owner.highWatermark()),
                                         outcome.acks()),
                          answering(effects, outcome.resolutions()));
    }

    private Map<StorageId, ReplicaProgress> startedClocks(Owner owner, long nowMs) {
        var progress = new HashMap<>(owner.followers());

        owner.acks()
             .requiredPeers(view(owner, nowMs))
             .forEach(peer -> progress.putIfAbsent(peer,
                                                   replicaProgress(-1, nowMs)));

        return progress;
    }

    private static List<PartitionEffect> answering(List<PartitionEffect> effects, List<AckResolution> resolutions) {
        if (resolutions.isEmpty()) {
            return effects;
        }

        var answered = new ArrayList<>(effects);

        answered.add(completeAppends(resolutions));

        return answered;
    }

    private OwnerView view(Owner owner, long nowMs) {
        return ownerView(self,
                         owner.epoch(),
                         owner.fencedAt(),
                         owner.meta().isr(),
                         owner.meta().cf(),
                         owner.durableOffset(),
                         owner.leaseExpiresAtMs(),
                         leaseMarginMs,
                         nowMs);
    }
}
