// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.MembershipState;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.CommunityId;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue.nodeRecordValue;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk.atRisk;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined.noneNeverJoined;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure.noneUnplannedFailure;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt.safeHalt;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The membership slice of the cluster model (lane L5a): the leader-side [MembershipState] the membership step reads, and
/// the committed `NodeRecordKey` values it was projected from.
///
/// - `committed`: every committed node record, stored VERBATIM as the KV holds it. A transaction's CAS `expected` is read
///   from here and never re-derived from a [NodeRecord]: the applier compares by exact equality, so a re-encoded value
///   could differ in a field membership does not own and refuse every write.
/// - `state`: `state.records` is the projection of `committed` ([#toRecord]); every other field is the step's own.
///
/// **The boundary pair.** [#toRecord] projects a wire value to the membership record; [#toValue] encodes a membership record
/// back over the committed value it replaces. The step owns only phase, record epoch, boot token, drain outcome and
/// `replacedBy`; every other wire field is carried from the prior value. A value with no projection (phase `UNKNOWN`, a
/// live phase with no boot token, a community ring before DHT D1) is **unprojectable**: the node stays in `committed`, is
/// absent from `state.records`, and every input naming it leaves the slice unchanged, so an `AdmitStatic` for it is
/// refused exactly as for any node with a record (A-2).
public record MembershipSlice(MembershipState state, Map<NodeId, NodeRecordValue> committed) {
    /// The ring of every core record: a record whose `communityId` is none is in the global ring (S14 swaps this for the
    /// wire ring id with DHT D1).
    static final RingId GLOBAL_RING = RingId.ringId(1);

    private static final Cause UNKNOWN_PHASE = Causes.cause("A node record in phase UNKNOWN has no membership projection");
    private static final Fn1<Cause, org.pragmatica.aether.slice.kvstore.NodePhase> NO_BOOT_TOKEN = Causes.forOneValue("A node record in live phase %s has no boot token");
    private static final Fn1<Cause, String> COMMUNITY_RING = Causes.forOneValue("A node record of community %s has no membership projection before DHT D1");

    /// The reason an `AT_RISK` outcome is written with when the record it replaces holds no reason. No L5a transition
    /// writes `AT_RISK`; lane L5b replaces this with the drain's own reason.
    static final String UNRECORDED_REASON = "unrecorded";

    public MembershipSlice {
        committed = Map.copyOf(committed);
    }

    public static MembershipSlice membershipSlice(MembershipState state, Map<NodeId, NodeRecordValue> committed) {
        return new MembershipSlice(state, committed);
    }

    /// The slice of a model with no committed record and no leader.
    public static MembershipSlice emptySlice() {
        return membershipSlice(MembershipState.membershipState(Map.of(),
                                                               Set.of(),
                                                               none(),
                                                               0L,
                                                               Map.of(),
                                                               Map.of(),
                                                               Map.of(),
                                                               0L),
                               Map.of());
    }

    /// The committed value of `node`'s record, verbatim.
    public Option<NodeRecordValue> committed(NodeId node) {
        return Option.option(committed.get(node));
    }

    /// The slice after `node`'s record committed as `value`: the value is kept verbatim and `state.records` is projected
    /// again.
    MembershipSlice withCommitted(NodeId node, NodeRecordValue value) {
        var next = new HashMap<>(committed);

        next.put(node, value);

        return projectedFrom(state, next);
    }

    /// The slice after `node`'s record was removed from the KV. Membership never removes a record (A-2); the slice still
    /// mirrors what the KV holds.
    MembershipSlice withoutCommitted(NodeId node) {
        var next = new HashMap<>(committed);

        next.remove(node);

        return projectedFrom(state, next);
    }

    private static MembershipSlice projectedFrom(MembershipState state, Map<NodeId, NodeRecordValue> committed) {
        return membershipSlice(MembershipState.membershipState(projection(committed),
                                                               state.deadLives(),
                                                               state.leader(),
                                                               state.leaderTerm(),
                                                               state.commanded(),
                                                               state.ringFenceHolder(),
                                                               state.ringEpoch(),
                                                               state.committedSlot()),
                               committed);
    }

    /// `state.records` as the projection of `committed`: an unprojectable value has no entry.
    private static Map<NodeId, NodeRecord> projection(Map<NodeId, NodeRecordValue> committed) {
        return committed.entrySet()
                        .stream()
                        .flatMap(MembershipSlice::projectedEntry)
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Stream<Map.Entry<NodeId, NodeRecord>> projectedEntry(Map.Entry<NodeId, NodeRecordValue> entry) {
        return toRecord(entry.getValue()).map(record -> Map.entry(entry.getKey(), record))
                                         .stream();
    }

    // -- the boundary pair -----------------------------------------------------------------------------------------
    /// The membership record a committed value projects to (field table: brief w1l5a1b P3). `term` has no wire field and
    /// no reader in the membership step, so it projects to 0; `drainSeq` is the drain's or 0 with no drain; `atRiskLives`
    /// is `{boot}` exactly when the outcome is `NONE_UNPLANNED_FAILURE` or `AT_RISK`.
    static Result<NodeRecord> toRecord(NodeRecordValue value) {
        return Result.all(phaseOf(value.phase()),
                          bootOf(value),
                          ringOf(value))
                     .map((phase, boot, ring) -> projected(value, phase, boot, ring));
    }

    /// The committed value `record` is written as, over `prior` (none for a fresh record). The step's fields come from
    /// `record`; each is written as the prior's own wire value when that value projects to the same field, so a reason or
    /// an absent token survives unchanged. Every other field is carried from `prior`; a fresh record is a `CORE` record with
    /// every option none and no reap attempt. `phaseEnteredAtMs` is `nowMs` when the phase changes and carried otherwise.
    static NodeRecordValue toValue(NodeRecord record, Option<NodeRecordValue> prior, long nowMs) {
        return nodeRecordValue(record.ep(),
                               wirePhase(record.phase()),
                               prior.map(NodeRecordValue::role)
                                    .or(NodeRecordRole.CORE),
                               prior.flatMap(NodeRecordValue::communityId),
                               prior.flatMap(NodeRecordValue::storageId),
                               prior.flatMap(NodeRecordValue::placement),
                               bootTokenOf(record, prior),
                               prior.flatMap(NodeRecordValue::drain),
                               drainOutcomeOf(record, prior),
                               record.replacedBy(),
                               phaseEnteredAt(record, prior, nowMs),
                               prior.map(NodeRecordValue::reapAttempts)
                                    .or(0),
                               prior.flatMap(NodeRecordValue::freedAtMs));
    }

    private static NodeRecord projected(NodeRecordValue value, NodePhase phase, long boot, RingId ring) {
        var outcome = outcomeOf(value.drainOutcome());

        return NodeRecord.nodeRecord(phase,
                                     value.recordEpoch(),
                                     0L,
                                     boot,
                                     ring,
                                     value.drain()
                                          .map(DrainSpec::drainSeq)
                                          .or(0L),
                                     outcome,
                                     value.replacedBy(),
                                     atRiskLives(outcome, boot));
    }

    private static Set<Long> atRiskLives(DrainOutcome outcome, long boot) {
        return outcome == DrainOutcome.NONE_UNPLANNED_FAILURE || outcome == DrainOutcome.AT_RISK
               ? Set.of(boot)
               : Set.of();
    }

    private static Result<NodePhase> phaseOf(org.pragmatica.aether.slice.kvstore.NodePhase phase) {
        return switch (phase) {
            case RESERVED -> Result.success(NodePhase.RESERVED);
            case PROVISIONING -> Result.success(NodePhase.PROVISIONING);
            case ADMITTED -> Result.success(NodePhase.ADMITTED);
            case ACTIVE -> Result.success(NodePhase.ACTIVE);
            case DRAINING -> Result.success(NodePhase.DRAINING);
            case DEPARTED -> Result.success(NodePhase.DEPARTED);
            case TERMINATED -> Result.success(NodePhase.TERMINATED);
            case FREED -> Result.success(NodePhase.FREED);
            case UNKNOWN -> UNKNOWN_PHASE.result();
        };
    }

    private static org.pragmatica.aether.slice.kvstore.NodePhase wirePhase(NodePhase phase) {
        return switch (phase) {
            case RESERVED -> org.pragmatica.aether.slice.kvstore.NodePhase.RESERVED;
            case PROVISIONING -> org.pragmatica.aether.slice.kvstore.NodePhase.PROVISIONING;
            case ADMITTED -> org.pragmatica.aether.slice.kvstore.NodePhase.ADMITTED;
            case ACTIVE -> org.pragmatica.aether.slice.kvstore.NodePhase.ACTIVE;
            case DRAINING -> org.pragmatica.aether.slice.kvstore.NodePhase.DRAINING;
            case DEPARTED -> org.pragmatica.aether.slice.kvstore.NodePhase.DEPARTED;
            case TERMINATED -> org.pragmatica.aether.slice.kvstore.NodePhase.TERMINATED;
            case FREED -> org.pragmatica.aether.slice.kvstore.NodePhase.FREED;
        };
    }

    /// The boot token; none projects to 0 outside a live phase and is unprojectable inside one, where
    /// `isCurrentAdmittedLife` and the dead-life set read it.
    private static Result<Long> bootOf(NodeRecordValue value) {
        return value.bootToken()
                    .map(token -> Result.success(token.value()))
                    .or(() -> value.phase()
                                   .holdsLife()
                              ? NO_BOOT_TOKEN.apply(value.phase())
                                             .result()
                              : Result.success(0L));
    }

    private static Result<RingId> ringOf(NodeRecordValue value) {
        return value.communityId()
                    .map(CommunityId::value)
                    .map(COMMUNITY_RING)
                    .map(Cause::<RingId>result)
                    .or(() -> Result.success(GLOBAL_RING));
    }

    private static DrainOutcome outcomeOf(Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> outcome) {
        return outcome.map(MembershipSlice::outcomeOf)
                      .or(DrainOutcome.NONE);
    }

    private static DrainOutcome outcomeOf(org.pragmatica.aether.slice.kvstore.DrainOutcome outcome) {
        return switch (outcome) {
            case NoneNeverJoined _ -> DrainOutcome.NONE_NEVER_JOINED;
            case NoneUnplannedFailure _ -> DrainOutcome.NONE_UNPLANNED_FAILURE;
            case SafeHalt _ -> DrainOutcome.SAFE_HALT;
            case AtRisk _ -> DrainOutcome.AT_RISK;
        };
    }

    private static Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> wireOutcome(DrainOutcome outcome) {
        return switch (outcome) {
            case NONE -> none();
            case NONE_NEVER_JOINED -> some(noneNeverJoined());
            case NONE_UNPLANNED_FAILURE -> some(noneUnplannedFailure());
            case SAFE_HALT -> some(safeHalt());
            case AT_RISK -> some(atRisk(UNRECORDED_REASON));
        };
    }

    private static Option<BootToken> bootTokenOf(NodeRecord record, Option<NodeRecordValue> prior) {
        return prior.filter(value -> value.bootToken()
                                          .map(BootToken::value)
                                          .or(0L) == record.boot())
                    .map(NodeRecordValue::bootToken)
                    .or(() -> some(BootToken.bootToken(record.boot())));
    }

    private static Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> drainOutcomeOf(NodeRecord record,
                                                                                         Option<NodeRecordValue> prior) {
        return prior.filter(value -> outcomeOf(value.drainOutcome()) == record.drainOutcome())
                    .map(NodeRecordValue::drainOutcome)
                    .or(() -> wireOutcome(record.drainOutcome()));
    }

    private static long phaseEnteredAt(NodeRecord record, Option<NodeRecordValue> prior, long nowMs) {
        return prior.filter(value -> value.phase() == wirePhase(record.phase()))
                    .map(NodeRecordValue::phaseEnteredAtMs)
                    .or(nowMs);
    }
}
