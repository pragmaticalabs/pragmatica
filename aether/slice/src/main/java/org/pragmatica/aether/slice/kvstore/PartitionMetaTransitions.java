// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// The ONE table of legal steps of a stream partition's committed metadata (streams spec 3.2, A-STR-1 Q8; the history-append actions of
/// `StreamPartition.tla`), the decision `PartitionMetaValue.admitsFrom` takes inside the applier. It enforces I-6 (`epochStarts` rise
/// in epoch and never fall in offset), the P-1 CommitEpochStart compare-and-set, a strictly increasing `OwnerEpoch`, `|isr| >= cf` and an effective
/// `cf` that only rises. A step is a pure function of the committed value and the incoming one, so every replica refuses identically.
///
/// Every row names the components it changes; every other component must be equal to the committed one. A write that matches no row is
/// refused, including a write equal to the committed value: a no-op is not a step of the model.
///
/// The one component no row names is `revision`: EVERY row raises it by exactly one. That is not judged here but by the applier's successor
/// fence, for which `PartitionMetaValue` is `VersionFenced`, so [#admits] alone does not say that a write will be applied.
///
/// | Step | Legal when |
/// |---|---|
/// | first write | `activeOwner == owner`, `owner` in `isr`, `isr` within `replicas`, `\|isr\| >= cf >= 1`, no `pendingFence`, no `epochStarts` |
/// | Planned/Failover move | epoch rises; owner changes to one of the committed `replicas`; `pendingFence` = the old `activeOwner`, none when the new owner is that node |
/// | RestartEpochBump | epoch rises; same owner; the current epoch is started, or the new epoch is of a later term; `pendingFence` as for a move |
/// | CommitFirstStartOfTerm | same owner and epoch; term not started; committed `isr` not empty; adds newer starts of older terms, then `(epoch, offset)`; `activeOwner := owner`; `isr` is replaced by a set with `owner`, within `replicas`, of at least `min(cf, \|isr\|)` |
/// | CommitEpochStart | same owner and epoch; term started, epoch not; adds the start `(epoch, offset)`; `activeOwner := owner`; `isr` gains `owner` |
/// | IsrShrink | same owner and epoch; term started; `isr` minus one non-owner; refused when `\|isr\| <= cf` |
/// | FinishIsrExpand | same owner and epoch; epoch started; `isr` plus one, within the committed `replicas` |
/// | CfRaise | term started; same everything but `cf`, which rises; admitted only when the committed `\|isr\| >= newCf` |
/// | StartAfterTotalLoss | epoch rises, its term started or not; adds exactly the start `(new epoch, offset)`; `activeOwner == owner`, `owner` in `isr`, `isr` within `replicas`, `\|isr\| >= cf`; same `cf`; no `pendingFence` |
///
/// An epoch is *started* when `epochStarts` holds its own start, a term when `epochStarts` holds a start of any of its epochs. A restored value,
/// and one under a new cluster incarnation, has an epoch whose term is not started, and so has a new partition: nothing here tells them apart.
/// Until CommitFirstStartOfTerm the in-sync set stays as committed, because it names the copies that must answer first.
///
/// **Adding a start** at offset `s` first removes the committed starts above `s`, then appends the new one, in one step. A start may lie below the
/// last one: it is where the best log among enough answers ends, so what it gives up was never acknowledged.
///
/// **StartAfterTotalLoss** is the one row that raises the epoch and adds its start in one step, and the one that replaces `replicas`: the copies of
/// the partition are declared lost, so there is no log to promote from and no old owner to fence here. A node with a replaced disk has a new
/// [StorageId], so an id that was never a replica may enter. Nothing in the two values says that the copies are lost or which ids were given up:
/// that is the proposer's to check, and it commits the reason as an [AetherValue.Streams.DeclaredLossValue] in the same transaction.
///
/// The table compares terms with each other only. Which term is the present one, who answered, and that the in-sync set of a first start holds
/// the winner's log are the proposer's to check.
///
/// **A restore** installs a backed-up value without the table: its history is not there to step from. [#restoreRefusal] judges that value alone, by what
/// every value the rows reach has in common, so a value the table produced is never refused. It is weaker than the table: it cannot tell that
/// the committed history really led to the value. Neither `|isr| < cf` nor an owner outside `isr` under a committed start is refused, although no
/// row yields either: a lost copy leaves such a value, and refusing it would lose the partition's metadata.
final class PartitionMetaTransitions {
    private PartitionMetaTransitions() {}

    /// Why a backed-up value may not be installed by a restore: each constant is one rule every reachable value keeps. A value is *started* when
    /// its `epoch` has a committed start. No rule asks for the owner or the active owner to be in the ISR: an owner that just moved, a copy that
    /// shrank away and a lost copy each leave one outside it.
    enum RestoreRefusal implements Cause {
        CF_BELOW_ONE("cf is below 1", value -> value.cf() < 1),
        ISR_OUTSIDE_REPLICAS("isr holds a node that is not a replica",
                             value -> !value.replicas()
                                            .containsAll(value.isr())),
        OWNER_NOT_A_REPLICA("owner is not a replica",
                            value -> !value.replicas()
                                           .contains(value.owner())),
        ACTIVE_OWNER_NOT_A_REPLICA("activeOwner is not a replica",
                                   value -> !value.replicas()
                                                  .contains(value.activeOwner())),
        STARTED_UNDER_ANOTHER_OWNER("the epoch has a committed start but activeOwner is not the owner",
                                    value -> hasStartForCurrentEpoch(value) && !value.activeOwner()
                                                                                     .equals(value.owner())),
        START_EPOCHS_NOT_RISING("epochStarts epochs do not strictly rise",
                                value -> !startEpochsRise(value.epochStarts())),
        START_OFFSETS_DECREASE("epochStarts offsets decrease or start below 0",
                               value -> !startOffsetsHold(value.epochStarts())),
        START_AFTER_EPOCH("epochStarts holds an epoch above the committed one",
                          PartitionMetaTransitions::startsAfterEpoch),
        PENDING_FENCE_MISMATCH("pendingFence is not one the committed steps can leave", value -> !fenceHolds(value));
        private final String message;
        private final Predicate<PartitionMetaValue> refuses;
        RestoreRefusal(String message, Predicate<PartitionMetaValue> refuses) {
            this.message = message;
            this.refuses = refuses;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// The first rule a restore of `value` breaks, none when it may be installed.
    static Option<Cause> restoreRefusal(PartitionMetaValue value) {
        return Option.from(Stream.of(RestoreRefusal.values())
                                 .filter(refusal -> refusal.refuses.test(value))
                                 .map(Cause.class::cast)
                                 .findFirst());
    }

    private static boolean startEpochsRise(List<PartitionEpochStart> starts) {
        return IntStream.range(1,
                               starts.size())
                        .allMatch(at -> starts.get(at)
                                              .epoch()
                                              .compareTo(starts.get(at - 1).epoch()) > 0);
    }

    private static boolean startOffsetsHold(List<PartitionEpochStart> starts) {
        return IntStream.range(0,
                               starts.size())
                        .allMatch(at -> starts.get(at)
                                              .startOffset() >= lastStartOffset(starts.subList(0, at)));
    }

    private static boolean startsAfterEpoch(PartitionMetaValue value) {
        return value.epochStarts()
                    .stream()
                    .anyMatch(start -> start.epoch()
                                            .compareTo(value.epoch()) > 0);
    }

    /// Before the epoch's start the fence is exactly what the bump set. CommitEpochStart keeps it, and by then the owner is the active one, so what
    /// remains is any other replica or nothing.
    private static boolean fenceHolds(PartitionMetaValue value) {
        return hasStartForCurrentEpoch(value)
               ? value.pendingFence()
                      .fold(() -> true,
                            fence -> isOtherReplica(value,
                                                    fence.node()))
               : value.pendingFence()
                      .equals(fenceFor(value,
                                       value.owner()));
    }

    private static boolean isOtherReplica(PartitionMetaValue value, StorageId node) {
        return ! node.equals(value.owner()) && value.replicas()
                                                    .contains(node);
    }

    static boolean admits(Option<PartitionMetaValue> committed, PartitionMetaValue incoming) {
        return committed.fold(() -> isFirstWrite(incoming), from -> isStep(from, incoming));
    }

    private static boolean isFirstWrite(PartitionMetaValue incoming) {
        return incoming.cf() >= 1
               && isPlacedOnFullIsr(incoming)
               && incoming.epochStarts()
                          .isEmpty();
    }

    /// Both rows that place a partition anew: the owner is the active one and in sync, enough copies are, and nobody is left to fence.
    private static boolean isPlacedOnFullIsr(PartitionMetaValue value) {
        return value.activeOwner()
                    .equals(value.owner())
               && value.isr()
                       .contains(value.owner())
               && value.isr()
                       .size() >= value.cf()
               && value.replicas()
                       .containsAll(value.isr())
               && value.pendingFence()
                       .isEmpty();
    }

    private static boolean isStep(PartitionMetaValue from, PartitionMetaValue to) {
        return isBump(from, to) || isStart(from, to) || isCopiesChange(from, to);
    }

    private static boolean isBump(PartitionMetaValue from, PartitionMetaValue to) {
        return isOwnerMove(from, to) || isRestartEpochBump(from, to);
    }

    private static boolean isStart(PartitionMetaValue from, PartitionMetaValue to) {
        return isCommitFirstStartOfTerm(from, to) || isCommitEpochStart(from, to) || isStartAfterTotalLoss(from, to);
    }

    private static boolean isCopiesChange(PartitionMetaValue from, PartitionMetaValue to) {
        return isIsrShrink(from, to) || isFinishIsrExpand(from, to) || isCfRaise(from, to);
    }

    private static boolean isOwnerMove(PartitionMetaValue from, PartitionMetaValue to) {
        return isEpochBump(from, to)
               && !to.owner()
                     .equals(from.owner())
               && from.replicas()
                      .contains(to.owner());
    }

    private static boolean isRestartEpochBump(PartitionMetaValue from, PartitionMetaValue to) {
        return isEpochBump(from, to)
               && to.owner()
                    .equals(from.owner())
               && (hasStartForCurrentEpoch(from) || to.epoch()
                                                      .term() > from.epoch()
                                                                    .term());
    }

    /// Both bumps: the epoch rises, the body (lineage, ISR, placement, cf) is untouched, and the fence target is the committed `activeOwner`.
    private static boolean isEpochBump(PartitionMetaValue from, PartitionMetaValue to) {
        return to.epoch()
                 .compareTo(from.epoch()) > 0
               && keepsBody(from, to)
               && to.pendingFence()
                    .equals(fenceFor(from,
                                     to.owner()));
    }

    private static boolean isIsrShrink(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && isTermStarted(from)
               && keepsAllButIsr(from, to)
               && from.isr()
                      .size() > from.cf()
               && dropsOneNonOwner(from, to);
    }

    /// Stricter than the other two changes of the copies: a joining copy is measured against the start of this epoch, so a start of the term is not
    /// enough.
    private static boolean isFinishIsrExpand(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && hasStartForCurrentEpoch(from)
               && keepsAllButIsr(from, to)
               && to.isr()
                    .size() == from.isr()
                                   .size() + 1
               && to.isr()
                    .containsAll(from.isr())
               && from.replicas()
                      .containsAll(to.isr());
    }

    /// The first start of the epoch's term. The in-sync set is replaced, not grown: it becomes the copies that hold the winner's log, and a member
    /// that did not answer is not among them. An empty committed set is refused, because then no copy can vouch for the acknowledged records.
    private static boolean isCommitFirstStartOfTerm(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && !isTermStarted(from)
               && activatesOwner(from, to)
               && isFirstIsrOfTerm(from, to)
               && addsStarts(from, to);
    }

    private static boolean isFirstIsrOfTerm(PartitionMetaValue from, PartitionMetaValue to) {
        return ! from.isr()
                     .isEmpty()
               && to.isr()
                    .contains(from.owner())
               && from.replicas()
                      .containsAll(to.isr())
               && to.isr()
                    .size() >= Math.min(from.cf(),
                                        from.isr().size());
    }

    /// The compare-and-set of the model's `CommitEpochStart`, evaluated where the value is applied (`PartitionMetaValue.admitsFrom`). The proposal by
    /// the promoting candidate, with its role and applied-revision guards, and its durable promise (`prom`) are PENDING-CODE Wave 2.
    ///
    /// The code differs from the fragment below in two places. A lower start is legal and removes the starts above it, where the fragment refuses it;
    /// and at `cf = 1` the owner joins the in-sync set, where the fragment replaces the set: the old owner leaves by an IsrShrink.
    ///
    /// ```tla StreamPartition:CommitEpochStart
    /// \* CAS checks (LastMeta.owner = cand, LastMeta.ep = targetEp, no EpochStart for targetEp yet).
    /// CommitEpochStart(cand) ==
    ///   /\ up[cand]
    ///   /\ role[cand] = "PromotingCommit"
    ///   /\ Len(hist) < MaxHist
    ///   /\ LastMeta.uid = localUid[cand]
    ///   /\ (Mut = "commit_no_owner_check" \/
    ///         (/\ applied[cand] = Len(hist)
    ///          /\ LastMeta.owner = cand
    ///          /\ LastMeta.ep = localEp[cand]
    ///          /\ ~HasEpochStart(LastMeta, localEp[cand])))
    ///   /\ LET prevStart == IF Len(LastMeta.epochStarts) = 0 THEN 0
    ///                       ELSE LastMeta.epochStarts[Len(LastMeta.epochStarts)].off
    ///          stagedOff == IF Mut = "no_mono_ep" /\ prevStart > 0 THEN prevStart - 1
    ///                       ELSE promoStart[cand]
    ///      IN /\ (Mut = "no_mono_ep" \/ stagedOff >= prevStart)
    ///         /\ hist' = Append(hist, [LastMeta EXCEPT
    ///                       !.activeOwner = cand,
    ///                       !.isr = IF LastMeta.cf = 1 THEN {cand} ELSE @ \cup {cand},
    ///                       !.epochStarts = Append(@, [ep |-> localEp[cand], off |-> stagedOff])])
    ///         /\ applied' = [applied EXCEPT ![cand] = Len(hist) + 1]
    ///         /\ role' = [role EXCEPT ![cand] = "Owner"]
    ///         /\ prom' = IF TrackPromise THEN [prom EXCEPT ![cand] = [ep |-> localEp[cand], off |-> stagedOff, known |-> TRUE]] ELSE prom
    ///   /\ UNCHANGED <<fins, damaged, damages, streamUid, up, localUid, localEp, log, durable, hw, cutGen,
    ///                  pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor, pend,
    ///                  msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private static boolean isCommitEpochStart(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && isTermStarted(from)
               && activatesOwner(from, to)
               && to.isr()
                    .equals(withOwner(from))
               && addsStarts(from, to);
    }

    /// The declared new beginning of a partition whose copies are lost. It rests on no committed copy, so nothing of the committed placement but `cf`
    /// is asked for; the committed starts stay as the history the new start is added to.
    private static boolean isStartAfterTotalLoss(PartitionMetaValue from, PartitionMetaValue to) {
        return to.epoch()
                 .compareTo(from.epoch()) > 0
               && to.cf() == from.cf()
               && isPlacedOnFullIsr(to)
               && startsAfter(from.epochStarts(),
                              to.epochStarts()).size() == 1
               && addsStarts(from, to);
    }

    /// Both starts of a promoted owner: the owner becomes the active one; placement, cf and the fence target stay as committed.
    private static boolean activatesOwner(PartitionMetaValue from, PartitionMetaValue to) {
        return to.activeOwner()
                 .equals(from.owner())
               && to.replicas()
                    .equals(from.replicas())
               && to.cf() == from.cf()
               && to.pendingFence()
                    .equals(from.pendingFence());
    }

    /// The admission of the model's `CfRaise`, evaluated where the value is applied. The model raises `cf` by one per step; a record that raises
    /// it by more is the same as that many steps in a row, because the in-sync set must already have the final size. The proposal is PENDING-CODE
    /// Wave 2.
    ///
    /// ```tla StreamPartition:CfRaise
    /// \* The durability increase: admitted only when the committed ISR already has the new size.
    /// CfRaise ==
    ///   /\ LastMeta.cf < MaxCf
    ///   /\ Len(hist) < MaxHist - 1
    ///   /\ (Mut = "raise_ignores_isr" \/ Cardinality(LastMeta.isr) >= LastMeta.cf + 1)
    ///   /\ hist' = Append(hist, [LastMeta EXCEPT !.cf = @ + 1])
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, applied, up, role, localUid, localEp, log, durable,
    ///                  hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt, leaseAnc, floor, nodeFloor,
    ///                  pend, msgs, acked, readSnap, servedReads, servedAfterCut, crashes>>
    /// ```
    private static boolean isCfRaise(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && isTermStarted(from)
               && keepsAllButIsrAndCf(from, to)
               && to.isr()
                    .equals(from.isr())
               && to.cf() > from.cf()
               && from.isr()
                      .size() >= to.cf();
    }

    private static boolean sameTenure(PartitionMetaValue from, PartitionMetaValue to) {
        return to.owner()
                 .equals(from.owner()) && to.epoch()
                                            .equals(from.epoch());
    }

    private static boolean keepsBody(PartitionMetaValue from, PartitionMetaValue to) {
        return to.activeOwner()
                 .equals(from.activeOwner())
               && to.epochStarts()
                    .equals(from.epochStarts())
               && to.isr()
                    .equals(from.isr())
               && to.replicas()
                    .equals(from.replicas())
               && to.cf() == from.cf();
    }

    private static boolean keepsAllButIsr(PartitionMetaValue from, PartitionMetaValue to) {
        return keepsAllButIsrAndCf(from, to) && to.cf() == from.cf();
    }

    /// The CfRaise row changes `cf` and nothing else: lineage, active owner, placement and fence target stay as committed.
    private static boolean keepsAllButIsrAndCf(PartitionMetaValue from, PartitionMetaValue to) {
        return to.activeOwner()
                 .equals(from.activeOwner())
               && to.epochStarts()
                    .equals(from.epochStarts())
               && to.replicas()
                    .equals(from.replicas())
               && to.pendingFence()
                    .equals(from.pendingFence());
    }

    private static boolean hasStartForCurrentEpoch(PartitionMetaValue value) {
        return value.epochStarts()
                    .stream()
                    .anyMatch(start -> start.epoch()
                                            .equals(value.epoch()));
    }

    private static boolean isTermStarted(PartitionMetaValue value) {
        return value.epochStarts()
                    .stream()
                    .anyMatch(start -> start.epoch()
                                            .term() == value.epoch()
                                                            .term());
    }

    private static Option<FenceTarget> fenceFor(PartitionMetaValue from, StorageId newOwner) {
        return newOwner.equals(from.activeOwner())
               ? Option.none()
               : Option.some(FenceTarget.fenceTarget(from.activeOwner()));
    }

    private static boolean dropsOneNonOwner(PartitionMetaValue from, PartitionMetaValue to) {
        var dropped = new HashSet<>(from.isr());

        dropped.removeAll(to.isr());

        return from.isr()
                   .containsAll(to.isr())
               && dropped.size() == 1
               && !dropped.contains(from.owner());
    }

    private static Set<StorageId> withOwner(PartitionMetaValue from) {
        var grown = new HashSet<>(from.isr());

        grown.add(from.owner());

        return grown;
    }

    /// I-6: `to` holds what adding its new starts one by one leaves of the committed ones. The new starts end with the one of the epoch of `to`,
    /// and every other is of an older term; once the term is started no such other can be newer than the last committed start, so CommitEpochStart
    /// adds exactly one, and none for an epoch that has its start.
    private static boolean addsStarts(PartitionMetaValue from, PartitionMetaValue to) {
        var added = startsAfter(from.epochStarts(), to.epochStarts());

        return endsWithEpochStart(to.epoch(), added)
               && startEpochsRise(to.epochStarts())
               && startOffsetsHold(to.epochStarts())
               && to.epochStarts()
                    .equals(withStarts(from.epochStarts(),
                                       added));
    }

    /// The starts of `lineage` with an epoch above the last committed one.
    private static List<PartitionEpochStart> startsAfter(List<PartitionEpochStart> committed,
                                                         List<PartitionEpochStart> lineage) {
        return lineage.stream()
                      .filter(start -> committed.isEmpty() || start.epoch()
                                                                   .compareTo(committed.getLast().epoch()) > 0)
                      .toList();
    }

    private static boolean endsWithEpochStart(OwnerEpoch epoch, List<PartitionEpochStart> added) {
        return ! added.isEmpty()
               && added.getLast()
                       .epoch()
                       .equals(epoch)
               && added.subList(0,
                                added.size() - 1)
                       .stream()
                       .allMatch(start -> start.epoch()
                                               .term() < epoch.term());
    }

    /// `added` is not empty and its offsets do not fall, so its first start is the lowest, and that one decides which committed starts go.
    private static List<PartitionEpochStart> withStarts(List<PartitionEpochStart> committed,
                                                        List<PartitionEpochStart> added) {
        return Stream.concat(committed.stream().filter(start -> start.startOffset() <= added.getFirst()
                                                                                            .startOffset()),
                             added.stream())
                     .toList();
    }

    private static long lastStartOffset(List<PartitionEpochStart> starts) {
        return starts.isEmpty()
               ? 0L
               : starts.getLast()
                       .startOffset();
    }
}
