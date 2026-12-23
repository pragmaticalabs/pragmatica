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
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// The ONE table of legal steps of a stream partition's committed metadata (streams spec 3.2, A-STR-1 Q8; the history-append actions of
/// `StreamPartition.tla`), the decision `PartitionMetaValue.admitsFrom` takes inside the applier. It enforces I-6 (`epochStarts` never
/// decreases), the P-1 CommitEpochStart compare-and-set, a strictly increasing `OwnerEpoch`, `|isr| >= cf` and an effective `cf` that only
/// rises. A step is a pure function of the committed value and the incoming one, so every replica refuses identically.
///
/// Every row names the components it changes; every other component must be equal to the committed one. A write that matches no row is
/// refused, including a write equal to the committed value: a no-op is not a step of the model.
///
/// The one component no row names is `revision`: EVERY row raises it by exactly one. That is not judged here but by the applier's successor
/// fence, for which `PartitionMetaValue` is `VersionFenced`, so [#admits] alone does not say that a write will be applied.
///
/// | Step | Legal when |
/// |---|---|
/// | first write | `activeOwner == owner`, `owner` in `isr`, `isr` within `replicas`, `\|isr\| >= cf >= 1`, no `pendingFence`, `epochStarts` empty or the one start `(epoch, 0)` |
/// | Planned/Failover move | epoch rises; owner changes to one of the committed `replicas`; `pendingFence` = the old `activeOwner`, none when the new owner is that node |
/// | RestartEpochBump | epoch rises; same owner; the current epoch already has a committed start; `pendingFence` as for a move |
/// | IsrShrink | same owner and epoch; `isr` minus one non-owner; refused when `\|isr\| <= cf` |
/// | FinishIsrExpand | same owner and epoch; `isr` plus one, within the committed `replicas` |
/// | CommitEpochStart | same owner and epoch; no committed start for the epoch; the appended start is `(epoch, offset)` with `offset` at least the last one; `activeOwner := owner`; `isr` becomes `{owner}` at `cf == 1`, else gains `owner` |
/// | CfRaise | same everything but `cf`, which rises; admitted only when the committed `\|isr\| >= newCf` |
///
/// **A restore** installs a backed-up value without the table: its history is not there to step from. [#restoreRefusal] judges that value alone, by what
/// every value the rows reach has in common, so a value the table produced is never refused. It is weaker than the table: it cannot tell that
/// the committed history really led to the value. `|isr| < cf` is no refusal, although no row yields it: a lost copy leaves such a value, and
/// refusing it would lose the partition's metadata.
final class PartitionMetaTransitions {
    private PartitionMetaTransitions() {}

    /// Why a backed-up value may not be installed by a restore: each constant is one rule every reachable value keeps. A value is *started* when
    /// its `epoch` has a committed start; before that the owner may be outside the ISR (it just moved) and so may the active owner (shrunk away).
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
        STARTED_OWNER_OUTSIDE_ISR("the epoch has a committed start but the owner is not in isr",
                                  value -> hasStartForCurrentEpoch(value) && !value.isr()
                                                                                   .contains(value.owner())),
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
        return incoming.activeOwner()
                       .equals(incoming.owner())
               && incoming.cf() >= 1
               && incoming.isr()
                          .contains(incoming.owner())
               && incoming.isr()
                          .size() >= incoming.cf()
               && incoming.replicas()
                          .containsAll(incoming.isr())
               && incoming.pendingFence()
                          .isEmpty()
               && isInitialLineage(incoming);
    }

    private static boolean isInitialLineage(PartitionMetaValue incoming) {
        return incoming.epochStarts()
                       .isEmpty() || incoming.epochStarts()
                                             .equals(List.of(PartitionEpochStart.partitionEpochStart(incoming.epoch(),
                                                                                                     0L)));
    }

    private static boolean isStep(PartitionMetaValue from, PartitionMetaValue to) {
        return isOwnerMove(from, to) || isRestartEpochBump(from, to) || isIsrShrink(from, to) || isFinishIsrExpand(from,
                                                                                                                   to) || isCommitEpochStart(from,
                                                                                                                                             to) || isCfRaise(from,
                                                                                                                                                              to);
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
               && hasStartForCurrentEpoch(from);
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
               && keepsAllButIsr(from, to)
               && from.isr()
                      .size() > from.cf()
               && dropsOneNonOwner(from, to);
    }

    private static boolean isFinishIsrExpand(PartitionMetaValue from, PartitionMetaValue to) {
        return sameTenure(from, to)
               && keepsAllButIsr(from, to)
               && to.isr()
                    .size() == from.isr()
                                   .size() + 1
               && to.isr()
                    .containsAll(from.isr())
               && from.replicas()
                      .containsAll(to.isr());
    }

    /// The compare-and-set of the model's `CommitEpochStart`, evaluated where the value is applied (`PartitionMetaValue.admitsFrom`). The proposal by
    /// the promoting candidate, with its role and applied-revision guards, and its durable promise (`prom`) are PENDING-CODE Wave 2.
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
               && !hasStartForCurrentEpoch(from)
               && to.activeOwner()
                    .equals(from.owner())
               && to.replicas()
                    .equals(from.replicas())
               && to.cf() == from.cf()
               && to.pendingFence()
                    .equals(from.pendingFence())
               && to.isr()
                    .equals(isrAfterCommit(from))
               && appendsOneStart(from, to);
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

    private static Set<StorageId> isrAfterCommit(PartitionMetaValue from) {
        return from.cf() == 1
               ? Set.of(from.owner())
               : withOwner(from);
    }

    private static Set<StorageId> withOwner(PartitionMetaValue from) {
        var grown = new HashSet<>(from.isr());

        grown.add(from.owner());

        return grown;
    }

    private static boolean appendsOneStart(PartitionMetaValue from, PartitionMetaValue to) {
        return to.epochStarts()
                 .size() == from.epochStarts()
                                .size() + 1
               && to.epochStarts()
                    .subList(0,
                             from.epochStarts().size())
                    .equals(from.epochStarts())
               && isNextStart(from,
                              to.epochStarts().getLast());
    }

    /// I-6: the new start belongs to the committed epoch and begins at or after the last committed start (0 when there is none).
    private static boolean isNextStart(PartitionMetaValue from, PartitionEpochStart appended) {
        return appended.epoch()
                       .equals(from.epoch()) && appended.startOffset() >= lastStartOffset(from.epochStarts());
    }

    private static long lastStartOffset(List<PartitionEpochStart> starts) {
        return starts.isEmpty()
               ? 0L
               : starts.getLast()
                       .startOffset();
    }
}
