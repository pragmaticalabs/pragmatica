// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.retention;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.stream.storage.BlockIndexEntry;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;

import static org.pragmatica.lang.Option.some;


/// The retention reclaim floor of one partition (streams spec 4.3, `OQ-3(a)`, I-10): one pure function, model-checked as
/// `StreamCursorRetention` (see the package). It is not wired yet: nothing reads the KV, calls storage or reads a clock here.
///
/// Units: a floor is the lowest offset to retain, as [org.pragmatica.aether.stream.storage.PartitionStorage#reclaimBefore]
/// takes it (a block that ends below it is dropped, a block that holds it stays whole). `sealedThrough` is exclusive: the
/// offset after the last sealed record. A cursor is the lowest offset its group still needs `[marked guess: the model's
/// cursor and floor share one unit]`.
///
/// ```tla StreamCursorRetention:tail
/// Next ==
///   \/ AppendRecord
///   \/ SealBlock
///   \/ AdvanceEntityCheckpoint
///   \/ \E g \in Groups : ReassignGroup(g)
///   \/ \E g \in Groups : ConsumeNext(g)
///   \/ \E req \in inflight : ApplyCursorCommit(req)
///   \/ \E g \in Groups, o \in 0..MaxOffset : ResetCursor(g, o)
///   \/ \E g \in Groups : ReportCursorExpired(g)
///   \/ ToggleBackupOutage
///   \/ CompleteBackupSnapshot
///   \/ RunRetentionReclaim
///   \/ ColdRestart
///
/// Spec == Init /\ [][Next]_vars
/// ```
public sealed interface RetentionController {
    /// The floor below which sealed blocks may be reclaimed, following the spec 4.3 derivation steps 1-6 and the model's
    /// `RunRetentionReclaim`. `now` is passed in, never read.
    /// Total over policies whose limits (`maxAgeMs`, `maxCount`, `maxBytes`) are non-negative; a negative limit is refused
    /// with its `RetentionError` cause (it would reclaim more, not less), zero is a valid "keep nothing" limit. Never throws.
    ///
    /// Defined for empty inputs: an empty block list gives no `time`, `size` floor (nothing is reclaimable by them), an
    /// empty `committedCursors` gives no `until_consumed` floor (nothing is known to be consumed), and a policy that
    /// declares nothing reclaims nothing, so each yields `currentLow` (never below it). A `currentLow` above `sealedThrough` yields `currentLow` (reclaims nothing: the
    /// safe direction). Timestamps and offsets are
    /// non-negative. A group missing from `backedUpCursors` counts as backed up to offset 0 (the safe direction); a group
    /// only in `backedUpCursors` is ignored. The combinator `UNKNOWN` is read as `ALL` (the lowest floor, the safe direction).
    ///
    /// ```tla StreamCursorRetention:RunRetentionReclaim
    /// RunRetentionReclaim ==
    ///   /\ LET nextLow == EffectiveReclaimFloor
    ///          realUnbacked == { g \in Groups : backedUp[g].off < cursor[g].off }
    ///          \* R-1: Flag only records that THIS reclaim actually removes from [backedUp, cursor)
    ///          violatedBackup ==
    ///            /\ BackupEnabled
    ///            /\ RetKind \in {"time", "until_consumed"}
    ///            /\ \E g \in Groups :
    ///                 (IF lowOffset >= backedUp[g].off THEN lowOffset ELSE backedUp[g].off) < Min2(nextLow, cursor[g].off)
    ///          expectedCountFloor ==
    ///            IF RetKind = "count" /\ ~IsEntityStream /\ sealed > CountLimit
    ///            THEN sealed - CountLimit ELSE 0
    ///          violatedCount == (RetKind = "count" /\ ~IsEntityStream /\ nextLow < expectedCountFloor)
    ///          violatedStalled ==
    ///            /\ RetKind = "time" /\ ~IsEntityStream /\ realUnbacked = {} /\ sealed > 0
    ///            /\ nextLow < sealed
    ///      IN /\ lowOffset' = nextLow
    ///         /\ backupLoss' = (backupLoss \/ violatedBackup)
    ///         /\ countBlocked' = (countBlocked \/ violatedCount)
    ///         /\ stalledPinned' = (stalledPinned \/ violatedStalled)
    ///   /\ UNCHANGED <<head, sealed, assignGen, cursor, backedUp, backupOutage,
    ///                  entityCkpt, inflight, expiredRep, restarted, staleAccepted>>
    /// ```
    static Result<Long> computeReclaimFloor(RetentionPolicy policy,
                                    List<BlockIndexEntry> blocks,
                                    Option<Long> entityCheckpointOffset,
                                    Map<ConsumerGroupId, Long> committedCursors,
                                    Map<ConsumerGroupId, Long> backedUpCursors,
                                    boolean backupEnabled,
                                    long sealedThrough,
                                    long currentLow,
                                    long now) {
        return admitted(policy).map(admittedPolicy -> reclaimFloor(admittedPolicy,
                                                                   blocks,
                                                                   entityCheckpointOffset,
                                                                   committedCursors,
                                                                   backedUpCursors,
                                                                   backupEnabled,
                                                                   sealedThrough,
                                                                   currentLow,
                                                                   now));
    }

    private static long reclaimFloor(RetentionPolicy policy,
                                     List<BlockIndexEntry> blocks,
                                     Option<Long> entityCheckpointOffset,
                                     Map<ConsumerGroupId, Long> committedCursors,
                                     Map<ConsumerGroupId, Long> backedUpCursors,
                                     boolean backupEnabled,
                                     long sealedThrough,
                                     long currentLow,
                                     long now) {
        var backupFloor = backupIntervalFloor(committedCursors, backedUpCursors, sealedThrough);

        return effectiveReclaimFloor(policyFloor(policy,
                                                 blocks,
                                                 committedCursors,
                                                 backupEnabled
                                                 ? backupFloor
                                                 : Long.MAX_VALUE,
                                                 sealedThrough,
                                                 now),
                                     entityCheckpointOffset,
                                     sealedThrough,
                                     currentLow);
    }

    /// The policy when every declared limit is non-negative (zero is a declared "keep nothing" limit), else the first
    /// refusal. Runs before `combine`, so it holds under both combinators and `untilConsumed`.
    private static Result<RetentionPolicy> admitted(RetentionPolicy policy) {
        return nonNegative(policy.maxAgeMs(),
                           RetentionError.NEGATIVE_MAX_AGE).flatMap(_ -> nonNegative(policy.maxCount(),
                                                                                     RetentionError.NEGATIVE_MAX_COUNT))
                          .flatMap(_ -> nonNegative(policy.maxBytes(),
                                                    RetentionError.NEGATIVE_MAX_BYTES))
                          .map(_ -> policy);
    }

    private static Result<Unit> nonNegative(Option<Long> limit, Cause cause) {
        return limit.map(value -> Verify.ensure(value,
                                                Verify.Is::nonNegative,
                                                cause)
                                        .mapToUnit())
                    .or(Result.unitResult());
    }

    /// Why a policy is refused: a limit below zero has no floor, since it would reclaim more than the stream holds.
    enum RetentionError implements Cause {
        NEGATIVE_MAX_AGE("The retention policy's maxAgeMs is negative"),
        NEGATIVE_MAX_COUNT("The retention policy's maxCount is negative"),
        NEGATIVE_MAX_BYTES("The retention policy's maxBytes is negative");
        private final String message;
        RetentionError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// Model `EffectiveReclaimFloor`: the policy floor, never above `sealedThrough`, clamped unconditionally to the entity
    /// checkpoint, and never below the current low offset.
    private static long effectiveReclaimFloor(long policyFloor,
                                              Option<Long> entityCheckpointOffset,
                                              long sealedThrough,
                                              long currentLow) {
        var sealedFloor = Math.min(policyFloor, sealedThrough);

        return Math.max(currentLow,
                        entityCheckpointOffset.map(checkpoint -> Math.min(sealedFloor, checkpoint)).or(sealedFloor));
    }

    /// Model `PolicyFloor` over the declared dimensions (spec step 6): `ANY` takes the highest, `ALL` the lowest, none
    /// declared reclaims nothing. `time` and `until_consumed` yield to `backupFloor`, `count` and `size` do not (R3).
    private static long policyFloor(RetentionPolicy policy,
                                    List<BlockIndexEntry> blocks,
                                    Map<ConsumerGroupId, Long> committedCursors,
                                    long backupFloor,
                                    long sealedThrough,
                                    long now) {
        return combine(policy.combinator(),
                       Stream.of(timeFloor(policy, blocks, backupFloor, now),
                                 untilConsumedFloor(policy, committedCursors, backupFloor),
                                 countFloor(policy, sealedThrough),
                                 sizeFloor(policy, blocks))
                             .flatMap(Option::stream)
                             .toList());
    }

    private static long combine(RetentionCombinator combinator, List<Long> floors) {
        var values = floors.stream().mapToLong(Long::longValue);

        return combinator == RetentionCombinator.ANY
               ? values.max()
                       .orElse(NOTHING)
               : values.min()
                       .orElse(NOTHING);
    }

    /// Spec step 2: the end of the newest sealed block older than `now - maxAge` (whatever older blocks have not expired: only
    /// non-monotone `maxTimestampMs` tells it from a prefix rule), clamped to the backup floor (R1).
    private static Option<Long> timeFloor(RetentionPolicy policy,
                                          List<BlockIndexEntry> blocks,
                                          long backupFloor,
                                          long now) {
        return policy.maxAgeMs()
                     .map(maxAge -> Math.min(expiredThrough(blocks, now - maxAge),
                                             backupFloor));
    }

    private static long expiredThrough(List<BlockIndexEntry> blocks, long threshold) {
        return blocks.stream()
                     .filter(block -> block.maxTimestampMs() < threshold)
                     .mapToLong(block -> block.endOffset() + 1)
                     .max()
                     .orElse(NOTHING);
    }

    /// Spec step 3: the slowest committed cursor (model `CommittedMin`), clamped to the backup floor (R4).
    private static Option<Long> untilConsumedFloor(RetentionPolicy policy,
                                                   Map<ConsumerGroupId, Long> committedCursors,
                                                   long backupFloor) {
        return some(policy).filter(RetentionPolicy::untilConsumed)
                   .map(declared -> Math.min(committedMin(committedCursors),
                                             backupFloor));
    }

    private static long committedMin(Map<ConsumerGroupId, Long> committedCursors) {
        return committedCursors.values()
                               .stream()
                               .mapToLong(Long::longValue)
                               .min()
                               .orElse(NOTHING);
    }

    /// Spec step 4: the offset that leaves at most `maxCount` records below `sealedThrough`; never clamped (R3).
    private static Option<Long> countFloor(RetentionPolicy policy, long sealedThrough) {
        return policy.maxCount()
                     .map(maxCount -> Math.max(NOTHING,
                                               sealedThrough - Math.max(maxCount, NOTHING)));
    }

    /// Spec step 5: the base of the oldest block of the newest run whose `blockBytes` sum to at most `maxBytes`, from the
    /// index alone (C-STR-P1-1); never clamped (R3).
    private static Option<Long> sizeFloor(RetentionPolicy policy, List<BlockIndexEntry> blocks) {
        return policy.maxBytes()
                     .map(maxBytes -> keptFrom(blocks, maxBytes));
    }

    /// The suffix sums only fall as the start moves up, so the first start that fits is the oldest kept block; none fits
    /// (the newest block alone is over the budget) drops every block, as `Reclaim` keeps the last one regardless. Quadratic in
    /// the block count `[marked guess: a partition holds some thousands of blocks, so a pass is cheap]`.
    private static long keptFrom(List<BlockIndexEntry> blocks, long maxBytes) {
        return oldestKept(blocks, maxBytes).map(BlockIndexEntry::baseOffset)
                         .or(() -> endOfNewest(blocks));
    }

    private static Option<BlockIndexEntry> oldestKept(List<BlockIndexEntry> blocks, long maxBytes) {
        return IntStream.range(0,
                               blocks.size())
                        .filter(start -> bytesFrom(blocks, start) <= maxBytes)
                        .mapToObj(blocks::get)
                        .findFirst()
                        .map(Option::some)
                        .orElseGet(Option::none);
    }

    private static long bytesFrom(List<BlockIndexEntry> blocks, int start) {
        return blocks.subList(start,
                              blocks.size())
                     .stream()
                     .mapToLong(BlockIndexEntry::blockBytes)
                     .sum();
    }

    private static long endOfNewest(List<BlockIndexEntry> blocks) {
        return blocks.isEmpty()
               ? NOTHING
               : blocks.getLast()
                       .endOffset() + 1;
    }

    /// Model `BackupIntervalFloor`: the lowest backed-up cursor among the unbacked groups, or `sealedThrough` when none is.
    private static long backupIntervalFloor(Map<ConsumerGroupId, Long> committedCursors,
                                            Map<ConsumerGroupId, Long> backedUpCursors,
                                            long sealedThrough) {
        return unbackedGroups(committedCursors, backedUpCursors).mapToLong(group -> backedUpOf(backedUpCursors, group))
                             .min()
                             .orElse(sealedThrough);
    }

    /// Model `UnbackedGroups`: groups whose last backed-up cursor is below the committed one. A group with
    /// `backedUp == committed` is not one, so a stalled group does not pin the floor (R2).
    private static Stream<ConsumerGroupId> unbackedGroups(Map<ConsumerGroupId, Long> committedCursors,
                                                          Map<ConsumerGroupId, Long> backedUpCursors) {
        return committedCursors.entrySet()
                               .stream()
                               .filter(entry -> backedUpOf(backedUpCursors,
                                                           entry.getKey()) < entry.getValue())
                               .map(Map.Entry::getKey);
    }

    private static long backedUpOf(Map<ConsumerGroupId, Long> backedUpCursors, ConsumerGroupId group) {
        return backedUpCursors.getOrDefault(group, NOTHING);
    }

    long NOTHING = 0L;

    record unused() implements RetentionController {}
}
