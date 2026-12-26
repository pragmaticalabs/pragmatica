// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.FenceRecord;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.MembershipState;
import org.pragmatica.aether.deployment.membership.committed.NodeLifecycle;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.committed.Transition;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue.nodeRecordValue;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk.atRisk;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined.noneNeverJoined;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure.noneUnplannedFailure;
import static org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt.safeHalt;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The membership slice of the cluster model (lane L5a): the leader-side [MembershipState] the membership step reads, and
/// the committed `NodeRecordKey`, `RingStateKey` and `QuorumHeartbeatKey` values it was projected from.
///
/// - `committed`: every committed node record, stored VERBATIM as the KV holds it. A transaction's CAS `expected` is read
///   from here and never re-derived from a [NodeRecord]: the applier compares by exact equality, so a re-encoded value
///   could differ in a field membership does not own and refuse every write.
/// - `committedRings`: every committed `RingStateKey` value (A-6), verbatim, for the same reason. Core KV holds only
///   [#GLOBAL_RING_STATE] (C-L5B-5).
/// - `committedHeartbeat`: the committed `QuorumHeartbeatKey` value (A-3, lane L9), verbatim, for the same reason: the
///   heartbeat write is a CAS on it.
/// - `state`: `state.records` is the projection of `committed` ([#toRecord]); `state.nextDrainSeq` and
///   `state.ringFenceHolder` are the projection of `committedRings` (`lastDrainSeq + 1` and the fence), never carried from
///   the previous in-process state, so a new leader resumes from what the KV holds; every other field is the step's own.
///   `state.ringEpoch` is NOT committed: GLOBAL's epoch is `GlobalRingAuthority`'s alone (C-L5B-3 am.1), so the in-process
///   GLOBAL `ringEpoch` is not authoritative and nothing reads it outside the step. `state.committedSlot` is at least the
///   committed heartbeat's slot ([#projectedFrom]).
/// - `genesisWatch`: the leader's genesis alarm bookkeeping ([GenesisWatch], C-W1-GENESIS F1b/F1d), in-process only and
///   never committed; every projection carries it unchanged.
///
/// **Per-ring state (A-6).** A step that changes a ring's `(nextDrainSeq - 1, fence)` writes that ring's `RingStateKey` as a
/// CAS on the committed value, in the SAME transaction as its record writes ([#drafts]); the value carries no `ringEpoch`.
/// The leader reads the key at activation: the slice is rebuilt from the committed rows, and [#activationHolds] gives the
/// hold of every ring whose committed fence is set.
///
/// **The boundary pair.** [#toRecord] projects a wire value to the membership record; [#toValue] encodes a membership record
/// back over the committed value it replaces. The step owns only phase, record epoch, boot token, drain outcome and
/// `replacedBy`; every other wire field is carried from the prior value. A value with no projection (phase `UNKNOWN`, a
/// live phase with no boot token, a present `communityId`: a core record carries none by spec, membership.md:200-201, :220, and worker records get their own codec in Wave 4) is **unprojectable**: the node stays in `committed`, is
/// absent from `state.records`, and every input naming it leaves the slice unchanged, so an `AdmitStatic` for it is
/// refused exactly as for any node with a record (A-2).
///
/// **LOSSLESS WRITE**, the one invariant of the write side: a step's record write is emitted only when the value it is
/// encoded as projects back to the step's record on every field the step reads ([#READ_FIELDS]). Otherwise the step emits
/// no transaction and the slice is unchanged, the same treatment as an unprojectable record. It is enforced once, on the
/// path every `RecordUpdate` takes ([#recordMutation]). It refuses every ring other than [#GLOBAL_RING] (a core record is in the global ring by spec), and
/// a `drainSeq` outside `DRAINING` (the wire drain is none on every other phase).
public record MembershipSlice(MembershipState state,
                              Map<NodeId, NodeRecordValue> committed,
                              Map<RingStateKey, RingStateValue> committedRings,
                              Option<QuorumHeartbeatValue> committedHeartbeat,
                              GenesisWatch genesisWatch) {
    /// The ring of every core record: a record whose `communityId` is none is in the global ring (a core record carries no
    /// `communityId` by spec, membership.md:200-201, :220; worker records get their own codec in Wave 4).
    public static final RingId GLOBAL_RING = RingId.ringId(1);
    /// The one `RingStateKey` core KV holds: [#GLOBAL_RING]'s (C-L5B-3, C-L5B-5).
    static final RingStateKey GLOBAL_RING_STATE = RingStateKey.ringStateKey(Global.global());

    private static final org.pragmatica.aether.slice.kvstore.NodePhase WIRE_DRAINING = wirePhase(NodePhase.DRAINING);

    private static final Cause UNKNOWN_PHASE = Causes.cause("A node record in phase UNKNOWN has no membership projection");

    private static final Fn1<Cause, org.pragmatica.aether.slice.kvstore.NodePhase> NO_BOOT_TOKEN = Causes.forOneValue("A node record in live phase %s has no boot token");

    private static final Fn1<Cause, String> COMMUNITY_RING = Causes.forOneValue("A node record of community %s has no membership projection: a core record carries no communityId (membership.md:200-201, :220)");

    private static final Cause NO_DRAIN = Causes.cause("A DRAINING node record with no drain has no membership projection: its place in the ring's drain order is unknown");

    private static final Fn1<Cause, RingId> NO_CORE_RING_STATE = Causes.forOneValue("Ring %s has no RingStateKey in core KV: core KV holds only the GLOBAL ring's (C-L5B-5)");

    /// The reason an `AT_RISK` outcome is written with when the record it replaces holds no drain to name: unreachable from
    /// the step, which writes `AT_RISK` only on the exit of a `DRAINING` record (whose projection requires a drain).
    static final String UNRECORDED_REASON = "unrecorded";
    /// The genesis alarms' channel (C-W1-GENESIS F1b/F1d, addendum 1 §2): the existing `GENESIS_SEAT_UNREACHABLE` operator
    /// vocabulary, no new alert family. Each alarm has its own subject, so neither is taken for a Rabia seat's warning.
    static final String GENESIS_ALARM_CODE = OperatorWarningCode.GENESIS_SEAT_UNREACHABLE.code();
    /// The subject of the refuse-and-alarm (F1b): an installed Rabia epoch past 0 with no committed record.
    static final String GENESIS_REFUSED_SUBJECT = "membership-genesis-epoch";
    /// The subject of the liveness alarm (F1d): gate (d) unmet past [#genesisCommitAlarmAfterMs].
    static final String GENESIS_TOKENS_SUBJECT = "membership-genesis-tokens";
    /// The named log line of the refuse-and-alarm (F1b).
    static final String GENESIS_REFUSED_LOG = "membership-genesis-refused: ";
    /// `genesis_commit_alarm_after` in genesis rounds (the tick, [Timing#tick]). PROVISIONAL, a matter of taste (addendum 1 §2:
    /// 3 x the genesis round interval); nothing derives it. What would settle it: an observed epoch-0-to-genesis latency.
    static final long GENESIS_COMMIT_ALARM_ROUNDS = 3L;

    private static final String GENESIS_RESET = "Recovery: the genesis reset; stop every core and every worker or governor connected"
                                              + " to them, then start the cores (aether/docs/operators/durable-control-recovery.md)";

    /// The [NodeRecord] fields the membership step reads, each of which a record write must carry (LOSSLESS WRITE). The
    /// two others are excluded because nothing reads them: `term` is only stamped (the wire has no field for it), and
    /// `atRiskLives` is derived from the outcome and boot and has no reader outside [NodeRecord].
    private static final List<Fn1<Object, NodeRecord>> READ_FIELDS = List.of(NodeRecord::phase,
                                                                             NodeRecord::ep,
                                                                             NodeRecord::boot,
                                                                             NodeRecord::ring,
                                                                             NodeRecord::drainSeq,
                                                                             NodeRecord::drainOutcome,
                                                                             NodeRecord::replacedBy);

    public MembershipSlice {
        committed = Map.copyOf(committed);
        committedRings = Map.copyOf(committedRings);
    }

    public static MembershipSlice membershipSlice(MembershipState state,
                                                  Map<NodeId, NodeRecordValue> committed,
                                                  Map<RingStateKey, RingStateValue> committedRings,
                                                  Option<QuorumHeartbeatValue> committedHeartbeat) {
        return membershipSlice(state, committed, committedRings, committedHeartbeat, GenesisWatch.IDLE);
    }

    private static MembershipSlice membershipSlice(MembershipState state,
                                                   Map<NodeId, NodeRecordValue> committed,
                                                   Map<RingStateKey, RingStateValue> committedRings,
                                                   Option<QuorumHeartbeatValue> committedHeartbeat,
                                                   GenesisWatch genesisWatch) {
        return new MembershipSlice(state, committed, committedRings, committedHeartbeat, genesisWatch);
    }

    /// The leader's genesis alarm bookkeeping (C-W1-GENESIS F1b/F1d, #4272): it makes each alarm fire once per ENTRY into its
    /// condition, not on every attempt (activation, tick, seams refresh, ProcessKnown).
    /// - `refusalRaised`: the refuse-and-alarm (installed Rabia epoch past 0, no committed record) fired in the current entry;
    /// - `tokensAwaitedSinceMs`: when this leader first attempted with gate (d) unmet in the current entry;
    /// - `tokensAlarmRaised`: the liveness alarm fired in the current entry.
    ///
    /// An attempt outside both conditions (not the `LeaderValue` holder, a committed record, gate (d) met) resets it to
    /// [#IDLE], so a later entry alarms again. No recovery warning (`GENESIS_SEAT_REACHABLE`) is published on exit: the exit
    /// is genesis committing or the reset procedure, and neither needs an all-clear (asymmetry deliberate; none was asked).
    public record GenesisWatch(boolean refusalRaised, Option<Long> tokensAwaitedSinceMs, boolean tokensAlarmRaised) {
        static final GenesisWatch IDLE = genesisWatch(false, none(), false);
        static final GenesisWatch REFUSED = genesisWatch(true, none(), false);

        static GenesisWatch genesisWatch(boolean refusalRaised,
                                         Option<Long> tokensAwaitedSinceMs,
                                         boolean tokensAlarmRaised) {
            return new GenesisWatch(refusalRaised, tokensAwaitedSinceMs, tokensAlarmRaised);
        }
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
                                                               0L,
                                                               Map.of(),
                                                               Set.of()),
                               Map.of(),
                               Map.of(),
                               none());
    }

    /// The committed value of `node`'s record, verbatim.
    public Option<NodeRecordValue> committed(NodeId node) {
        return Option.option(committed.get(node));
    }

    /// Whether `node`'s committed record says it departed: DEPARTED, or a later phase of a departed node.
    public boolean isDeparted(NodeId node) {
        return committed(node).filter(MembershipSlice::hasDeparted)
                        .isPresent();
    }

    /// The nodes whose committed records say they departed.
    Set<NodeId> departedNodes() {
        return committed.entrySet()
                        .stream()
                        .filter(entry -> hasDeparted(entry.getValue()))
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toSet());
    }

    /// The one reading of a committed record's phase as departed. An unknown phase is not one.
    public static boolean hasDeparted(NodeRecordValue record) {
        return phaseOf(record.phase()).option()
                      .filter(NodeRecordApplier::isDeparted)
                      .isPresent();
    }

    /// The committed value of the ring state under `key`, verbatim.
    public Option<RingStateValue> committedRing(RingStateKey key) {
        return Option.option(committedRings.get(key));
    }

    /// The activation hold (A-6, INV-L1): per ring whose COMMITTED fence is set, the earliest time its next head may be
    /// promoted, one full push-lease window after `activationMs` (the new leader cannot know how much of the window passed
    /// under the previous tenure). A ring with no committed fence is not held. Pure: lane L7 schedules the
    /// `LeaseWindowElapsed` it produces.
    public Map<RingId, Long> activationHolds(long activationMs, long pushLeaseWindowMs) {
        return fences(committedRings).keySet()
                     .stream()
                     .collect(Collectors.toUnmodifiableMap(ring -> ring,
                                                           _ -> activationMs + pushLeaseWindowMs));
    }

    /// The slice after the committed leader became `leader`: the step's `leader` and `leaderTerm` (the view sequence; the
    /// term has no reader in the step beyond `LeaderFailover`'s increment).
    MembershipSlice withLeader(Option<LeaderValue> leader) {
        return leader.map(value -> membershipSlice(state.withLeader(value.leader(),
                                                                    value.viewSequence()),
                                                   committed,
                                                   committedRings,
                                                   committedHeartbeat,
                                                   genesisWatch))
                     .or(this);
    }

    // -- the step --------------------------------------------------------------------------------------------------
    /// The outcome of one membership step: the slice after it and the transactions that commit its effects. A step
    /// commits all its effects in ONE transaction, so `drafts` holds at most one entry; it is empty when the step wrote
    /// nothing.
    public record Stepped(MembershipSlice slice, List<TxDraft> drafts) {
        public Stepped {
            drafts = List.copyOf(drafts);
        }

        public static Stepped stepped(MembershipSlice slice, List<TxDraft> drafts) {
            return new Stepped(slice, drafts);
        }
    }

    /// Runs one membership input through the step and queues the step's transaction. Lane L7c (ruling C-L5A-1) arms the
    /// join path in production: a received `NodeReady` and a fired `JOIN_TIMEOUT` reach it from their handlers.
    static ClusterModel onInput(ClusterModel m, Ctx ctx, Input input) {
        var stepped = m.membership.step(input,
                                        ctx.nowMs(),
                                        ctx.settings().timing());

        m.membership = stepped.slice();
        stepped.drafts().forEach(draft -> Outbox.direct(m, draft));

        return m;
    }

    /// The unplanned departure of `node`: its transaction names the node, so that its outcome releases the one in-flight slot
    /// it takes ([Suspicions]), and witnesses the record of every other committed voter ([#departureOf]). A step that writes
    /// nothing takes no slot. Unlike [#onInput] it does not adopt the stepped slice: that slice holds `node`'s life dead, and a
    /// departure that does not commit leaves a live node, whose later planned drain must still be commanded. The committed
    /// record brings the new phase.
    static ClusterModel onUnplannedDeparture(ClusterModel m, Ctx ctx, NodeId node, Input input) {
        m.membership.step(input,
                          ctx.nowMs(),
                          ctx.settings().timing())
                    .drafts()
                    .forEach(draft -> Suspicions.submit(m,
                                                        node,
                                                        m.membership.departureOf(node, draft)));

        return m;
    }

    /// `draft` as the departure of `node`, valid only for the committed voter set it was counted against: of two departures
    /// counted against one set, the first to commit changes a record the other witnesses, so the applier refuses the other,
    /// in either order and however late it arrives.
    private TxDraft departureOf(NodeId node, TxDraft draft) {
        return draft.withNode(node)
                    .withGuards(state.committedVoters()
                                     .stream()
                                     .filter(voter -> !voter.equals(node))
                                     .sorted()
                                     .map(this::recordWitness)
                                     .toList());
    }

    private KVCommand.ReadWitness<AetherKey> recordWitness(NodeId voter) {
        return new KVCommand.ReadWitness<>(NodeRecordKey.nodeRecordKey(voter),
                                           committed(voter).map(value -> (Object) value));
    }

    /// One step of [NodeLifecycle] over `state`. An input naming an unprojectable node changes nothing. The next slice
    /// keeps `state.records` the projection of `committed` and the per-ring state the projection of `committedRings`: a
    /// record or ring state the step wrote is in the slice only once it commits and its put comes back, so the next CAS
    /// expects what the KV holds.
    Stepped step(Input input, long nowMs, Timing timing) {
        return isRefusedBySlice(input)
               ? unchanged()
               : stepped(NodeLifecycle.step(state, input), nowMs, timing);
    }

    /// An input the slice refuses before the step sees it: one naming an unprojectable node, or a genesis attempt over committed
    /// records ([#isGenesisOverCommittedRecords]).
    private boolean isRefusedBySlice(Input input) {
        return subjectOf(input).filter(this::isUnprojectable)
                        .isPresent() || isGenesisOverCommittedRecords(input);
    }

    /// Gate (b) of genesis (C-W1-GENESIS, #4268): the committed slice already holds a `NodeRecordKey`. Read from `committed`
    /// verbatim, so an unprojectable row counts too. Membership genesis runs once per cluster incarnation: a full restart starts
    /// with no row (`NodeRecordKey` is a `RuntimeKey`, never backed up, `BackupEntryCodec.isBackedUp`), so a restore never holds it
    /// back. Even without this gate a second batch would commit nothing (the fence, [NodeLifecycle#genesisAttempt]); the gate
    /// keeps a formed cluster from submitting one on every tick.
    private boolean isGenesisOverCommittedRecords(Input input) {
        return input instanceof Input.GenesisAttempt && !committed.isEmpty();
    }

    /// `LeaderGenesisAttempt`'s trigger (C-W1-GENESIS, #4268). Fairness (`GenesisEventuallyCommits`): the cluster model calls it on
    /// every activation (`Lifecycle.rebuild`, `Lifecycle.onLeader`), on every tick and on every seams refresh, so a false gate, a
    /// refused batch or a lost one is attempted again, and no attempt is the last. The roster is the installed Rabia
    /// configuration ([Seams#rabiaVoters]); with none installed there is no roster and nothing to attempt.
    static ClusterModel attemptGenesis(ClusterModel m, Ctx ctx) {
        return m.seams.rabiaVoters()
                      .map(voters -> attemptGenesis(m,
                                                    ctx,
                                                    genesisAttempt(m, ctx, voters)))
                      .or(m);
    }

    /// One attempt: the genesis alarms advance over it first ([#watched]), then the step runs it.
    private static ClusterModel attemptGenesis(ClusterModel m, Ctx ctx, Input.GenesisAttempt attempt) {
        m.membership = m.membership.watched(attempt, ctx);

        return onInput(m, ctx, attempt);
    }

    private static Input.GenesisAttempt genesisAttempt(ClusterModel m, Ctx ctx, VoterConfiguration voters) {
        var roster = Set.copyOf(voters.members());

        return Input.GenesisAttempt.genesisAttempt(ctx.self(),
                                                   voters.epoch(),
                                                   roster,
                                                   liveTokens(m, ctx, roster),
                                                   GLOBAL_RING);
    }

    /// The live boot token this leader knows for each roster member, an unknown (`0`) one left out: its own process's
    /// (`Settings.process`, the token `BootTokens.self()` holds), and each peer's as admitted (`Admission.token`, which
    /// `AdmissionSeam` reads from `BootTokens.tokenOf`).
    private static Map<NodeId, Long> liveTokens(ClusterModel m, Ctx ctx, Set<NodeId> roster) {
        return roster.stream()
                     .map(node -> Map.entry(node,
                                            tokenOf(m, ctx, node)))
                     .filter(entry -> entry.getValue() != 0L)
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static long tokenOf(ClusterModel m, Ctx ctx, NodeId node) {
        return node.equals(ctx.self())
               ? ctx.settings()
                    .process()
                    .bootToken()
               : m.admissions.get(node)
                             .map(Admission::token)
                             .or(0L);
    }

    // -- genesis alarms (C-W1-GENESIS F1b/F1d, #4272, addendum 1) ----------------------------------------------------
    /// The slice with its [GenesisWatch] advanced over `attempt`, an alarm newly due emitted on `ctx`. Only the committed
    /// `LeaderValue` holder (gate (a)) watches, and only while no record is committed (gate (b)): genesis is the leader's,
    /// and once a record commits there is nothing left to wait for.
    private MembershipSlice watched(Input.GenesisAttempt attempt, Ctx ctx) {
        return withGenesisWatch(committed.isEmpty() && NodeLifecycle.holdsLeaderValue(state, attempt)
                                ? watchedGenesis(attempt, ctx)
                                : GenesisWatch.IDLE);
    }

    private GenesisWatch watchedGenesis(Input.GenesisAttempt attempt, Ctx ctx) {
        return NodeLifecycle.isRabiaEpochZero(attempt)
               ? awaitedTokens(attempt, ctx)
               : refusedGenesis(attempt, ctx);
    }

    /// F1b, refuse-and-alarm: the installed Rabia epoch is past 0 and no record is committed. Genesis refuses (gate (c) is a
    /// stutter, [NodeLifecycle#genesisAttempt]) and never picks a roster; the alarm fires on the first attempt of the entry.
    private GenesisWatch refusedGenesis(Input.GenesisAttempt attempt, Ctx ctx) {
        return genesisWatch.refusalRaised()
               ? genesisWatch
               : alarmRefusal(attempt, ctx);
    }

    private static GenesisWatch alarmRefusal(Input.GenesisAttempt attempt, Ctx ctx) {
        var message = "Membership genesis refused: the installed Rabia configuration is epoch " + attempt.rabiaEpoch()
                    + " (roster " + sortedIds(attempt.roster())
                    + ") and no node record is committed; a later epoch is never a genesis roster. " + GENESIS_RESET;

        ctx.emit(new ClusterEffect.Log(GENESIS_REFUSED_LOG + message));
        ctx.warn(GENESIS_ALARM_CODE, GENESIS_REFUSED_SUBJECT, message);

        return GenesisWatch.REFUSED;
    }

    /// F1d, liveness: gate (d) unmet. The wait starts at the first attempt of the entry; the alarm fires once the wait is
    /// longer than [#genesisCommitAlarmAfterMs], on the first attempt past it (attempts ride activation, the tick, seams
    /// refreshes and ProcessKnown, so the alarm is late by at most one tick).
    private GenesisWatch awaitedTokens(Input.GenesisAttempt attempt, Ctx ctx) {
        var missing = NodeLifecycle.missingBootTokens(attempt);

        return missing.isEmpty()
               ? GenesisWatch.IDLE
               : unmetTokens(attempt, missing, ctx);
    }

    private GenesisWatch unmetTokens(Input.GenesisAttempt attempt, Set<NodeId> missing, Ctx ctx) {
        var since = genesisWatch.tokensAwaitedSinceMs().or(ctx.nowMs());
        var waited = ctx.nowMs() - since;

        return genesisWatch.tokensAlarmRaised() || waited <= genesisCommitAlarmAfterMs(ctx)
               ? GenesisWatch.genesisWatch(false, some(since), genesisWatch.tokensAlarmRaised())
               : alarmUnmetTokens(attempt, missing, since, waited, ctx);
    }

    private static GenesisWatch alarmUnmetTokens(Input.GenesisAttempt attempt,
                                                 Set<NodeId> missing,
                                                 long since,
                                                 long waited,
                                                 Ctx ctx) {
        ctx.warn(GENESIS_ALARM_CODE,
                 GENESIS_TOKENS_SUBJECT,
                 "Membership genesis has waited " + waited
                + " ms (bound " + genesisCommitAlarmAfterMs(ctx)
                + " ms) for the live boot token of " + sortedIds(missing)
                + " in the epoch-0 roster " + sortedIds(attempt.roster())
                + ". " + GENESIS_RESET);

        return GenesisWatch.genesisWatch(false, some(since), true);
    }

    /// `genesis_commit_alarm_after`: [#GENESIS_COMMIT_ALARM_ROUNDS] genesis rounds (PROVISIONAL, a matter of taste).
    static long genesisCommitAlarmAfterMs(Ctx ctx) {
        return GENESIS_COMMIT_ALARM_ROUNDS * ctx.settings()
                                                .timing()
                                                .tick();
    }

    private static List<String> sortedIds(Set<NodeId> nodes) {
        return nodes.stream()
                    .map(NodeId::id)
                    .sorted()
                    .toList();
    }

    private MembershipSlice withGenesisWatch(GenesisWatch watch) {
        return membershipSlice(state, committed, committedRings, committedHeartbeat, watch);
    }

    /// A step that wrote nothing and changed nothing: an input naming an unprojectable node, or a lossy record write.
    private Stepped unchanged() {
        return Stepped.stepped(this, List.of());
    }

    private Stepped stepped(Transition transition, long nowMs, Timing timing) {
        return drafts(transition, nowMs, timing).map(drafts -> committing(transition, drafts))
                     .or(this::unchanged);
    }

    private Stepped committing(Transition transition, List<TxDraft> drafts) {
        return Stepped.stepped(projectedFrom(transition.state(), committed, committedRings, committedHeartbeat), drafts);
    }

    /// The ONE transaction of a step (no transaction when the step writes nothing): its effects' record writes and the
    /// `RingStateKey` write of every ring whose state it changed, together, so the record and the ring state that orders it
    /// commit or fail as one (A-6: the same KV batch). The step is the unit, never the effect. None when a record write is
    /// lossy (LOSSLESS WRITE) or a changed ring has no core `RingStateKey`: then the step writes nothing at all.
    Option<List<TxDraft>> drafts(Transition transition, long nowMs, Timing timing) {
        return Option.all(mutationsOf(transition.effects(),
                                      nowMs,
                                      timing.drainTimeout()),
                          ringStateMutations(transition.state()))
                     .map(MembershipSlice::draftsOver);
    }

    private static List<TxDraft> draftsOver(List<KVCommand.Mutation<AetherKey, AetherValue>> records,
                                            List<KVCommand.Mutation<AetherKey, AetherValue>> rings) {
        return draftsOf(Stream.concat(records.stream(), rings.stream()).toList());
    }

    private static List<TxDraft> draftsOf(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return Stream.of(mutations)
                     .filter(writes -> !writes.isEmpty())
                     .map(MembershipSlice::draftOver)
                     .toList();
    }

    private static TxDraft draftOver(List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return TxDraft.draft(SubmitKind.MEMBERSHIP,
                             mutations.getFirst().key(),
                             mutations);
    }

    private Option<List<KVCommand.Mutation<AetherKey, AetherValue>>> mutationsOf(List<Effect> effects,
                                                                                 long nowMs,
                                                                                 long drainTimeoutMs) {
        return Option.allOf(effects.stream().flatMap(effect -> mutationsOf(effect, nowMs, drainTimeoutMs)).toList());
    }

    private Stream<Option<KVCommand.Mutation<AetherKey, AetherValue>>> mutationsOf(Effect effect,
                                                                                   long nowMs,
                                                                                   long drainTimeoutMs) {
        return switch (effect) {
            case Effect.RecordUpdate update -> Stream.of(recordMutation(update, nowMs, drainTimeoutMs));
            // The ring view's committed part is the RingStateKey row, written by ringStateMutations from the post-step state
            // (it also covers the post-lease promotion, which emits no RingViewUpdate). GLOBAL's views and epoch are
            // GlobalRingAuthority's (C-L5B-3 am.1): nothing else of the view is committed here.
            case Effect.RingViewUpdate _ -> Stream.empty();
            // Lane L9: the QuorumHeartbeatKey commit; lane L7h produces HeartbeatTick from the leader's HEARTBEAT timer (C-L9-1).
            case Effect.Heartbeat heartbeat -> Stream.of(some(heartbeatCas(heartbeat)));
            // Lane L10: the lease removal, atomic with the record.
            case Effect.RemoveNodeLease _ -> Stream.empty();
            // Lane L10: the owned-effect clear, atomic with the record.
            case Effect.ClearOwnedEffects _ -> Stream.empty();
            // Lane L6b: the DrainCommand to the ring's commanded head (the node drain wiring, which reads the GLOBAL epoch
            // it carries from GlobalRingAuthority, C-L5B-3 am.2). Nothing produces it while the step is unarmed.
            case Effect.DrainCommand _ -> Stream.empty();
            // The fence it announces is committed as RingStateKey.fence by ringStateMutations; the message that starts the
            // deposed head's push-lease window is lane L7's (its end, LeaseWindowElapsed, is a production producer).
            case Effect.FenceRequest _ -> Stream.empty();
        };
    }

    /// `node`'s record CAS: `expected` is the committed value verbatim (none when the node has no record), `replacement`
    /// the step's record written over it. None when the write is lossy: this is the one place LOSSLESS WRITE is enforced.
    private Option<KVCommand.Mutation<AetherKey, AetherValue>> recordMutation(Effect.RecordUpdate update,
                                                                              long nowMs,
                                                                              long drainTimeoutMs) {
        var prior = committed(update.node());

        return losslessValue(update.record(), prior, nowMs, drainTimeoutMs).map(value -> recordCas(update.node(),
                                                                                                   prior,
                                                                                                   value));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> recordCas(NodeId node,
                                                                        Option<NodeRecordValue> prior,
                                                                        NodeRecordValue value) {
        return new KVCommand.Mutation<>(NodeRecordKey.nodeRecordKey(node),
                                        prior.map(AetherValue.class::cast),
                                        some(value));
    }

    /// `PutHeartbeat(msgs, slot, voters, voters, FALSE)` as the `QuorumHeartbeatKey` CAS on the committed heartbeat: the
    /// ballots are the voters, because the value is applied only once a voter majority decided the commit (A-3).
    private KVCommand.Mutation<AetherKey, AetherValue> heartbeatCas(Effect.Heartbeat heartbeat) {
        return new KVCommand.Mutation<>(QuorumHeartbeatKey.INSTANCE,
                                        committedHeartbeat.map(AetherValue.class::cast),
                                        some(QuorumHeartbeatValue.quorumHeartbeatValue(heartbeat.slot(),
                                                                                       heartbeat.voters(),
                                                                                       heartbeat.voters())));
    }

    /// The `RingStateKey` CAS of every ring whose `(nextDrainSeq - 1, fence)` in `next` differs from its committed value
    /// (an absent value is `(0, none)`); none when a changed ring has no core `RingStateKey` (C-L5B-5).
    private Option<List<KVCommand.Mutation<AetherKey, AetherValue>>> ringStateMutations(MembershipState next) {
        return Result.allOf(ringsOf(next).map(ring -> ringStateMutation(next, ring)))
                     .map(MembershipSlice::present)
                     .option();
    }

    /// Every ring `next` holds a counter or a fence for.
    private static Stream<RingId> ringsOf(MembershipState next) {
        return Stream.concat(next.nextDrainSeq().keySet().stream(),
                             next.ringFenceHolder().keySet().stream())
                     .distinct();
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> present(List<Option<KVCommand.Mutation<AetherKey, AetherValue>>> writes) {
        return writes.stream()
                     .flatMap(Option::stream)
                     .toList();
    }

    private Result<Option<KVCommand.Mutation<AetherKey, AetherValue>>> ringStateMutation(MembershipState next,
                                                                                         RingId ring) {
        var lastDrainSeq = next.nextDrainSeqOf(ring) - 1;
        var fence = next.fenceOf(ring).map(MembershipSlice::ringFence);

        return ringStateKeyOf(ring).flatMap(key -> ringStateWrite(key, committedRing(key), lastDrainSeq, fence));
    }

    /// The core `RingStateKey` of `ring`: core KV holds only [#GLOBAL_RING_STATE] (C-L5B-5).
    private static Result<RingStateKey> ringStateKeyOf(RingId ring) {
        return ring.equals(GLOBAL_RING)
               ? Result.success(GLOBAL_RING_STATE)
               : NO_CORE_RING_STATE.apply(ring).result();
    }

    /// The ONE builder of a `RingStateKey` write (v4187a (a)): the value is built through the factory with the ring of the
    /// key it is written under, never a `ringEpoch` (C-L5B-3 am.1), and the CAS expects `expected`, the committed value
    /// verbatim. None when the committed value already holds `(lastDrainSeq, fence)`; a failure for a ring the factory
    /// refuses (every community ring, C-L5B-5).
    static Result<Option<KVCommand.Mutation<AetherKey, AetherValue>>> ringStateWrite(RingStateKey key,
                                                                                     Option<RingStateValue> expected,
                                                                                     long lastDrainSeq,
                                                                                     Option<RingFence> fence) {
        return holds(expected, lastDrainSeq, fence)
               ? Result.success(none())
               : RingStateValue.ringStateValue(key.ringId(),
                                               none(),
                                               lastDrainSeq,
                                               fence)
                               .map(value -> some(ringStateCas(key, expected, value)));
    }

    private static boolean holds(Option<RingStateValue> committed, long lastDrainSeq, Option<RingFence> fence) {
        return committed.map(value -> value.lastDrainSeq() == lastDrainSeq && value.fence()
                                                                                   .equals(fence))
                        .or(() -> lastDrainSeq == 0 && fence.isEmpty());
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> ringStateCas(RingStateKey key,
                                                                           Option<RingStateValue> expected,
                                                                           RingStateValue value) {
        return new KVCommand.Mutation<>(key, expected.map(AetherValue.class::cast), some(value));
    }

    private static RingFence ringFence(FenceRecord fence) {
        return RingFence.ringFence(fence.node(),
                                   BootToken.bootToken(fence.boot()),
                                   fence.drainSeq());
    }

    private static FenceRecord fenceRecord(RingFence fence) {
        return FenceRecord.fenceRecord(fence.nodeId(),
                                       fence.bootToken().value(),
                                       fence.drainSeq());
    }

    private boolean isUnprojectable(NodeId node) {
        return committed.containsKey(node) && !state.records()
                                                    .containsKey(node);
    }

    /// The node an input names. `Failover`, `ElectReplacement`, `HeartbeatTick` and `GenesisAttempt` name none (a failover to an unprojectable
    /// node is refused by the step itself: it is not a committed voter). `LeaseWindowElapsed` names none: it acts on its
    /// ring, and its node is the deposed head the fence identifies, so skipping it for that node would hold the ring's
    /// fence for ever.
    private static Option<NodeId> subjectOf(Input input) {
        return switch (input) {
            case Input.AdmitStatic admit -> some(admit.node());
            case Input.NodeReady ready -> some(ready.from());
            case Input.JoinTimeout timeout -> some(timeout.node());
            case Input.UnplannedDepart depart -> some(depart.node());
            case Input.PeerDead dead -> some(dead.node());
            case Input.Failover _ -> none();
            case Input.HeartbeatTick _ -> none();
            case Input.RequestDrain request -> some(request.node());
            case Input.StartReplacementDrain replace -> some(replace.node());
            case Input.CancelQueuedDrain cancel -> some(cancel.node());
            case Input.DrainReport report -> some(report.from());
            case Input.DrainHeadTimeout timeout -> some(timeout.node());
            case Input.LeaseWindowElapsed _ -> none();
            case Input.QueuedDrainFail fail -> some(fail.node());
            case Input.ReplicaReadyReport ready -> some(ready.from());
            case Input.ElectReplacement _ -> none();
            case Input.GenesisAttempt _ -> none();
        };
    }

    // -- committed records -----------------------------------------------------------------------------------------
    /// The slice after `node`'s record committed as `value`: the value is kept verbatim and `state.records` is projected
    /// again.
    MembershipSlice withCommitted(NodeId node, NodeRecordValue value) {
        var next = new HashMap<>(committed);

        next.put(node, value);

        return projectedFrom(state, next, committedRings, committedHeartbeat);
    }

    /// The slice after `node`'s record was removed from the KV. Membership never removes a record (A-2); the slice still
    /// mirrors what the KV holds.
    MembershipSlice withoutCommitted(NodeId node) {
        var next = new HashMap<>(committed);

        next.remove(node);

        return projectedFrom(state, next, committedRings, committedHeartbeat);
    }

    /// The slice after the ring state under `key` committed as `value`: kept verbatim, the per-ring state projected again.
    MembershipSlice withCommittedRing(RingStateKey key, RingStateValue value) {
        var next = new HashMap<>(committedRings);

        next.put(key, value);

        return projectedFrom(state, committed, next, committedHeartbeat);
    }

    /// The slice after the ring state under `key` was removed from the KV (membership never removes it; the slice mirrors
    /// what the KV holds).
    MembershipSlice withoutCommittedRing(RingStateKey key) {
        var next = new HashMap<>(committedRings);

        next.remove(key);

        return projectedFrom(state, committed, next, committedHeartbeat);
    }

    /// The slice after the quorum heartbeat committed as `value` (lane L9): kept verbatim, the next heartbeat's CAS expects
    /// it.
    MembershipSlice withCommittedHeartbeat(QuorumHeartbeatValue value) {
        return projectedFrom(state, committed, committedRings, some(value));
    }

    /// The slice after the quorum heartbeat was removed from the KV (membership never removes it; the slice mirrors what the KV
    /// holds, so the next heartbeat's CAS expects no value).
    MembershipSlice withoutCommittedHeartbeat() {
        return projectedFrom(state, committed, committedRings, none());
    }

    /// `state` over the committed rows: `records` from `committed`, `nextDrainSeq` and `ringFenceHolder` from
    /// `committedRings` (A-6: never from the previous in-process state); `committedSlot` at least the committed heartbeat's
    /// slot, so a new leader's heartbeats advance the sequence nodes already observed (A-3); every other field is the
    /// step's own.
    private MembershipSlice projectedFrom(MembershipState state,
                                          Map<NodeId, NodeRecordValue> committed,
                                          Map<RingStateKey, RingStateValue> committedRings,
                                          Option<QuorumHeartbeatValue> committedHeartbeat) {
        return membershipSlice(MembershipState.membershipState(projection(committed),
                                                               state.deadLives(),
                                                               state.leader(),
                                                               state.leaderTerm(),
                                                               state.commanded(),
                                                               fences(committedRings),
                                                               state.ringEpoch(),
                                                               committedSlot(state, committedHeartbeat),
                                                               nextDrainSeqs(committedRings),
                                                               state.replicaReported()),
                               committed,
                               committedRings,
                               committedHeartbeat,
                               genesisWatch);
    }

    private static long committedSlot(MembershipState state, Option<QuorumHeartbeatValue> committedHeartbeat) {
        return Math.max(state.committedSlot(),
                        committedHeartbeat.map(QuorumHeartbeatValue::slot).or(0L));
    }

    /// `nextDrainSeq` of the rings core KV holds: GLOBAL's `lastDrainSeq + 1`; no entry (the model's `Init`, 1) with no
    /// committed value.
    private static Map<RingId, Long> nextDrainSeqs(Map<RingStateKey, RingStateValue> committedRings) {
        return globalRing(committedRings).map(value -> Map.of(GLOBAL_RING,
                                                              value.lastDrainSeq() + 1))
                         .or(Map.of());
    }

    /// `ringFenceHolder` of the rings core KV holds: GLOBAL's committed fence; no entry (`NoFence`) without one.
    private static Map<RingId, FenceRecord> fences(Map<RingStateKey, RingStateValue> committedRings) {
        return globalRing(committedRings).flatMap(RingStateValue::fence)
                         .map(fence -> Map.of(GLOBAL_RING,
                                              fenceRecord(fence)))
                         .or(Map.of());
    }

    private static Option<RingStateValue> globalRing(Map<RingStateKey, RingStateValue> committedRings) {
        return Option.option(committedRings.get(GLOBAL_RING_STATE));
    }

    /// `state.records` as the projection of `committed`: an unprojectable value has no entry.
    private static Map<NodeId, NodeRecord> projection(Map<NodeId, NodeRecordValue> committed) {
        return committed.entrySet()
                        .stream()
                        .flatMap(MembershipSlice::projectedEntry)
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static Stream<Map.Entry<NodeId, NodeRecord>> projectedEntry(Map.Entry<NodeId, NodeRecordValue> entry) {
        return toRecord(entry.getValue()).map(record -> Map.entry(entry.getKey(),
                                                                  record))
                       .stream();
    }

    // -- the boundary pair -----------------------------------------------------------------------------------------
    /// The membership record a committed value projects to (field table: brief w1l5a1b P3). `term` has no wire field and
    /// no reader in the membership step, so it projects to 0; `drainSeq` is the drain's in `DRAINING` (a `DRAINING` value
    /// with no drain is unprojectable) and 0 in every other phase (the model zeroes it on every exit from `DRAINING`);
    /// `atRiskLives` is `{boot}` exactly when the outcome is `NONE_UNPLANNED_FAILURE` or `AT_RISK`.
    public static Result<NodeRecord> toRecord(NodeRecordValue value) {
        return Result.all(phaseOf(value.phase()),
                          bootOf(value),
                          ringOf(value),
                          drainSeqOf(value))
                     .map((phase, boot, ring, drainSeq) -> projected(value, phase, boot, ring, drainSeq));
    }

    /// The committed value `record` is written as, over `prior` (none for a fresh record). The step's fields come from
    /// `record`; each is written as the prior's own wire value when that value projects to the same field, so a reason or
    /// an absent token survives unchanged. Every other field is carried from `prior`; a fresh record is a `CORE` record with
    /// every option none and no reap attempt. `phaseEnteredAtMs` is `nowMs` when the phase changes and carried otherwise.
    /// `drain` is the step's too ([#drainOf]): present exactly in `DRAINING`. The step's writes reach the KV only through
    /// [#losslessValue], which refuses a value this encoding cannot hold; the partner [#toRecord] refuses a value with no
    /// projection in the same way (unprojectable).
    static NodeRecordValue toValue(NodeRecord record, Option<NodeRecordValue> prior, long nowMs, long drainTimeoutMs) {
        return nodeRecordValue(record.ep(),
                               wirePhase(record.phase()),
                               prior.map(NodeRecordValue::role).or(NodeRecordRole.CORE),
                               prior.flatMap(NodeRecordValue::communityId),
                               prior.flatMap(NodeRecordValue::storageId),
                               prior.flatMap(NodeRecordValue::placement),
                               bootTokenOf(record, prior),
                               drainOf(record, prior, nowMs, drainTimeoutMs),
                               drainOutcomeOf(record, prior),
                               record.replacedBy(),
                               phaseEnteredAt(record, prior, nowMs),
                               prior.map(NodeRecordValue::reapAttempts).or(0),
                               prior.flatMap(NodeRecordValue::freedAtMs));
    }

    /// The value `record` is written as over `prior`, when it projects back to `record` on every [#READ_FIELDS] field;
    /// none when the wire cannot hold one of them (an unprojectable value holds none).
    private static Option<NodeRecordValue> losslessValue(NodeRecord record,
                                                         Option<NodeRecordValue> prior,
                                                         long nowMs,
                                                         long drainTimeoutMs) {
        return some(toValue(record, prior, nowMs, drainTimeoutMs)).filter(value -> projectsBackTo(value, record));
    }

    private static boolean projectsBackTo(NodeRecordValue value, NodeRecord record) {
        return toRecord(value).map(written -> carriesReadFields(written, record))
                       .or(false);
    }

    private static boolean carriesReadFields(NodeRecord written, NodeRecord record) {
        return READ_FIELDS.stream().allMatch(field -> field.apply(written)
                                                           .equals(field.apply(record)));
    }

    private static NodeRecord projected(NodeRecordValue value, NodePhase phase, long boot, RingId ring, long drainSeq) {
        var outcome = outcomeOf(value.drainOutcome());

        return NodeRecord.nodeRecord(phase,
                                     value.recordEpoch(),
                                     0L,
                                     boot,
                                     ring,
                                     drainSeq,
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
                              ? NO_BOOT_TOKEN.apply(value.phase()).result()
                              : Result.success(0L));
    }

    /// The drain's `drainSeq` in `DRAINING`, unprojectable without a drain; 0 in every other phase, whatever the wire holds.
    private static Result<Long> drainSeqOf(NodeRecordValue value) {
        return value.phase() == WIRE_DRAINING
               ? value.drain()
                      .map(DrainSpec::drainSeq)
                      .toResult(NO_DRAIN)
               : Result.success(0L);
    }

    private static Result<RingId> ringOf(NodeRecordValue value) {
        return value.communityId()
                    .map(CommunityId::value)
                    .map(COMMUNITY_RING)
                    .map(Cause::<RingId> result)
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

    /// The wire outcome of `outcome`; an `AT_RISK` carries the reason of the drain it ends ([#atRiskReason]).
    private static Option<org.pragmatica.aether.slice.kvstore.DrainOutcome> wireOutcome(DrainOutcome outcome,
                                                                                        Option<NodeRecordValue> prior) {
        return switch (outcome) {
            case NONE -> none();
            case NONE_NEVER_JOINED -> some(noneNeverJoined());
            case NONE_UNPLANNED_FAILURE -> some(noneUnplannedFailure());
            case SAFE_HALT -> some(safeHalt());
            case AT_RISK -> some(atRisk(prior.flatMap(NodeRecordValue::drain).map(MembershipSlice::atRiskReason).or(UNRECORDED_REASON)));
        };
    }

    /// The `AT_RISK` reason of the drain a record leaves: its cause and its place in the ring's drain order. The step does
    /// not tell a head timeout from a confirmed head crash or an `AT_RISK` report (all three end the drain `AT_RISK`), so
    /// the reason names the drain, not the event (marked guess: the spec's `HEAD_CRASHED | DRAIN_TIMEOUT` needs an input
    /// that carries the event).
    private static String atRiskReason(DrainSpec drain) {
        return drain.cause() + " drain, drainSeq " + drain.drainSeq();
    }

    /// The drain a `DRAINING` record is under; none in every other phase (the model zeroes `drainSeq` on every exit from
    /// `DRAINING`). The prior's drain is kept verbatim when the write leaves it unchanged (same `DRAINING` phase, epoch and
    /// `drainSeq`); otherwise a new one whose deadline is `nowMs + drain_timeout`: every `DRAINING` write is an entry or a
    /// promotion to the ring's head, and the head's `drain_timeout` starts or resets with each (membership.md `RequestDrain`
    /// row). A queued non-head's deadline is not judged: only the head times out, and its promotion resets it.
    private static Option<DrainSpec> drainOf(NodeRecord record,
                                             Option<NodeRecordValue> prior,
                                             long nowMs,
                                             long drainTimeoutMs) {
        return record.phase() == NodePhase.DRAINING
               ? some(prior.filter(value -> isSameDrain(value, record))
                           .flatMap(NodeRecordValue::drain)
                           .or(() -> freshDrain(record, nowMs + drainTimeoutMs)))
               : none();
    }

    private static boolean isSameDrain(NodeRecordValue value, NodeRecord record) {
        return value.phase() == WIRE_DRAINING
               && value.recordEpoch() == record.ep()
               && value.drain()
                       .map(DrainSpec::drainSeq)
                       .equals(some(record.drainSeq()));
    }

    /// A core drain: in the GLOBAL ring (every core record is), `REPLACE` when the record names its replacement and
    /// `COMMANDED` otherwise (`LeaderStartReplacementDrain` requires `replacedBy`, `LeaderRequestDrain` its absence; marked
    /// guess: a core `MOVEMENT` drain is Wave 4's).
    private static DrainSpec freshDrain(NodeRecord record, long deadlineMs) {
        return DrainSpec.drainSpec(Global.global(),
                                   record.drainSeq(),
                                   deadlineMs,
                                   record.replacedBy().isPresent()
                                   ? DrainCause.REPLACE
                                   : DrainCause.COMMANDED);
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
                    .or(() -> wireOutcome(record.drainOutcome(),
                                          prior));
    }

    private static long phaseEnteredAt(NodeRecord record, Option<NodeRecordValue> prior, long nowMs) {
        return prior.filter(value -> value.phase() == wirePhase(record.phase()))
                    .map(NodeRecordValue::phaseEnteredAtMs)
                    .or(nowMs);
    }
}
