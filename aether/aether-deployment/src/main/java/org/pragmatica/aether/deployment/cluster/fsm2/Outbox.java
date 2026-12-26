// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.TreeMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.ArtifactIntent;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalIntent;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalMode;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalWrite;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.PendingGoal;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.Provenance;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.Submitted;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The write side of the cluster FSM (spec 5.7, 6.2): intents collected by the handlers of one mailbox drain, turned
/// into `LeaderTransaction`s at the flush, and the settlement and refusal handling that follows.
///
/// - **Goals** (placement, adoption, condemnation, re-issue) are collected per pair and written **per node** (R-5.7.4).
/// - **Artifact intents** (failures, retractions, retry resets) are collected per artifact; their judgment operations
///   fold into **one** mutation that rides the artifact's transaction (R-4.2.2, NT-108). A pair that is in both an
///   artifact transaction and the goal intents is written by the artifact transaction: failure handling wins.
/// - **Direct drafts** are single-purpose transactions (departures, targets, outcomes, ...), each submitted as is.
///
/// Every transaction carries the committed `LeaderValue` and exact expected values from the mirror (R-5.7.1). All the
/// transactions of one flush ride one `Submit` (one `apply(List)`).
public sealed interface Outbox {
    int GOAL_RESUBMISSIONS = 5;
    int ROLLBACK_RESUBMISSIONS = 5;

    // -- intents ---------------------------------------------------------------------------------------------------
    /// A fresh generation (R-1.6.1): the issuing leader's committed `viewSequence` and the next counter value.
    static Generation freshGeneration(ClusterModel m) {
        var sequence = m.leader.map(LeaderValue::viewSequence).or(0L);
        var generation = new Generation(sequence, m.genCounter);

        m.genCounter = m.genCounter + 1;

        return generation;
    }

    /// Record the intent to write `goal` for `pair`. A later intent for the same pair in the same drain replaces an
    /// earlier one. The goal counts as placed from now on, through `pendingGoals` (R-2.6, M-3).
    static ClusterModel goal(ClusterModel m,
                             SlicePair pair,
                             SliceGoal goal,
                             GoalMode mode,
                             Option<Generation> given,
                             String why) {
        return goalAnnouncing(m, pair, goal, mode, given, why, List.of());
    }

    /// As [#goal], and `routed` goes out when the transaction that carries this goal is accepted: an event that describes a decision
    /// is announced only once the decision is durable (a suspended, deposed or refused leader announces nothing).
    static ClusterModel goalAnnouncing(ClusterModel m,
                                       SlicePair pair,
                                       SliceGoal goal,
                                       GoalMode mode,
                                       Option<Generation> given,
                                       String why,
                                       List<RoutedEvent> routed) {
        return leaving(m, pair.node())
               ? m
               : record(m, pair, goal, mode, given, why, routed);
    }

    /// A node that is departing or departed gets no new goals: its rows are removed with its departure (R-4.3.0, R-4.3.5).
    private static boolean leaving(ClusterModel m, NodeId node) {
        return m.departing.containsKey(node) || m.departed.contains(node);
    }

    private static ClusterModel record(ClusterModel m,
                                       SlicePair pair,
                                       SliceGoal goal,
                                       GoalMode mode,
                                       Option<Generation> given,
                                       String why,
                                       List<RoutedEvent> routed) {
        var generation = switch (mode) {
            case FRESH -> freshGeneration(m);
            case ADOPT -> given.or(() -> freshGeneration(m));
            case REISSUE -> m.desired.get(pair).map(SliceDesiredValue::generation).or(() -> freshGeneration(m));
        };

        m.goalIntents = m.goalIntents.put(pair,
                                          new GoalIntent(goal, mode, generation, m.observed.get(pair), why, routed));
        Indexer.putPending(m, pair, new PendingGoal(goal, generation));

        return m;
    }

    /// Edit the intent of one artifact for this drain.
    static ClusterModel artifact(ClusterModel m, Artifact artifact, UnaryOperator<ArtifactIntent> edit) {
        var current = m.artifactIntents.get(artifact).or(ArtifactIntent.none());

        m.artifactIntents = m.artifactIntents.put(artifact, edit.apply(current));

        return m;
    }

    /// A goal write that rides the artifact's transaction (failure UNLOADED, retraction). Counts as placed-not from now.
    static ClusterModel artifactGoal(ClusterModel m, SlicePair pair, SliceGoal goal) {
        return leaving(m, pair.node())
               ? m
               : recordArtifactGoal(m, pair, goal);
    }

    private static ClusterModel recordArtifactGoal(ClusterModel m, SlicePair pair, SliceGoal goal) {
        var generation = freshGeneration(m);
        var write = new GoalWrite(pair, goal, generation, m.observed.get(pair));

        Indexer.putPending(m, pair, new PendingGoal(goal, generation));
        m.goalIntents = m.goalIntents.remove(pair);

        return artifact(m, pair.artifact(), intent -> intent.withGoal(write));
    }

    /// Queue a single-purpose transaction.
    static ClusterModel direct(ClusterModel m, TxDraft draft) {
        var next = new ArrayList<>(m.outbox);

        next.add(draft);
        m.outbox = next;

        return m;
    }

    static boolean hasIntents(ClusterModel m) {
        return ! m.goalIntents.isEmpty() || !m.artifactIntents.isEmpty() || !m.outbox.isEmpty() || Warnings.pending(m);
    }

    /// At the end of the step: if the handlers left intents and no flush is queued, queue one at the tail of the
    /// mailbox, so every input already queued is handled first (one drain, R-5.7.4).
    static ClusterModel requestFlush(ClusterModel m, Ctx ctx) {
        if (hasIntents(m) && !m.flushQueued) {
            m.flushQueued = true;
            ctx.emit(new ClusterEffect.Enqueue(new ClusterInput.Flush()));
        }

        return m;
    }

    // -- flush -----------------------------------------------------------------------------------------------------
    /// The end of a drain: build the transactions. While suspended (the committed leader is not this node) nothing is
    /// submitted and the intents are dropped; the exit on CI-16 re-derives them (3.2, R-5.7.1 (a)).
    ///
    /// ```tla Fsm2Leader:Flush
    /// \* Outbox.java flush. Suspended: nothing submitted, intents dropped, Warnings.suspended clears dirty.
    /// \* Else Warnings.draft (Warnings.java:553): one WARNINGS tx with the difference, unless one is in flight:
    /// \* each mutated row's expected value is the mirror's, its replacement the desired row and the mirror's revision + 1
    /// \* (Warnings.difference, desired, put; in the model the marker fields stay FALSE: nothing is held; the code row has none); then the goal
    /// \* draft; Outbox.java submitOne -> Submit effect -> one apply per step (ClusterFsmInterpreter.java).
    /// Flush(n) ==
    ///   /\ fsm[n] = "Active" /\ flushQ[n]
    ///   /\ IF Suspended(n)
    ///      THEN /\ Apply(n, warned[n], rows[n], FALSE, wInfl[n] /\ ~(\E t \in redo[n] : t.kind = "W"),
    ///                    gInfl[n] /\ ~(\E t \in redo[n] : t.kind = "G"), FALSE, FALSE, FALSE, shown, held[n], lnd[n], view[n])
    ///           /\ redo' = [redo EXCEPT ![n] = {}]     \* clearIntents drops the outbox, resubmission drafts included
    ///           /\ UNCHANGED net
    ///      ELSE LET draftW == Persists /\ dirty[n] /\ ~wInfl[n] /\ MUT # "nodraft"
    ///               D == Diff(warned[n], rows[n], held[n])
    ///               doW == draftW /\ D # {}
    ///               doG == gIntent[n]
    ///               wtx == [kind |-> "W", node |-> n, inc |-> inc[n], lv |-> view[n],
    ///                       wexp |-> [s \in D |-> rows[n][s]],
    ///                       wrep |-> [s \in D |-> Rev(Des(warned[n], held[n])[s], rows[n][s].rv + 1)],
    ///                       val |-> 0, exp |-> 0, cov |-> Len(held[n]),
    ///                       \* history (NoBlindTombstone): the committed-open rows this draft tombstones although this
    ///                       \* incarnation never closed them on an observed condition-off
    ///                       blind |-> {s \in D : rows[n][s].open /\ ~Des(warned[n], held[n])[s].open /\ s \notin closedOff[n]}]
    ///               gtx == [kind |-> "G", node |-> n, inc |-> inc[n], lv |-> view[n],
    ///                       wexp |-> EmptyF, wrep |-> EmptyF, val |-> target, exp |-> kvDesired, cov |-> 0, blind |-> {}]
    ///               \* Outbox.direct drafts of a witness-stale refusal go out unchanged, under the witness the node holds now
    ///               resub == {[t EXCEPT !.lv = view[n]] : t \in redo[n]}
    ///           IN /\ net' = net \cup (IF doW THEN {wtx} ELSE {}) \cup (IF doG THEN {gtx} ELSE {}) \cup resub
    ///              /\ redo' = [redo EXCEPT ![n] = {}]
    ///              /\ Apply(n, warned[n], rows[n], IF draftW THEN FALSE ELSE dirty[n], wInfl[n] \/ doW,
    ///                       gInfl[n] \/ doG, FALSE, FALSE, FALSE, shown, held[n], lnd[n], view[n])
    ///   /\ UNCHANGED <<nvars, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, fsm, inc, view, fired,
    ///                  settles, condBudget, faultBudget>>
    /// ```
    static ClusterModel flush(ClusterModel m, Ctx ctx, boolean suspended) {
        m.flushQueued = false;
        // Design-out by parking: while suspended nothing is submitted; event-only intents are parked and replayed on the CI-16 resume
        // (`Lifecycle.onLeader`), the rest are level-triggered and re-derived by the reconcile the resume queues.
        if (suspended || m.leader.isEmpty()) {
            park(m);
            dropIntents(m, ctx);
            clearIntents(m);

            return Warnings.suspended(m);
        }

        Warnings.draft(m, ctx);
        var drafts = materialize(m, ctx);

        clearIntents(m);
        // Design-out: the leader is present here (an empty leader returned above), so the empty arm only totals the fold.
        return drafts.isEmpty()
               ? m
               : m.leader.fold(() -> m, leader -> submit(m, ctx, drafts, leader));
    }

    /// Event-only intents (a blueprint removal, the removal of a terminated node's departure record, R-4.3.3, and the judgment operations that
    /// answer an event) survive a suspension: nothing re-derives them. A failure's operations are not parked: the failure sweep decides them
    /// again, and parking them would count twice. A deposition or a `Rebuild` still discards them (a named limit of R-4.3.3: the record of that
    /// one terminated id is kept).
    private static ClusterModel park(ClusterModel m) {
        m.parked = Stream.concat(m.parked.stream(),
                                 m.outbox.stream().filter(Outbox::isParkedRemoval)).toList();
        m.parkedOps = Stream.concat(m.parkedOps.stream(),
                                    m.artifactIntents.entries()
                                                     .stream()
                                                     .flatMap(entry -> entry.getValue()
                                                                            .ops()
                                                                            .stream()
                                                                            .filter(JudgmentOp::eventOnly)
                                                                            .map(op -> Map.entry(entry.getKey(),
                                                                                                 op))))
                            .toList();

        return m;
    }

    private static boolean isParkedRemoval(TxDraft draft) {
        return draft.kind() == SubmitKind.BLUEPRINT_REMOVAL || draft.kind() == SubmitKind.DIRECTIVE_REMOVAL;
    }

    private static ClusterModel clearIntents(ClusterModel m) {
        m.goalIntents = PMap.empty(m.scans);
        m.artifactIntents = PMap.empty(m.scans);
        m.outbox = List.of();

        return m;
    }

    private static ClusterModel dropIntents(ClusterModel m, Ctx ctx) {
        var dropped = m.goalIntents.size() + m.artifactIntents.size() + m.outbox.size();

        m.goalIntents.keys().forEach(pair -> Indexer.clearPending(m, pair));
        m.outbox.forEach(draft -> Blueprints.releaseUnsent(m, draft));
        m.outbox.forEach(draft -> Suspicions.release(m, draft));
        m.artifactIntents.values()
                         .forEach(intent -> intent.goals()
                                                  .forEach(write -> Indexer.clearPending(m,
                                                                                         write.pair())));
        if (dropped > 0) {
            ctx.metric("aether_deployment_fsm_submissions_total",
                       dropped,
                       Map.of("fsm", "cluster", "kind", "any", "outcome", "refused_witness_stale"));
        }

        return m;
    }

    private static ClusterModel submit(ClusterModel m, Ctx ctx, List<TxDraft> drafts, LeaderValue leader) {
        drafts.forEach(draft -> submitOne(m, ctx, draft, leader));

        return m;
    }

    /// The one counter site of `submissions_total{fsm=cluster}` at submit: a draft is counted under its own provenance (R-5.7.2, C-4152-1), `submitted`
    /// for a first submission (the 7.1 budget) and `resubmitted_witness_stale` for the unbudgeted resubmission of a stale-witness refusal. The submission
    /// in flight records the draft as [Provenance#DERIVED]: whatever is resubmitted from it later (a re-derivation, a failure) is budgeted again,
    /// unless it is refused under a stale witness once more.
    private static ClusterModel submitOne(ClusterModel m, Ctx ctx, TxDraft draft, LeaderValue leader) {
        var correlation = correlationId(m, ctx);

        m.submitted = m.submitted.put(correlation,
                                      new Submitted(correlation,
                                                    draft.kind(),
                                                    List.of(draft.withProvenance(Provenance.DERIVED)),
                                                    m.incarnation,
                                                    leader,
                                                    ctx.monoNs()));
        ctx.emit(new ClusterEffect.Submit(correlation,
                                          m.incarnation,
                                          draft.kind(),
                                          transaction(correlation, draft, leader)));
        ctx.metric("aether_deployment_fsm_submissions_total",
                   Map.of("fsm",
                          "cluster",
                          "kind",
                          draft.kind().name(),
                          "outcome",
                          draft.provenance().outcome()));

        return m;
    }

    /// `c<bootIncarnation>.<bootToken>-<incarnation>-<seq>` (P3-Q16): the incarnation and the sequence are unique within one process only,
    /// so the process identity qualifies the id; two leader processes never mint the same transaction id.
    private static String correlationId(ClusterModel m, Ctx ctx) {
        var process = ctx.settings().process();

        return "c" + process.bootIncarnation() + "." + process.bootToken() + "-" + m.incarnation + "-" + (++m.txSeq);
    }

    private static KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction(String correlation,
                                                                                   TxDraft draft,
                                                                                   LeaderValue leader) {
        return new KVCommand.LeaderTransaction<>(draft.key(), correlation, leader, draft.guards(), draft.mutations());
    }

    /// Turn the collected intents into drafts: artifact transactions first (failure handling wins), then per-node goal
    /// transactions, then the direct drafts in the order they were queued.
    static List<TxDraft> materialize(ClusterModel m, Ctx ctx) {
        var drafts = new ArrayList<TxDraft>();
        var covered = new HashSet<SlicePair>();

        m.artifactIntents.entries()
                         .stream()
                         .sorted(Comparator.comparing(entry -> entry.getKey()
                                                                    .asString()))
                         .forEach(entry -> artifactDraft(m,
                                                         ctx,
                                                         entry.getKey(),
                                                         entry.getValue(),
                                                         covered).onPresent(drafts::add));
        drafts.addAll(goalDrafts(m, ctx, covered));
        drafts.addAll(m.outbox);

        return drafts;
    }

    private static Option<TxDraft> artifactDraft(ClusterModel m,
                                                 Ctx ctx,
                                                 Artifact artifact,
                                                 ArtifactIntent intent,
                                                 Set<SlicePair> covered) {
        var live = liveWrites(m, intent.goals());
        var mutations = Stream.of(judgmentMutation(m, artifact, intent).stream(),
                                  live.stream()
                                      .map(write -> desiredMutation(m,
                                                                    ctx,
                                                                    write.pair(),
                                                                    write.goal(),
                                                                    write.generation())),
                                  intent.extras().stream())
                              .flatMap(Function.identity())
                              .toList();

        live.forEach(write -> covered.add(write.pair()));

        return mutations.isEmpty()
               ? Option.none()
               : Option.some(TxDraft.draft(SubmitKind.FAILURE,
                                           new ArtifactJudgmentKey(artifact),
                                           mutations)
                                    .withGuards(live.stream()
                                                    .map(write -> observedGuard(write.pair(),
                                                                                write.guard()))
                                                    .toList())
                                    .withPairs(live.stream().map(GoalWrite::pair).collect(Collectors.toSet()))
                                    .withOnAccepted(intent.routed())
                                    .withEventOps(intent.ops().stream().filter(JudgmentOp::eventOnly).toList()));
    }

    /// The goal writes whose decision still stands; the others release their pending entry.
    private static List<GoalWrite> liveWrites(ClusterModel m, List<GoalWrite> writes) {
        writes.stream()
              .filter(write -> !stillCurrent(m,
                                             write.pair(),
                                             write.guard()))
              .forEach(write -> Indexer.clearPending(m,
                                                     write.pair()));

        return writes.stream()
                     .filter(write -> stillCurrent(m,
                                                   write.pair(),
                                                   write.guard()))
                     .toList();
    }

    /// The judgment of `artifact` with the operations queued in this drain so far.
    static Option<ArtifactJudgmentValue> queuedJudgment(ClusterModel m, Artifact artifact) {
        return JudgmentOp.fold(m.judgments.get(artifact),
                               m.artifactIntents.get(artifact).map(ArtifactIntent::ops).or(List.of()));
    }

    /// The artifact's judgment as one mutation, only when the folded operations change it.
    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> judgmentMutation(ClusterModel m,
                                                                                       Artifact artifact,
                                                                                       ArtifactIntent intent) {
        var committed = m.judgments.get(artifact);
        var folded = JudgmentOp.fold(committed, intent.ops());

        return intent.ops()
                     .isEmpty() || folded.equals(committed)
               ? Option.none()
               : Option.some(new KVCommand.Mutation<>(new ArtifactJudgmentKey(artifact),
                                                      committed.map(v -> (AetherValue) v),
                                                      folded.map(v -> (AetherValue) v)));
    }

    private static List<TxDraft> goalDrafts(ClusterModel m, Ctx ctx, Set<SlicePair> covered) {
        var byNode = new TreeMap<NodeId, List<Map.Entry<SlicePair, GoalIntent>>>();

        m.goalIntents.entries()
                     .stream()
                     .filter(entry -> !covered.contains(entry.getKey()))
                     .sorted(Comparator.comparing(entry -> entry.getKey(),
                                                  Rows.PAIR_ORDER))
                     .forEach(entry -> byNode.computeIfAbsent(entry.getKey().node(),
                                                              _ -> new ArrayList<>())
                                             .add(entry));

        return byNode.entrySet()
                     .stream()
                     .flatMap(node -> goalDraft(m,
                                                ctx,
                                                node.getKey(),
                                                node.getValue()).stream())
                     .toList();
    }

    private static Option<TxDraft> goalDraft(ClusterModel m,
                                             Ctx ctx,
                                             NodeId node,
                                             List<Map.Entry<SlicePair, GoalIntent>> entries) {
        entries.stream().filter(entry -> !stands(m, entry)).forEach(entry -> releaseUnwritten(m, entry.getKey()));
        var live = entries.stream().filter(entry -> stands(m, entry)).toList();
        var mutations = live.stream()
                            .map(entry -> desiredMutation(m,
                                                          ctx,
                                                          entry.getKey(),
                                                          entry.getValue().goal(),
                                                          entry.getValue().generation()))
                            .toList();

        return mutations.isEmpty()
               ? Option.none()
               : Option.some(TxDraft.draft(SubmitKind.GOALS,
                                           mutations.getFirst().key(),
                                           mutations)
                                    .withGuards(Stream.concat(live.stream()
                                                                  .map(entry -> observedGuard(entry.getKey(),
                                                                                              entry.getValue().guard())),
                                                              gateGuards(m, live))
                                                      .toList())
                                    .withPairs(live.stream().map(Map.Entry::getKey).collect(Collectors.toSet()))
                                    .withNode(node)
                                    .withOnAccepted(started(ctx, node, live)));
    }

    /// #3389, #3836: the witnesses of each live LOADED or ACTIVE goal on every fact its gate reads (the SliceTarget row, the owner's blueprint and
    /// the declared rows of its artifact, [Routes#goalWitnesses]): the goal is refused if one moved between the decision and the commit. Pairs of one
    /// blueprint share its witness, which is written once. An UNLOADED goal carries none.
    private static Stream<KVCommand.ReadWitness<AetherKey>> gateGuards(ClusterModel m,
                                                                       List<Map.Entry<SlicePair, GoalIntent>> live) {
        return live.stream()
                   .filter(Outbox::gated)
                   .flatMap(entry -> Routes.goalWitnesses(Routes.mirror(m),
                                                          entry.getKey().artifact())
                                           .stream())
                   .distinct();
    }

    /// A goal that loads: LOADED or ACTIVE. An UNLOADED goal is never gated on the declared rows (it only removes).
    private static boolean gated(Map.Entry<SlicePair, GoalIntent> entry) {
        return entry.getValue()
                    .goal() != SliceGoal.UNLOADED;
    }

    /// A fresh LOADED goal announces `DeploymentStarted` when its transaction is accepted, and so does any event its intent carries.
    private static List<RoutedEvent> started(Ctx ctx, NodeId node, List<Map.Entry<SlicePair, GoalIntent>> live) {
        return Stream.concat(live.stream()
                                 .filter(entry -> entry.getValue()
                                                       .mode() == GoalMode.FRESH && entry.getValue()
                                                                                         .goal() == SliceGoal.LOADED)
                                 .<RoutedEvent> map(entry -> new RoutedEvent.DeploymentStarted(entry.getKey().artifact(),
                                                                                               node,
                                                                                               ctx.nowMs())),
                             live.stream().flatMap(entry -> entry.getValue()
                                                                 .routed()
                                                                 .stream()))
                     .toList();
    }

    /// A goal released unwritten (its guard moved, or it is past the resubmission bound) is derived again by the next reconcile. A goal
    /// UNLOADED of a removed target or blueprint has no deriving sweep but the orphan audit, so the audit is made due: the unload is
    /// derived again at the next reconcile, not at the tenth tick (#2864, the observed/desired residue after a rollback).
    private static ClusterModel releaseUnwritten(ClusterModel m, SlicePair pair) {
        m.auditDue = m.auditDue || m.pendingGoals.get(pair)
                                                 .map(pending -> pending.goal() == SliceGoal.UNLOADED)
                                                 .or(false);

        return Indexer.clearPending(m, pair);
    }

    /// A goal intent stands while its observed guard is current; a goal ACTIVE also only while nothing retires the artifact's blueprint
    /// (#2864): no rollback of a blueprint that declares the artifact is queued or in flight, and the target's owning blueprint is not
    /// gone. Once the rollback is decided nothing of the blueprint is promoted, whichever of the activation and the rollback was derived
    /// first, and also between the rollback's commit and the commit of the removal of its targets.
    private static boolean stands(ClusterModel m, Map.Entry<SlicePair, GoalIntent> entry) {
        return stillCurrent(m,
                            entry.getKey(),
                            entry.getValue().guard())
               && !promotesRetired(m, entry)
               && rowsCommitted(m, entry);
    }

    /// #3389: a goal that loads waits until every declared route row of its artifact is committed, so a slice never loads before its routes
    /// are `Declared`; the transaction then witnesses what the gate reads ([#gateGuards]). The commit of a row requests the reconcile that derives the
    /// held goal again (`Judgments`).
    private static boolean rowsCommitted(ClusterModel m, Map.Entry<SlicePair, GoalIntent> entry) {
        return ! gated(entry) || Routes.rowsCommitted(m,
                                                      entry.getKey().artifact());
    }

    private static boolean promotesRetired(ClusterModel m, Map.Entry<SlicePair, GoalIntent> entry) {
        var artifact = entry.getKey().artifact();

        return entry.getValue()
                    .goal() == SliceGoal.ACTIVE && (Outcomes.rollingBack(m, artifact) || Blueprints.ownerRemoved(m,
                                                                                                                 artifact));
    }

    /// A decision stands only while the observed value it was derived from is still the one in the mirror.
    private static boolean stillCurrent(ClusterModel m, SlicePair pair, Option<SliceObservedValue> guard) {
        return m.observed.get(pair)
                         .equals(guard);
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> desiredMutation(ClusterModel m,
                                                                              Ctx ctx,
                                                                              SlicePair pair,
                                                                              SliceGoal goal,
                                                                              Generation generation) {
        var expected = m.desired.get(pair);
        var replacement = expected.filter(value -> value.goal() == goal && value.generation()
                                                                                .equals(generation))
                                  .or(() -> new SliceDesiredValue(goal,
                                                                  generation,
                                                                  ctx.nowMs()));

        return new KVCommand.Mutation<>(pair.desiredKey(),
                                        expected.map(v -> (AetherValue) v),
                                        Option.some((AetherValue) replacement));
    }

    private static KVCommand.ReadWitness<AetherKey> observedGuard(SlicePair pair, Option<SliceObservedValue> guard) {
        return new KVCommand.ReadWitness<>(pair.observedKey(), guard.map(v -> (Object) v));
    }

    /// A submission that was never settled is lost (#2143): after `Settings#submissionExpiry` (the consensus `applyTimeout` plus a margin,
    /// MQ-7) it no longer counts as in flight, its pending goals are released (M-3), and the next reconcile re-derives it. The bound
    /// exceeds `applyTimeout`, so a batch the consensus engine still owns is never released.
    // BER-free absorption, design-out: a submission that never settled is dropped from `submitted` and its pending goals are released.
    // Guarantee: the loss is re-derived, never silent. Mechanism: the `lost` metric here, and the next reconcile derives the same
    // intent again from the mirror (level-triggered), so nothing depends on the lost write having landed.
    /// ```tla Fsm2Leader:Expire
    /// \* Outbox.java expire/release: a submission whose settlement will never come stops counting as in flight;
    /// \* WARNINGS: unlanded marks dirty. The bound exceeds applyTimeout, so the engine no longer holds the tx.
    /// Expire(n) ==
    ///   /\ fsm[n] = "Active" /\ MUT # "noexpire"
    ///   /\ ~Suspended(n)      \* Reconcile.run calls expire only after its isSuspended return
    ///   /\ redo[n] = {}       \* a draft held for resubmission is in the outbox, not in `submitted`
    ///   /\ LET eW == wInfl[n] /\ TxOf(n, "W") = {}
    ///          eG == gInfl[n] /\ TxOf(n, "G") = {}
    ///      IN /\ eW \/ eG
    ///         /\ Apply(n, warned[n], rows[n], dirty[n] \/ eW, wInfl[n] /\ ~eW, gInfl[n] /\ ~eG, gIntent[n], FALSE,
    ///                  flushQ[n], shown, held[n], lnd[n], view[n])
    ///   /\ UNCHANGED <<nvars, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, fsm, inc, view, fired, net,
    ///                  settles, condBudget, faultBudget, redo>>
    /// ```
    static ClusterModel expire(ClusterModel m, Ctx ctx) {
        var bound = ctx.settings().submissionExpiry() * 1_000_000L;

        m.submitted.entries()
                   .stream()
                   .filter(entry -> ctx.monoNs() - entry.getValue()
                                                        .atMono() >= bound)
                   .forEach(entry -> release(m,
                                             ctx,
                                             entry.getKey(),
                                             entry.getValue()));

        return m;
    }

    private static ClusterModel release(ClusterModel m, Ctx ctx, String correlation, Submitted submission) {
        m.submitted = m.submitted.remove(correlation);
        submission.drafts().forEach(draft -> dropPending(m, draft));
        submission.drafts().forEach(draft -> Blueprints.releaseUnsent(m, draft));
        submission.drafts().forEach(draft -> awaitEvents(m, draft));
        submission.drafts().forEach(draft -> Warnings.unlanded(m, draft));
        // The departure may still commit: its slot is free all the same, because its read witnesses keep a second one from committing too.
        submission.drafts().forEach(draft -> Suspicions.release(m, draft));
        metric(ctx, submission, "lost");

        return m;
    }

    // -- settlement (CI-14, 5.7.2, 6.2) ----------------------------------------------------------------------------
    /// The outcome of a submission. A settlement of another incarnation never reaches here (the FSM drops it, R-3.1.3).
    // FER (degrade forward): a settlement for a correlation that is not in `submitted` (expired by `expire`, or from a model replaced by a
    // Rebuild) is dropped and counted. Guarantee: nothing is applied twice and the loss is visible. Mechanism: the `settled_unknown` metric;
    // the submission's pending entries were already released and its intent is re-derived level-triggered from the mirror.
    /// ```tla Fsm2Leader:Settle
    /// \* WriteSettled of this incarnation: Outbox.java. W accepted (code): rule E notifies from the committed pair, a deposed
    /// \* writer included (Warnings.accepted, Warnings.notified until ruling B; mutant "nodeposed": a writer that is not the committed leader emits
    /// \* nothing; mutant "noruleE": no notification at all), and the mirror takes the mutations; the landed prefix (ld) is the
    /// \* tx's covered count, always 0 (nothing is held in any mode); refused: the refusal's values re-index the mirror,
    /// \* m.leader := refusal leader, unlanded marks
    /// \* dirty (Outbox.java; Warnings.java); failed: re-drafted by the next reconcile.
    /// \* #3203 (STAMP # "off"): rule E reads the replacement rows the writer's mirror does not hold at a newer revision (Kept,
    /// \* Warnings.superseded at 34c4517a15); each emitted transition goes through this node's sink (Passes, EffectTranslator.ordered at 34c4517a15), and a
    /// \* delivered one becomes the operator view's entry for the row; "cand" (ruling B): rule E emits nothing here, the committed
    /// \* put published the transition at KvApply. PUTFIRST: a late accepted settlement waits for the mirror.
    /// Settle(s) ==
    ///   /\ s \in settles /\ fsm[s.node] = "Active" /\ s.inc = inc[s.node]
    ///   /\ (PUTFIRST /\ s.kind = "W" /\ s.out = "acc")
    ///          => \A x \in DOMAIN s.wrep : kv[x].rv > s.wrep[x].rv => rows[s.node][x].rv > s.wrep[x].rv
    ///   /\ LET n == s.node
    ///          isW == s.kind = "W"
    ///          ref == s.out = "ref"
    ///          dep == ref /\ s.lv[1] # n                   \* routeRefusal: the refusal names another node, nothing is resubmitted
    ///          stale == ref /\ ~dep /\ s.lv # s.tx.lv     \* routeRefusal: names this node under a new witness, resubmit unchanged
    ///          r == IF isW /\ s.out = "acc" THEN Mirror(rows[n], s.wrep)
    ///               ELSE IF isW /\ ref THEN Mirror(rows[n], s.seen)
    ///               ELSE rows[n]
    ///          d == IF isW /\ ref /\ ~dep /\ ~stale THEN TRUE ELSE dirty[n]   \* rederive -> Warnings.unlanded marks dirty
    ///          ld == IF isW /\ s.out = "acc" THEN s.cov ELSE lnd[n]          \* Warnings.committed: landed := covered
    ///          v == IF ref THEN s.lv ELSE view[n]
    ///          emits == isW /\ s.out = "acc" /\ MODE = "code" /\ MUT # "noruleE" /\ (MUT # "nodeposed" \/ kvLeader = n) /\ ~CommitPub
    ///          kept == Kept(n, s.wrep)
    ///          tr == IF emits THEN Tr(s.tx.wexp, kept) ELSE {}
    ///          dl == IF STAMP = "off" THEN {} ELSE {x \in tr : Passes(n, x, kept[x])}   \* delivered by this node's sink
    ///      IN /\ settles' = settles \ {s}
    ///         /\ view' = [view EXCEPT ![n] = v]
    ///         /\ redo' = [redo EXCEPT ![n] = IF stale THEN redo[n] \cup {s.tx} ELSE redo[n]]
    ///         /\ notes' = IF emits THEN Emit(notes, s.c, s.tx.wexp, kept) ELSE notes
    ///         /\ newest' = [newest EXCEPT ![n] = [x \in Subjects |-> IF x \in tr THEN Max(newest[n][x], Stamp(kept[x]))
    ///                                                               ELSE newest[n][x]]]
    ///         /\ opv' = View(dl, kept)
    ///         /\ Apply(n, warned[n], r, d, IF isW THEN stale ELSE wInfl[n], IF isW THEN gInfl[n] ELSE stale,
    ///                  gIntent[n], FALSE, flushQ[n] \/ stale,
    ///                  shown, held[n], ld, v)
    ///   /\ UNCHANGED <<trans, ncommit, kvW, pend, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, fsm, inc, fired, net,
    ///                  condBudget, faultBudget>>
    /// ```
    ///
    /// ```tla Fsm2Leader:DropSettle
    /// \* A settlement of another incarnation is dropped (ClusterFsm.java; Outbox.java).
    /// DropSettle(s) ==
    ///   /\ s \in settles /\ (fsm[s.node] = "Dormant" \/ s.inc # inc[s.node])
    ///   /\ settles' = settles \ {s}
    ///   /\ UNCHANGED <<nvars, closedOff, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, shown, fsm, inc, view,
    ///                  warned, rows, dirty, flushQ, wInfl, gInfl, gIntent, fired, net, condBudget, faultBudget, held, lnd,
    ///                  redo>>
    /// ```
    static ClusterModel settle(ClusterModel m, Ctx ctx, ClusterInput.WriteSettled settled) {
        return m.submitted.get(settled.correlationId())
                          .fold(() -> unknownSettlement(m, ctx),
                                submission -> settleKnown(m, ctx, submission, settled));
    }

    private static ClusterModel unknownSettlement(ClusterModel m, Ctx ctx) {
        ctx.metric("aether_deployment_fsm_submissions_total",
                   Map.of("fsm", "cluster", "kind", "any", "outcome", "settled_unknown"));

        return m;
    }

    private static ClusterModel settleKnown(ClusterModel m,
                                            Ctx ctx,
                                            Submitted submission,
                                            ClusterInput.WriteSettled settled) {
        m.submitted = m.submitted.remove(settled.correlationId());

        return switch (settled.settlement()) {
            case Settlement.Accepted _ -> accepted(m, ctx, submission);
            case Settlement.Refused refused -> refused(m, ctx, submission, refused);
            case Settlement.Failed failed -> failed(m, ctx, submission, failed);
        };
    }

    private static ClusterModel accepted(ClusterModel m, Ctx ctx, Submitted submission) {
        for (var draft : submission.drafts()) {
            Warnings.accepted(m, ctx, draft);
            draft.onAccepted().forEach(ctx::route);
            ctx.metric("aether_deployment_fsm_submissions_total",
                       Map.of("fsm",
                              "cluster",
                              "kind",
                              draft.kind().name(),
                              "outcome",
                              "accepted"));
        }

        return m;
    }

    /// 5.7.2: re-read, then re-derive. Deposed (the committed leader is another node): suspend, nothing is
    /// resubmitted. Own witness stale (the committed value moved but still names this node): take the new witness and
    /// resubmit unchanged, unbudgeted (requeued as [Provenance#WITNESS_STALE], counted `resubmitted_witness_stale` by
    /// [#submitOne], C-4152-1), except a failure departure ([#resubmitStale]). Otherwise re-derive per pair: pairs whose keys moved are split out, the rest are
    /// resubmitted at once, at most [#GOAL_RESUBMISSIONS] times per pair intent, then the tick.
    private static ClusterModel refused(ClusterModel m, Ctx ctx, Submitted submission, Settlement.Refused refused) {
        var mirrorBefore = mirrorFingerprint(m, refused);

        Communities.closeWindows(m, ctx, submission.drafts());
        reindex(m, ctx, refused);
        m.leader = refused.leader();

        return routeRefusal(m, ctx, submission, refused, !mirrorBefore.equals(mirrorFingerprint(m, refused)));
    }

    /// The refusal carries the values the applier saw: the ones the mirror lags behind are indexed again. A blueprint attempt the mirror learns here
    /// has had no put notification, so it is noted for [Routes#classify] (#3864). The blueprints come last: whether one may own its slices is read
    /// from the targets.
    private static ClusterModel reindex(ClusterModel m, Ctx ctx, Settlement.Refused refused) {
        refused.values()
               .entrySet()
               .stream()
               .filter(entry -> !mirrored(m,
                                          entry.getKey()).equals(entry.getValue()))
               .sorted(Comparator.comparing(entry -> entry.getKey() instanceof AetherKey.AppBlueprintKey))
               .forEach(entry -> entry.getValue()
                                      .fold(() -> Indexer.indexRemove(m,
                                                                      ctx,
                                                                      entry.getKey()),
                                            present -> indexRefused(m,
                                                                    ctx,
                                                                    entry.getKey(),
                                                                    present)));

        return m;
    }

    private static ClusterModel indexRefused(ClusterModel m, Ctx ctx, AetherKey key, AetherValue value) {
        if (key instanceof AetherKey.AppBlueprintKey k && value instanceof AppBlueprintValue blueprint) {
            noteUnnotified(m, k.blueprintId(), blueprint);
        }

        return Indexer.indexPut(m, ctx, key, value);
    }

    private static ClusterModel noteUnnotified(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        if (m.blueprints.get(id).filter(before -> before.attemptId()
                                                        .equals(value.attemptId())).isEmpty()) {
            m.unnotifiedAttempts = m.unnotifiedAttempts.put(id, value.attemptId());
        }

        return m;
    }

    /// R-5.7.2: deposed, own witness stale, or the values moved.
    private static ClusterModel routeRefusal(ClusterModel m,
                                             Ctx ctx,
                                             Submitted submission,
                                             Settlement.Refused refused,
                                             boolean corrected) {
        // BER-free design-out: a deposed leader submits nothing more; the new leader derives the same intents from the mirror (R-5.7.2).
        if (!namesSelf(ctx, refused.leader())) {
            metric(ctx, submission, "refused_deposed");
            submission.drafts().forEach(draft -> dropPending(m, draft));
            submission.drafts().forEach(draft -> Suspicions.release(m, draft));

            return m;
        }

        if (!refused.leader().equals(Option.some(submission.leader()))) {
            metric(ctx, submission, "refused_witness_stale");
            submission.drafts().forEach(draft -> resubmitStale(m, draft));

            return m;
        }

        metric(ctx,
               submission,
               corrected
               ? "refused_mirror_lag"
               : "refused_version");
        submission.drafts().forEach(draft -> rederive(m, ctx, draft));

        return m;
    }

    /// A failure departure is not submitted again: the reports it was counted from may be withdrawn or expired by now, so it only
    /// gives its slot back and the leader's next own report derives it again. Every other draft is requeued unchanged.
    private static ClusterModel resubmitStale(ClusterModel m, TxDraft draft) {
        return Suspicions.isDeparture(draft)
               ? Suspicions.release(m, draft)
               : direct(m, draft.withProvenance(Provenance.WITNESS_STALE));
    }

    private static List<Option<AetherValue>> mirrorFingerprint(ClusterModel m, Settlement.Refused refused) {
        return refused.values()
                      .keySet()
                      .stream()
                      .map(key -> mirrored(m, key))
                      .toList();
    }

    /// What the model currently believes the value of `key` is.
    static Option<AetherValue> mirrored(ClusterModel m, AetherKey key) {
        return switch (key) {
            case AetherKey.SliceDesiredKey k -> m.desired.get(SlicePair.slicePair(k.nodeId(), k.artifact())).map(v -> (AetherValue) v);
            case AetherKey.SliceObservedKey k -> m.observed.get(SlicePair.slicePair(k.nodeId(), k.artifact())).map(v -> (AetherValue) v);
            case ArtifactJudgmentKey k -> m.judgments.get(k.artifact()).map(v -> (AetherValue) v);
            case AetherKey.NodeDepartureKey k -> m.records.get(k.nodeId()).map(v -> (AetherValue) v);
            case AetherKey.DirectiveReceiptKey k -> m.receipts.get(k.nodeId()).map(v -> (AetherValue) v);
            case AetherKey.AppBlueprintKey k -> m.blueprints.get(k.blueprintId()).map(v -> (AetherValue) v);
            case AetherKey.NodeRoutesKey k -> m.routes.get(SlicePair.slicePair(k.nodeId(), k.artifact())).map(v -> (AetherValue) v);
            case AetherKey.SliceTargetKey k -> m.targets.get(k.artifactBase()).map(v -> (AetherValue) v);
            case AetherKey.DeploymentApplyKey k -> m.applies.get(k.application()).map(v -> (AetherValue) v);
            case AetherKey.DeploymentOutcomeKey k -> m.outcomes.get(k.blueprintId()).map(v -> (AetherValue) v);
            case AetherKey.ActivationDirectiveKey k -> m.directives.get(k.nodeId()).map(v -> (AetherValue) v);
            case AetherKey.CommunityKey k -> m.communities.get(k.communityId()).map(v -> (AetherValue) v);
            case AetherKey.SchemaVersionKey k -> m.schemas.get(k.datasourceName()).map(v -> (AetherValue) v);
            case AetherKey.DeclaredRouteKey k -> m.declaredRoutes.get(k).map(v -> (AetherValue) v);
            case AetherKey.TopicSubscriptionKey k -> m.topicRows.get(k);
            case AetherKey.TopicPublisherKey k -> m.topicRows.get(k);
            case AetherKey.FsmWarningKey k -> m.warningRows.get(k).map(v -> (AetherValue) v);
            case AetherKey.NodeRecordKey k -> m.membership.committed(k.nodeId()).map(v -> (AetherValue) v);
            case AetherKey.RingStateKey k -> m.membership.committedRing(k).map(v -> (AetherValue) v);
            case AetherKey.AdmissionEpochKey _ -> m.highWater.map(v -> (AetherValue) v);
            default -> Option.none();
        };
    }

    private static boolean namesSelf(Ctx ctx, Option<LeaderValue> leader) {
        return leader.map(value -> value.leader()
                                        .equals(ctx.self()))
                     .or(false);
    }

    private static Ctx metric(Ctx ctx, Submitted submission, String outcome) {
        submission.drafts()
                  .forEach(draft -> ctx.metric("aether_deployment_fsm_submissions_total",
                                               Map.of("fsm",
                                                      "cluster",
                                                      "kind",
                                                      draft.kind().name(),
                                                      "outcome",
                                                      outcome)));

        return ctx;
    }

    private static ClusterModel dropPending(ClusterModel m, TxDraft draft) {
        draft.pairs().forEach(pair -> releaseUnwritten(m, pair));

        return m;
    }

    /// Whether any mutation of `draft` expects a value other than the one the mirror holds now.
    static boolean moved(ClusterModel m, TxDraft draft) {
        return draft.mutations()
                    .stream()
                    .anyMatch(mutation -> !mutation.expected()
                                                   .equals(mirrored(m,
                                                                    mutation.key()))) || draft.guards()
                                                                                              .stream()
                                                                                              .anyMatch(guard -> !guard.expected()
                                                                                                                       .equals(mirrored(m,
                                                                                                                                        guard.key()).map(v -> (Object) v)));
    }

    private static ClusterModel rederive(ClusterModel m, Ctx ctx, TxDraft draft) {
        return switch (draft.kind()) {
            case DEPARTURE, INFERRED_DEPARTURE, ADMISSION -> DepartureFlow.refused(m, ctx, draft);
            case CLEANUP -> DepartureFlow.cleanupRefused(m, ctx, draft);
            case DIRECTIVE_REMOVAL -> rederiveDirectiveRemoval(m, draft);
            case BLUEPRINT_REMOVAL -> rederiveRemoval(m, ctx, draft);
            // 6.2: a refused target batch is not resubmitted at once; the awaited-target sweep (reconcile step 1) re-sends it after its bound.
            case TARGETS -> m;
            // CF-8: an orphan-target removal is derived again by the reconcile scan two ticks later (`Orphans.runTargets`).
            case ORPHAN_TARGET -> m;
            // CF-8 (V2771b): a refused stale-mark removal is derived again by the next tick's sweep (`Outcomes.sweep`), from the mirror's current judgment.
            case STALE_MARK -> m;
            // #1337 parity: a refused stale topic-row removal is derived again by the next pass's sweep (`DepartureFlow.sweepStaleRows`).
            case STALE_TOPIC_ROW -> m;
            // #3389: a refused routes batch is not resubmitted; the reconcile's `Routes.sweep` derives the difference between the blueprint and the
            // mirror the refusal corrected, so a draft lost with a leader term or dropped by a suspension is covered by the same step.
            case ROUTES -> m;
            // #2834: the next flush drafts the difference between the family sets and the mirror the refusal corrected.
            case WARNINGS -> Warnings.unlanded(m, draft);
            case DIRECTIVE -> rederiveAssignment(m, ctx, draft);
            // Lane L5a: a refused record CAS is not resubmitted. The record moved; its put re-projected the slice, and the step's next input
            // derives the write again from what the KV now holds (an expected value is never re-derived from the refused draft).
            // A refused unplanned departure gives its slot back.
            case MEMBERSHIP -> Suspicions.release(m, draft);
            default -> rederiveByPair(m, ctx, draft);
        };
    }

    /// R-CF.17 parity: a refused WORKER assignment is counted per worker (`Directory.assignmentRefused`). One that gave up on a worker is
    /// not resubmitted (LEGACY does not retry past its bound); the reconcile re-derives the other workers' pending joins.
    private static ClusterModel rederiveAssignment(ClusterModel m, Ctx ctx, TxDraft draft) {
        return Directory.assignmentRefused(m, ctx, draft).isEmpty()
               ? rederiveByPair(m, ctx, draft)
               : Reconcile.request(m, ctx);
    }

    /// 5.7.2 / NT-122: the pairs of a refused goal transaction are split by whether their keys moved. The ones that
    /// did not are resubmitted at once (in this same step), up to the bound; the ones that did are re-derived by the
    /// next reconcile. A single-purpose draft is resubmitted if nothing it expects moved, else dropped.
    /// A refused blueprint removal is kept and decided anew by the next reconcile ([#refreshedRemoval]): no other step derives it again,
    /// because the blueprint is already unindexed.
    private static ClusterModel rederiveRemoval(ClusterModel m, Ctx ctx, TxDraft draft) {
        return Reconcile.request(awaitEvents(m, draft), ctx);
    }

    /// A parked removal is derived again from the mirror: a blueprint removal only for the keys no published blueprint declares, a directive
    /// removal (R-4.3.3) only while the node stays departed with no directive.
    private static Option<TxDraft> refreshed(ClusterModel m, TxDraft draft) {
        return draft.kind() == SubmitKind.DIRECTIVE_REMOVAL
               ? Directory.refreshedRemoval(m, draft)
               : refreshedRemoval(m, draft);
    }

    /// A blueprint removal is decided anew, key by key ([#stillWanted]), because the blueprint can have been published again since the delete.
    /// Nothing else derives it: the deleted blueprint is already unindexed. It witnesses the blueprint key as the mirror holds it now, the value
    /// this decision is made on: absent, or a blueprint that does not declare the keys (a registration, a republish without the slice). A
    /// refusal corrects the mirror, so the next decision drops the keys the blueprint declares, and is refused again only if the key moved again.
    private static Option<TxDraft> refreshedRemoval(ClusterModel m, TxDraft draft) {
        var current = draft.mutations().stream().flatMap(mutation -> stillWanted(m, mutation).stream()).toList();

        return current.isEmpty()
               ? Option.none()
               : Option.some(new TxDraft(draft.kind(),
                                         current.getFirst().key(),
                                         current,
                                         draft.guards().stream().map(guard -> witnessNow(m, guard.key())).toList(),
                                         Set.of(),
                                         draft.node(),
                                         draft.attempt() + 1,
                                         List.of()));
    }

    private static KVCommand.ReadWitness<AetherKey> witnessNow(ClusterModel m, AetherKey key) {
        return new KVCommand.ReadWitness<>(key, mirrored(m, key).map(value -> (Object) value));
    }

    /// The removal of one key, if it still stands: the key is present and no published blueprint declares it. A target or an apply record is
    /// removed only at the value the delete saw: a different one has a newer writer. An apply record that moved is a newer publish's; a target
    /// that moved and has no owner left is taken by `Orphans.runTargets`. A judgment is written by this FSM alone and nothing else removes it
    /// once its blueprint is gone, so it goes at the value it has now.
    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> stillWanted(ClusterModel m,
                                                                                  KVCommand.Mutation<AetherKey, AetherValue> removal) {
        return mirrored(m,
                        removal.key()).filter(_ -> !declared(m,
                                                             removal.key()))
                       .filter(value -> removal.key() instanceof ArtifactJudgmentKey || removal.expected()
                                                                                               .equals(Option.some(value)))
                       .map(value -> new KVCommand.Mutation<>(removal.key(),
                                                              Option.some(value),
                                                              Option.none()));
    }

    /// Whether a published blueprint declares what `key` holds: the claimant of the target's base, the blueprint the apply record names, or the
    /// claimant of the judged artifact's base if it declares that very version.
    private static boolean declared(ClusterModel m, AetherKey key) {
        return switch (key) {
            case AetherKey.SliceTargetKey k -> Blueprints.claimant(m, k.artifactBase()).filter(owner -> deploys(m, owner)).isPresent();
            case AetherKey.DeploymentApplyKey k -> m.applies.get(k.application()).filter(apply -> deploys(m,
                                                                                                          apply.blueprintId())).isPresent();
            case ArtifactJudgmentKey k -> Blueprints.claimant(m,
                                                              k.artifact().base()).filter(owner -> deploys(m, owner)).filter(owner -> Idx.members(m.blueprintsByArtifact,
                                                                                                                                                  k.artifact())
                                                                                                                                         .contains(owner)).isPresent();
            default -> false;
        };
    }

    /// A blueprint that is only registered deploys nothing, so it keeps nothing of a deleted one.
    private static boolean deploys(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .filter(value -> !value.registerOnly())
                           .isPresent();
    }

    /// An intent no sweep derives again (a blueprint removal, the event-only judgment operations) is kept when its write is lost,
    /// failed or refused, and sent again by the next reconcile (`replayAwaiting`).
    private static ClusterModel awaitEvents(ClusterModel m, TxDraft draft) {
        if (isParkedRemoval(draft)) {
            m.parked = Stream.concat(m.parked.stream(), Stream.of(draft)).toList();
        }

        judgedArtifact(draft).onPresent(artifact -> parkOps(m, artifact, draft));

        return m;
    }

    private static ClusterModel parkOps(ClusterModel m, Artifact artifact, TxDraft draft) {
        m.parkedOps = Stream.concat(m.parkedOps.stream(),
                                    draft.eventOps().stream().map(op -> Map.entry(artifact, op)))
                            .toList();

        return m;
    }

    /// The artifact whose judgment the draft writes: named by the draft's key, or, for a resubmitted remainder whose key is its first pair's
    /// desired key, by the judgment mutation it carries along.
    private static Option<Artifact> judgedArtifact(TxDraft draft) {
        return Option.from(Stream.concat(Stream.of(draft.key()),
                                         draft.mutations().stream().map(mutation -> mutation.key()))
                                 .filter(ArtifactJudgmentKey.class::isInstance)
                                 .map(key -> ((ArtifactJudgmentKey) key).artifact())
                                 .findFirst());
    }

    /// Step 1 of the reconcile: what was kept (`awaitEvents`, `park`) goes into this drain's intents.
    static ClusterModel replayAwaiting(ClusterModel m) {
        m.parked.forEach(draft -> refreshed(m, draft).onPresent(refreshed -> Outbox.direct(m, refreshed)));
        m.parked = List.of();
        m.parkedOps.forEach(entry -> Outbox.artifact(m,
                                                     entry.getKey(),
                                                     intent -> intent.withOp(entry.getValue())));
        m.parkedOps = List.of();

        return m;
    }

    private static ClusterModel rederiveByPair(ClusterModel m, Ctx ctx, TxDraft draft) {
        var limit = draft.kind() == SubmitKind.ROLLBACK
                    ? ROLLBACK_RESUBMISSIONS
                    : GOAL_RESUBMISSIONS;

        return draft.pairs()
                    .isEmpty()
               ? rederiveWhole(m, ctx, draft, limit)
               : rederiveSplit(m, ctx, draft, splitByMovement(m, draft, limit), limit);
    }

    /// The mutations of a refused transaction sorted by whether their pair's keys moved: the ones that did not (`stay`, with their
    /// guards and pairs) are resubmitted, the shared ones ride along, the moved ones are left to the next reconcile.
    record PairSplit(List<KVCommand.Mutation<AetherKey, AetherValue>> stay,
                     List<KVCommand.ReadWitness<AetherKey>> stayGuards,
                     Set<SlicePair> stayPairs,
                     List<KVCommand.Mutation<AetherKey, AetherValue>> shared,
                     boolean movedAny) {}

    private static PairSplit splitByMovement(ClusterModel m, TxDraft draft, int limit) {
        var stay = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();
        var stayGuards = new ArrayList<KVCommand.ReadWitness<AetherKey>>();
        var stayPairs = new HashSet<SlicePair>();
        var shared = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();
        var movedAny = false;

        for (var mutation : draft.mutations()) {
            var pairs = draft.pairs().stream().filter(pair -> pair.desiredKey()
                                                                  .equals(mutation.key())).toList();

            if (pairs.isEmpty()) {
                shared.add(mutation);
                continue;
            }

            var pair = pairs.getFirst();
            var guards = pairGuards(draft, pair);
            var pairMoved = pairMoved(m, mutation, guards);
            // FER: a pair past the resubmission bound is released and re-derived by the next reconcile (6.2); one that moved is re-derived by it.
            if (pairMoved || draft.attempt() >= limit) {
                releaseUnwritten(m, pair);
                movedAny = movedAny || pairMoved;
                continue;
            }

            stay.add(mutation);
            stayPairs.add(pair);
            stayGuards.addAll(guards);
        }

        return new PairSplit(stay,
                             stayGuards.stream().distinct().toList(),
                             stayPairs,
                             shared,
                             movedAny);
    }

    /// The witnesses of `draft` that concern `pair`: its observed guard and, for a goal that loads, every witness its gate derived (#3389, #3836:
    /// the target row, the owner's blueprint, the declared rows). The list is derived by [Routes#goalWitnesses] over what the draft recorded, the
    /// function that derived it, so a pair resubmitted after a refusal keeps every kind and a goal never commits without the witnesses it was
    /// derived under. An UNLOADED pair recorded none of them, so it keeps none.
    private static List<KVCommand.ReadWitness<AetherKey>> pairGuards(TxDraft draft, SlicePair pair) {
        var gate = Routes.goalWitnesses(recorded(draft),
                                        pair.artifact())
                         .stream()
                         .map(KVCommand.ReadWitness::key)
                         .collect(Collectors.toSet());

        return draft.guards()
                    .stream()
                    .filter(guard -> guard.key()
                                          .equals(pair.observedKey()) || gate.contains(guard.key()))
                    .toList();
    }

    /// What `draft` witnessed, as a reading of the mirror: the value a witness expects, and nothing for a key it does not carry.
    private static Function<AetherKey, Option<AetherValue>> recorded(TxDraft draft) {
        return key -> Option.from(draft.guards().stream().filter(guard -> guard.key()
                                                                               .equals(key)).findFirst()).flatMap(guard -> guard.expected()
                                                                                                                                .map(AetherValue.class::cast));
    }

    private static boolean pairMoved(ClusterModel m,
                                     KVCommand.Mutation<AetherKey, AetherValue> mutation,
                                     List<KVCommand.ReadWitness<AetherKey>> guards) {
        return ! mutation.expected()
                         .equals(mirrored(m,
                                          mutation.key())) || guards.stream()
                                                                    .anyMatch(g -> !g.expected()
                                                                                     .equals(mirrored(m,
                                                                                                      g.key()).map(v -> (Object) v)));
    }

    /// R-4.3.3 refused: derived again from the mirror at once, at most [#GOAL_RESUBMISSIONS] times, then parked for the next reconcile (6.2:
    /// "re-read; stop if the record moved; 5, then the tick").
    // FER: past the bound the removal is parked, not dropped. Guarantee: the record of a terminated id is removed as soon as the applier accepts
    // a removal built from the then-current rows; mechanism: `awaitEvents` keeps it and `replayAwaiting` derives it again at the next reconcile.
    private static ClusterModel rederiveDirectiveRemoval(ClusterModel m, TxDraft draft) {
        if (draft.attempt() >= GOAL_RESUBMISSIONS) {
            return awaitEvents(m, draft);
        }

        return Directory.refreshedRemoval(m, draft).fold(() -> m, refreshed -> Outbox.direct(m, refreshed));
    }

    private static ClusterModel rederiveSplit(ClusterModel m, Ctx ctx, TxDraft draft, PairSplit split, int limit) {
        if (split.shared().stream().anyMatch(mutation -> mutatedElsewhere(m, mutation))) {
            split.stayPairs().forEach(pair -> Indexer.clearPending(m, pair));

            return Reconcile.request(awaitEvents(m, draft), ctx);
        }

        resubmitRemainder(m, draft, split, limit);

        return split.movedAny()
               ? Reconcile.request(m, ctx)
               : m;
    }

    private static ClusterModel resubmitRemainder(ClusterModel m, TxDraft draft, PairSplit split, int limit) {
        return split.stayPairs()
                    .isEmpty()
               ? resubmitSharedOnly(m, draft, split, limit)
               : resubmitStaying(m, draft, split);
    }

    /// Every pair of the transaction moved but its shared mutations (the artifact's judgment) did not. No reconcile step derives an
    /// event-only operation again (a cleared exclusion, a reset retry count), so they are resubmitted on their own.
    private static ClusterModel resubmitSharedOnly(ClusterModel m, TxDraft draft, PairSplit split, int limit) {
        if (split.shared().isEmpty()) {
            return m;
        }

        return draft.attempt() >= limit
               ? awaitEvents(m, draft)
               : Outbox.direct(m,
                               new TxDraft(draft.kind(),
                                           split.shared().getFirst().key(),
                                           split.shared(),
                                           List.of(),
                                           Set.of(),
                                           draft.node(),
                                           draft.attempt() + 1,
                                           List.of(),
                                           draft.eventOps()));
    }

    private static ClusterModel resubmitStaying(ClusterModel m, TxDraft draft, PairSplit split) {
        var rest = new ArrayList<>(split.stay());

        rest.addAll(split.shared());

        return Outbox.direct(m,
                             new TxDraft(draft.kind(),
                                         rest.getFirst().key(),
                                         rest,
                                         split.stayGuards(),
                                         split.stayPairs(),
                                         draft.node(),
                                         draft.attempt() + 1,
                                         stillStarted(draft, split.stayPairs()),
                                         draft.eventOps()));
    }

    /// The events to route on acceptance that still concern a pair of the resubmitted transaction.
    private static List<RoutedEvent> stillStarted(TxDraft draft, Set<SlicePair> pairs) {
        return draft.onAccepted()
                    .stream()
                    .filter(event -> !(event instanceof RoutedEvent.DeploymentStarted started) || pairs.contains(SlicePair.slicePair(started.node(),
                                                                                                                                     started.artifact())))
                    .toList();
    }

    private static boolean mutatedElsewhere(ClusterModel m, KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        return ! mutation.expected()
                         .equals(mirrored(m,
                                          mutation.key()));
    }

    // FER (degrade forward): a single-purpose draft refused past its bound is dropped; the next tick's reconcile derives it again from the
    // mirror (spec 6.2 "then wait for the tick"). Guarantee: a bounded number of immediate retries, then one derivation per tick.
    private static ClusterModel rederiveWhole(ClusterModel m, Ctx ctx, TxDraft draft, int limit) {
        if (!moved(m, draft) && draft.attempt() < limit) {
            return Outbox.direct(m, draft.nextAttempt());
        }

        return moved(m, draft)
               ? Reconcile.request(m, ctx)
               : m;
    }

    /// Failed or unattributable (R-4.3.0, 6.2): a goal transaction that failed clears its pending entries (M-3) and the
    /// next reconcile re-derives; a departure stays in `departing` and is re-read by its timer.
    // FER: a failed write is not retried at once; its pending entries are released and the reconcile `retryLater` queues re-derives it.
    private static ClusterModel failed(ClusterModel m, Ctx ctx, Submitted submission, Settlement.Failed failed) {
        metric(ctx, submission, "failed");
        Communities.closeWindows(m, ctx, submission.drafts());
        for (var draft : submission.drafts()) {
            dropPending(m, draft);
            Blueprints.releaseUnsent(m, draft);
            DepartureFlow.failed(m, ctx, draft);
            Suspicions.release(m, draft);
            awaitEvents(m, draft);
        }

        return retryLater(m, ctx);
    }

    /// A failed write is re-derived by a reconcile one `retryBase` later, never at once: a submission that fails fast would
    /// otherwise make the FSM re-derive and resubmit in a hot loop [guess: the spec says "the next reconcile re-derives"].
    private static ClusterModel retryLater(ClusterModel m, Ctx ctx) {
        var timer = TimerId.timerId(TimerId.Kind.RECONCILE, "write-failed");

        return m.timers.contains(timer)
               ? m
               : Lifecycle.schedule(m,
                                    ctx,
                                    timer,
                                    ctx.settings().timing().retryBase());
    }

    record unused() implements Outbox {}
}
