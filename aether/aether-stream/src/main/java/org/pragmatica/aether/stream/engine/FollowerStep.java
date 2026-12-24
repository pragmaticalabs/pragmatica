// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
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
import org.pragmatica.aether.stream.engine.PartitionState.Follower;
import org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Aligning;
import org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.CatchingUp;
import org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.InSync;
import org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Lost;
import org.pragmatica.aether.stream.storage.StoredRecord;

import static org.pragmatica.aether.stream.engine.PartitionEffect.ClosePartition.closePartition;
import static org.pragmatica.aether.stream.engine.PartitionEffect.DiscardLocal.discardLocal;
import static org.pragmatica.aether.stream.engine.PartitionEffect.FetchRange.fetchRange;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.PartitionEffect.ReportCopyLost.reportCopyLost;
import static org.pragmatica.aether.stream.engine.PartitionEffect.RestartLocal.restartLocal;
import static org.pragmatica.aether.stream.engine.PartitionEffect.SendReplicaAck.sendReplicaAck;
import static org.pragmatica.aether.stream.engine.PartitionEffect.StoreCopy.storeCopy;
import static org.pragmatica.aether.stream.engine.PartitionEffect.TruncateLocal.truncateLocal;
import static org.pragmatica.aether.stream.engine.PartitionState.Closed.closed;
import static org.pragmatica.aether.stream.engine.PartitionState.Follower.follower;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Aligning.aligning;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.CatchingUp.catchingUp;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.InSync.inSync;
import static org.pragmatica.aether.stream.engine.PartitionState.SyncPhase.Lost.lost;
import static org.pragmatica.aether.stream.engine.PartitionState.Unproven.unproven;
import static org.pragmatica.aether.stream.engine.StepResult.stepResult;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The steps of [Follower]. `self` is the storage the copy lives on; `retryMs` is how long the copy waits without progress before it asks
/// again.
///
/// **What a copy keeps.** Three rules decide it, each with one enforcer:
/// - a page is applied only by the state that asked for it, and only for the one fetch still open ([#fetched]);
/// - a copy drops its records and begins higher only on the answer to its open fetch, and never while it is in the in-sync set ([#reclaimed]);
/// - only an in-sync copy acks, and only what is durable here ([#settled]).
///
/// An open fetch always asks for the record after the end of the log: it is sent only when the whole log is durable, and every step that moves
/// the end of the log closes it or replaces it. A fetch follows a sync, never overtakes it, so a record is asked for once unless an answer is late.
///
/// **No step, on purpose:** [ReplicaAck] and [ProbeReplied] are for an owner and a candidate; [LeaseRenewed] and [LeaseExpired] end nothing here.
///
/// **Not built yet:** [FenceProbed]. It is not answered, so the candidate counts this copy as silent.
record FollowerStep(StorageId self, long retryMs) {
    static FollowerStep followerStep(StorageId self, long retryMs) {
        return new FollowerStep(self, retryMs);
    }

    /// A copy begins to follow the owner of `meta`, which is not `self` and holds a place for it. Nothing heard under an earlier epoch counts:
    /// the high watermark, the open fetch and the phase start over.
    StepResult entered(StreamUid uid, int partition, PartitionMetaValue meta, LocalLog log, long nowMs) {
        return aligned(follower(uid, partition, meta, log, aligning(), -1, none(), nowMs), nowMs);
    }

    StepResult step(Follower follower, PartitionEvent event) {
        return switch (event) {
            case MetaCommitted committed -> applied(follower, committed);
            case ReplicateAppend append -> replicated(follower, append);
            case RangeFetched page -> fetched(follower, page);
            case LocalSyncDone sync -> synced(follower, sync);
            case Ticked ticked -> ticked(follower, ticked.nowMs());
            case LogDamaged damaged -> damaged(follower, damaged.nowMs());
            case StreamTombstoned _ -> gone(follower);
            case AppendRequested request -> stepResult(follower,
                                                       List.of(refuseAppend(request.requestId(), AppendRefusal.NOT_OWNER)));
            case ReplicaAck _, ProbeReplied _, FenceProbed _, LeaseRenewed _, LeaseExpired _ -> unchanged(follower);
        };
    }

    private static StepResult unchanged(Follower follower) {
        return stepResult(follower, List.of());
    }

    /// A value that is not newer than the applied one is a late duplicate and changes nothing. A lost copy stays lost while the in-sync set
    /// names it, also as the appointed owner: it holds less than it acknowledged, so it may not serve.
    private StepResult applied(Follower follower, MetaCommitted committed) {
        var meta = committed.meta();

        if (meta.revision() <= follower.meta().revision()) {
            return unchanged(follower);
        }

        if (!holdsPlace(meta)) {
            return gone(follower);
        }

        if (follower.sync() instanceof Lost) {
            return isMember(meta)
                   ? unchanged(follower.withMeta(meta))
                   : discarded(follower.withMeta(meta));
        }

        return meta.owner()
                   .equals(self)
               ? stepResult(unproven(follower.uid(), follower.partition(), some(meta)),
                            List.of())
               : followed(follower, meta, committed.nowMs());
    }

    private StepResult followed(Follower follower, PartitionMetaValue meta, long nowMs) {
        if (!meta.epoch().equals(follower.epoch())) {
            return entered(follower.uid(), follower.partition(), meta, follower.log(), nowMs);
        }

        var next = follower.withMeta(meta);

        if (next.sync() instanceof Aligning) {
            return aligned(next, nowMs);
        }

        return hasLostRecords(next)
               ? reportedLost(next, nowMs)
               : unchanged(next);
    }

    /// Cuts the log by this copy's own applied history and asks the owner for the rest. While the start of the epoch is not known, which
    /// records are foreign is not known either: an old log may be as long as the owner's and still hold other records.
    ///
    /// No ack is sent here, where the model may send one: the first answer of the owner tells how far it is, and an empty one is enough.
    ///
    /// ```tla StreamPartition:AlignAndAck
    /// \* The copy cuts its log by its own applied history and acknowledges what is left, also when there is nothing to fetch
    /// AlignAndAck(q) ==
    ///   /\ OwnHistory /\ Mut # "no_empty_ack"
    ///   /\ up[q] /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
    ///   /\ View(q).owner # q
    ///   /\ KnowsEpochStart(q)
    ///   /\ LET es         == View(q).epochStarts
    ///          agreedLen  == AgreedPrefixLen(log[q], es)
    ///          alignedDur == Min2(durable[q], agreedLen)
    ///      IN /\ log' = [log EXCEPT ![q] = TruncateTo(@, agreedLen)]
    ///         /\ durable' = [durable EXCEPT ![q] = alignedDur]
    ///         /\ hw' = [hw EXCEPT ![q] = Min2(@, alignedDur)]
    ///         /\ cutGen' = IF agreedLen < Len(log[q]) THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
    ///         /\ prom' = Promised(q, localEp[q], alignedDur, es)
    ///         /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> localUid[q], ep |-> localEp[q],
    ///                                 from |-> q, to |-> View(q).owner, off |-> alignedDur] }
    ///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, pendingIsr, pendingFrom,
    ///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend,
    ///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private StepResult aligned(Follower follower, long nowMs) {
        return knowsEpochStart(follower.meta())
               ? cut(follower,
                     follower.log().alignedTo(follower.meta().epochStarts()),
                     nowMs)
               : unchanged(follower);
    }

    private StepResult cut(Follower follower, LocalLog log, long nowMs) {
        var next = follower.withLog(log);

        if (hasLostRecords(next)) {
            return reportedLost(follower, nowMs);
        }

        var from = log.highOffset() + 1;
        var fetch = fetchRange(next.epoch(), next.owner(), from);

        return stepResult(next.withSync(catchingUp(log.highOffset())).fetching(from, nowMs),
                          log.highOffset() < follower.log()
                                                     .highOffset()
                          ? List.of(truncateLocal(from), fetch)
                          : List.of(fetch));
    }

    /// A batch after the end of the log leaves a gap, which a fetch closes. Any other batch must continue a record this copy holds, or its
    /// low end; the records it already holds are skipped, and when nothing new is left the ack is repeated, because the first one may be lost.
    ///
    /// A batch that disagrees with the log is dropped, where the model cuts the log: both sides read the epoch of a record from one committed
    /// history here, so after the alignment nothing is left to cut.
    ///
    /// ```tla StreamPartition:FollowerReceiveAppend
    /// FollowerReceiveAppend(q, msg) ==
    ///   /\ up[q]
    ///   /\ msg \in msgs /\ msg.type = "ReplicateAppend" /\ msg.to = q
    ///   /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
    ///   /\ (Mut = "no_uid" \/ msg.uid = localUid[q])
    ///   /\ msg.ep = localEp[q]
    ///   /\ msg.ep >= fencedAt[q] \* refuse appends older than probe fence floor
    ///   /\ KnowsEpochStart(q)
    ///   /\ IF Mut = "stale_append" THEN
    ///        /\ log' = [log EXCEPT ![q] = msg.prefix]
    ///        /\ durable' = [durable EXCEPT ![q] = Len(msg.prefix)]
    ///        /\ prom' = prom
    ///        /\ hw' = [hw EXCEPT ![q] = Min2(@, Len(msg.prefix))]
    ///        /\ cutGen' = [cutGen EXCEPT ![q] = @ + 1]
    ///        /\ role' = [role EXCEPT ![q] = "FollowerInSync"]
    ///        /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> msg.uid, ep |-> msg.ep,
    ///                                from |-> q, to |-> msg.from, off |-> Len(msg.prefix)] }
    ///      ELSE
    ///        /\ Len(log[q]) >= msg.prevOff
    ///        /\ IF msg.prevOff = 0 THEN TRUE ELSE log[q][msg.prevOff].ep = msg.prevEp
    ///        /\ LET sameAlready == IF Len(log[q]) >= msg.off THEN log[q][msg.off].ep = msg.ep ELSE FALSE
    ///               conflict    == IF Len(log[q]) >= msg.off THEN log[q][msg.off].ep # msg.ep ELSE FALSE
    ///               nextLog     == IF sameAlready THEN log[q]
    ///                              ELSE Append(TruncateTo(log[q], msg.prevOff), msg.rec)
    ///               nextDur     == IF conflict THEN Len(nextLog)
    ///                              ELSE Max2(durable[q], Len(nextLog))
    ///               baseHw      == IF conflict THEN Min2(hw[q], msg.prevOff) ELSE hw[q]
    ///               nextHw      == Max2(baseHw, Min2(msg.leaderHw, nextDur))
    ///           IN /\ log' = [log EXCEPT ![q] = nextLog]
    ///              /\ durable' = [durable EXCEPT ![q] = nextDur]
    ///              \* the message carries the epoch starts its sender had: those up to msg.ep
    ///              /\ prom' = Promised(q, msg.ep, nextDur, SelectSeq(LastMeta.epochStarts, LAMBDA s : s.ep <= msg.ep))
    ///              /\ hw' = [hw EXCEPT ![q] = nextHw]
    ///              /\ cutGen' = IF conflict THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
    ///              /\ role' = [role EXCEPT ![q] = "FollowerInSync"]
    ///              /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> msg.uid, ep |-> msg.ep,
    ///                                      from |-> q, to |-> msg.from, off |-> nextDur] }
    ///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
    ///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, acked,
    ///                  readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private StepResult replicated(Follower follower, ReplicateAppend append) {
        if (!isFromOwner(follower, append.uid(), append.epoch(), append.from()) || append.batch().isEmpty()) {
            return unchanged(follower);
        }

        var log = follower.log();

        if (append.prevOffset() > log.highOffset()) {
            return behind(follower.heard(append.leaderHighWatermark()),
                          append);
        }

        return continues(log, append)
               ? extended(follower.heard(append.leaderHighWatermark()),
                          append)
               : unchanged(follower);
    }

    private static boolean continues(LocalLog log, ReplicateAppend append) {
        return append.prevOffset() >= log.lowOffset() - 1
               && log.epochAt(append.prevOffset())
                     .equals(append.prevEpoch())
               && areNext(log, append.prevOffset() + 1, append.batch());
    }

    private static StepResult behind(Follower follower, ReplicateAppend append) {
        var target = Math.max(targetOf(follower),
                              append.batch().getLast().offset());

        return fetchedNext(follower.withSync(catchingUp(target)), append.nowMs());
    }

    private static StepResult extended(Follower follower, ReplicateAppend append) {
        var high = follower.log().highOffset();
        var news = append.batch().stream().filter(record -> record.offset() > high).toList();

        if (news.isEmpty()) {
            return follower.sync() instanceof InSync
                   ? acked(follower)
                   : unchanged(follower);
        }

        return stored(follower, news, append.nowMs());
    }

    /// The records belong at `firstOffset` and after it without a hole, each written by the epoch the committed history gives its offset.
    private static boolean areNext(LocalLog log, long firstOffset, List<StoredRecord> records) {
        return IntStream.range(0,
                               records.size())
                        .allMatch(index -> isAt(log,
                                                firstOffset + index,
                                                records.get(index)));
    }

    private static boolean isAt(LocalLog log, long offset, StoredRecord record) {
        return record.offset() == offset && log.epochAt(offset)
                                               .equals(some(record.epoch()));
    }

    private static StepResult stored(Follower follower, List<StoredRecord> records, long nowMs) {
        var log = follower.log().appended(records.getLast().offset());

        return stepResult(follower.withLog(log).withoutFetch().quietSince(nowMs),
                          List.of(storeCopy(follower.epoch(), records)));
    }

    /// The answer to the open fetch. One to an earlier fetch, epoch or owner is dropped: what it says about the owner's log was true of another
    /// state of this copy.
    ///
    /// The alignment the model does here was done on entry ([#aligned]), by this copy's own history. The model fetches one record per step
    /// and has it durable at once; here a page is stored, and the ack follows its sync.
    ///
    /// ```tla StreamPartition:FetchRange
    /// \* FetchRange is the single follower committed-history alignment site.
    /// \* Aligns local log to AgreedPrefixLen(log[q], View(o).epochStarts) before fetching.
    /// FetchRange(q, o) ==
    ///   /\ up[q] /\ up[o]
    ///   /\ role[o] = "Owner" /\ role[q] \in {"FollowerCatchup", "FollowerInSync"}
    ///   /\ localUid[q] = localUid[o] /\ localEp[q] = localEp[o]
    ///   /\ KnowsEpochStart(q)
    ///   /\ LET es         == IF OwnHistory THEN View(q).epochStarts ELSE View(o).epochStarts
    ///          agreedLen  == IF Mut = "resume_from_durable" THEN Len(log[q])
    ///                        ELSE AgreedPrefixLen(log[q], es)
    ///          alignedLog == TruncateTo(log[q], agreedLen)
    ///          alignedDur == Min2(durable[q], agreedLen)
    ///          alignedHw  == Min2(hw[q], alignedDur)
    ///          truncated  == agreedLen < Len(log[q])
    ///      IN /\ alignedDur < durable[o]
    ///         /\ LET nextOff     == alignedDur + 1
    ///                rec         == log[o][nextOff]
    ///                sameAlready == IF Len(alignedLog) >= nextOff THEN alignedLog[nextOff].ep = rec.ep ELSE FALSE
    ///                conflict    == truncated \/ (IF Len(alignedLog) >= nextOff THEN alignedLog[nextOff].ep # rec.ep ELSE FALSE)
    ///                nextLog     == IF sameAlready THEN alignedLog
    ///                               ELSE Append(TruncateTo(alignedLog, alignedDur), rec)
    ///                nextDur     == Max2(alignedDur, nextOff)
    ///            IN /\ log' = [log EXCEPT ![q] = nextLog]
    ///               /\ durable' = [durable EXCEPT ![q] = nextDur]
    ///               /\ hw' = [hw EXCEPT ![q] = Max2(alignedHw, Min2(hw[o], nextDur))]
    ///               /\ cutGen' = IF conflict THEN [cutGen EXCEPT ![q] = @ + 1] ELSE cutGen
    ///               /\ prom' = Promised(q, localEp[q], nextDur, es)
    ///               /\ role' = [role EXCEPT ![q] = IF nextDur >= hw[o] THEN "FollowerInSync" ELSE "FollowerCatchup"]
    ///               /\ msgs' = msgs \cup { [type |-> "ReplicateAck", uid |-> localUid[q], ep |-> localEp[q],
    ///                                       from |-> q, to |-> o, off |-> nextDur] }
    ///   /\ UNCHANGED <<fins, damaged, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr, pendingFrom,
    ///                  promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend,
    ///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private StepResult fetched(Follower follower, RangeFetched page) {
        return isFromOwner(follower, page.uid(), page.epoch(), page.from()) && follower.openFetch()
                                                                                       .equals(some(page.fromOffset()))
               ? answered(follower, page)
               : unchanged(follower);
    }

    /// The first record the owner still holds from the asked offset on. For an empty page it is the one after the high watermark OF THAT PAGE:
    /// a later message may have named a higher one since, and the records between are not reclaimed, only newer than the page.
    private StepResult answered(Follower follower, RangeFetched page) {
        var records = page.records();
        var first = records.isEmpty()
                    ? page.leaderHighWatermark() + 1
                    : records.getFirst().offset();
        var next = follower.heard(page.leaderHighWatermark());

        if (first > page.fromOffset()) {
            return reclaimed(next, first, page.nowMs());
        }

        if (records.isEmpty()) {
            return settled(next.withoutFetch().quietSince(page.nowMs()),
                           page.nowMs());
        }

        return areNext(follower.log(), page.fromOffset(), records)
               ? stored(next, records, page.nowMs())
               : unchanged(follower);
    }

    /// The owner no longer holds the records after the end of this copy. A copy outside the in-sync set begins again at the first one the owner
    /// holds. A member acknowledged all that was published, so an owner that reclaimed records it lacks shows that it lost them.
    private StepResult reclaimed(Follower follower, long first, long nowMs) {
        if (isMember(follower.meta())) {
            return reportedLost(follower, nowMs);
        }

        var log = follower.log();
        var target = Math.max(targetOf(follower), first - 1);

        return stepResult(follower.withLog(log.restartedAt(first)).withSync(catchingUp(target)).fetching(first, nowMs),
                          List.of(restartLocal(first, log.epochAt(first - 1)),
                                  fetchRange(follower.epoch(), follower.owner(), first)));
    }

    /// Counts a sync of this epoch only: one of an earlier epoch names records the alignment may have cut.
    private static StepResult synced(Follower follower, LocalSyncDone sync) {
        return isCopying(follower) && sync.epoch()
                                          .equals(follower.epoch())
               ? settled(follower.withLog(follower.log().synced(sync.durableOffset())).quietSince(sync.nowMs()),
                         sync.nowMs())
               : unchanged(follower);
    }

    /// The one place that decides an ack after records became durable or the owner answered that it has no more. A copy that is catching up
    /// becomes in-sync once it holds durably all it knows to be missing and all the owner published.
    private static StepResult settled(Follower follower, long nowMs) {
        if (follower.sync() instanceof InSync) {
            return acked(follower);
        }

        return follower.log()
                       .durableOffset() >= Math.max(targetOf(follower), follower.leaderHighWatermark()) && follower.openFetch()
                                                                                                                   .isEmpty()
               ? acked(follower.withSync(inSync()))
               : fetchedNext(follower, nowMs);
    }

    private static StepResult acked(Follower follower) {
        var log = follower.log().promised();

        return stepResult(follower.withLog(log),
                          List.of(sendReplicaAck(follower.epoch(), follower.owner(), log.durableOffset())));
    }

    /// Asks for the record after the end of the log, unless an answer is still awaited or a record is not durable yet: its sync asks then.
    private static StepResult fetchedNext(Follower follower, long nowMs) {
        return follower.openFetch()
                       .isEmpty()
               ? fetchedEnd(follower, nowMs)
               : unchanged(follower);
    }

    private static StepResult fetchedEnd(Follower follower, long nowMs) {
        var from = follower.log().highOffset() + 1;

        return follower.log()
                       .isSynced()
               ? stepResult(follower.fetching(from, nowMs),
                            List.of(fetchRange(follower.epoch(), follower.owner(), from)))
               : unchanged(follower);
    }

    /// After `retryMs` without progress the copy asks again: a request, an answer or the last batch may be lost. An in-sync copy asks too,
    /// because nothing else tells it about a lost last batch.
    private StepResult ticked(Follower follower, long nowMs) {
        if (nowMs - follower.quietSinceMs() < retryMs) {
            return unchanged(follower);
        }

        return switch (follower.sync()) {
            case Aligning _ -> unchanged(follower);
            case Lost _ -> reportedLost(follower, nowMs);
            case CatchingUp _, InSync _ -> fetchedEnd(follower, nowMs);
        };
    }

    /// The records a member acknowledged count for the owner, so its log goes only after its removal was applied here.
    private StepResult damaged(Follower follower, long nowMs) {
        if (follower.sync() instanceof Lost) {
            return unchanged(follower);
        }

        return isMember(follower.meta())
               ? reportedLost(follower, nowMs)
               : discarded(follower);
    }

    private StepResult reportedLost(Follower follower, long nowMs) {
        return stepResult(follower.withSync(lost()).withoutFetch().quietSince(nowMs),
                          List.of(reportCopyLost(self)));
    }

    /// Reached only when the applied in-sync set does not name this copy. The promise outlives the log, so an expand that still
    /// commits for the discarded copy finds it below its promise.
    ///
    /// ```tla StreamPartition:DiscardDamaged
    /// \* The node discards the lost copy only once its removal from ISR is committed, then
    /// \* re-enters through Unproven (follower catch-up via FetchRange, rejoin via two-phase expand).
    /// DiscardDamaged(n) ==
    ///   /\ up[n] /\ damaged[n] /\ role[n] = "Damaged"
    ///   /\ LastMeta.uid = localUid[n]
    ///   /\ (Mut = "discard_before_isr_removal" \/ (applied[n] = Len(hist) /\ n \notin View(n).isr))
    ///   /\ damaged' = [damaged EXCEPT ![n] = FALSE]
    ///   /\ prom' = IF Mut = "discard_forgets_promise" THEN [prom EXCEPT ![n] = [ep |-> 0, off |-> 0, known |-> TRUE]] ELSE prom
    ///   /\ log' = [log EXCEPT ![n] = << >>]
    ///   /\ durable' = [durable EXCEPT ![n] = 0]
    ///   /\ hw' = [hw EXCEPT ![n] = 0]
    ///   /\ cutGen' = [cutGen EXCEPT ![n] = @ + 1]
    ///   /\ role' = [role EXCEPT ![n] = "Unproven"]
    ///   /\ UNCHANGED <<fins, damages, streamUid, hist, applied, up, localUid, localEp, pendingIsr,
    ///                  pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend, msgs,
    ///                  acked, readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private static StepResult discarded(Follower follower) {
        return stepResult(unproven(follower.uid(), follower.partition(), some(follower.meta())),
                          List.of(discardLocal()));
    }

    private static StepResult gone(Follower follower) {
        return stepResult(closed(follower.uid(), follower.partition()),
                          List.of(closePartition()));
    }

    private static boolean isFromOwner(Follower follower, StreamUid uid, OwnerEpoch epoch, StorageId from) {
        return isCopying(follower)
               && uid.equals(follower.uid())
               && epoch.equals(follower.epoch())
               && from.equals(follower.owner());
    }

    private static boolean isCopying(Follower follower) {
        return follower.sync() instanceof CatchingUp || follower.sync() instanceof InSync;
    }

    private static long targetOf(Follower follower) {
        return follower.sync() instanceof CatchingUp catching
               ? catching.targetOffset()
               : -1;
    }

    private boolean hasLostRecords(Follower follower) {
        return isMember(follower.meta()) && follower.log()
                                                    .isBelowPromise();
    }

    private boolean isMember(PartitionMetaValue meta) {
        return meta.isr()
                   .contains(self);
    }

    private boolean holdsPlace(PartitionMetaValue meta) {
        return isMember(meta) || meta.replicas()
                                     .contains(self) || meta.owner()
                                                            .equals(self);
    }

    private static boolean knowsEpochStart(PartitionMetaValue meta) {
        return meta.epochStarts()
                   .stream()
                   .map(PartitionEpochStart::epoch)
                   .anyMatch(meta.epoch()::equals);
    }
}
