// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.PendingDeparture;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId.Kind;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// Node departure (spec C17, C17s, C17b, C11c, R-4.3.0, R-4.3.3, R-4.3.5): the fenced `NodeDepartureKey` record and what
/// follows it.
///
/// - **C17** (a departure input): one transaction, `Put(DEPARTED(epoch, process, cause))` **expecting the record value it
///   observed** (absent, or ADMITTED), plus the removal of the node's desired keys and route keys. A refusal applies none of
///   them. It never touches an observed key or the directive.
/// - **C17s** (the backstop's inference, step 7): the Put alone, with cause STALE, fenced the same way. It removes nothing.
/// - **C17b** (after a current DEPARTED commits): the removal of the node's observed rows, each at its exact value, and of
///   any desired and route keys still present, guarded on that exact record. A WORKER's directive and its record go with them (#3193,
///   CTO rulings f407aba5dd and 6b6de53d51, as LEGACY at `NodeRemoved`), inferred (STALE) departures included, the record's exact-value
///   removal being the guard (design 12 item 4b); a core's directive, a core's record and the placement key never go.
/// - A DEPARTED record of a node that is **joined** (R-2.11) with the same process is **superseded on read** (R-4.3.0): the node
///   counts, no C17b is built for it, and the ADMITTED rewrite (`ADMITTED(e_d + 1)`, expecting the DEPARTED value) replaces it. The
///   `Rebuild` seed never supersedes (D-4 (ii)).
/// - The epoch is leader-assigned (MQ-4): a departure keeps `epochOf(n)`, an admission writes `max(highWater, epochOf(n)) + 1`.
public sealed interface DepartureFlow {
    // -- C17 / C17s: the fenced record -----------------------------------------------------------------------------
    /// C17: a membership departure input for `node`. The removal clears `joined[n]` whether or not a departure is recorded (R-2.11), and takes the
    /// node out of `inherited` (H-1, round 1 W4): from here on the departure is this leader's own decision, and only a `WorkerJoin` supersedes it.
    /// The guard reads the state before the clearing: a node whose record is superseded (joined, same process) is not departed, so its removal is
    /// recorded like any other. A removal that finds an inferred departure in flight takes it over: that write may still land and record the
    /// departure, and if it is refused or fails, it is resubmitted as this removal instead of being dropped when the node is seen again.
    /// A recorded node whose join was open held a share of its slices ([Placement]); its removal frees that share, so it requests the pass that places
    /// it (#4509). No pass runs here: a pass removes only nodes that still count, and a recorded one does not.
    static ClusterModel onDeparture(ClusterModel m, Ctx ctx, NodeId node, DepartureCause cause) {
        var recorded = m.departed.contains(node) || m.departing.containsKey(node);
        var joinOpen = Liveness.isPending(m, node);

        Joins.clearJoined(m, node);
        m.inherited = m.inherited.remove(node);
        if (!recorded) {
            return depart(m, ctx, node, cause, false);
        }

        takeOverInferred(m, ctx, node, cause);

        return joinOpen
               ? Reconcile.request(m, ctx)
               : m;
    }

    private static ClusterModel takeOverInferred(ClusterModel m, Ctx ctx, NodeId node, DepartureCause cause) {
        return m.departing.get(node)
                          .filter(PendingDeparture::inferred)
                          .map(pending -> takeOver(m, ctx, node, cause, pending))
                          .or(m);
    }

    private static ClusterModel takeOver(ClusterModel m,
                                         Ctx ctx,
                                         NodeId node,
                                         DepartureCause cause,
                                         PendingDeparture pending) {
        m.departing = m.departing.put(node, pending.asRemoval(cause));

        return Holds.take(m, ctx, node, Option.some(cause));
    }

    /// A committed membership record. One that says `node` departed is also a removal input for it. The removal runs before the record is
    /// indexed, because its guard asks whether the node was departed before this record: once the record is indexed, a node whose
    /// re-admission is in flight reads as departed, and its removal would be recorded only when that admission lands (`admitted`), not now.
    static ClusterModel onNodeRecordPut(ClusterModel m, Ctx ctx, NodeId node, NodeRecordValue value) {
        var next = MembershipSlice.hasDeparted(value) && isRemovalOwed(m, node)
                   ? onDeparture(m, ctx, node, DepartureCause.NODE_REMOVED)
                   : m;

        return Indexer.indexNodeRecord(next, node, value);
    }

    /// Whether a record that says `node` departed still has something to remove: it is the first that says so, the node still counts (a refusal
    /// can index the record before its put), or something of the node is left. A later phase of a node that departed before has not, once none
    /// of these holds: a worker's DEPARTED row went with its last residue, and a new one would have no remover.
    private static boolean isRemovalOwed(ClusterModel m, NodeId node) {
        return ! m.membership.isDeparted(node) || Rows.counts(m, node) || Lifecycle.hasResidue(m, node);
    }

    /// C17s: the backstop records the departure its class's own signals imply. The submission stands in for the lost removal input, so
    /// it clears `joined[n]` as that input would (R-2.11): the record is not superseded on commit.
    static ClusterModel infer(ClusterModel m, Ctx ctx, NodeId node) {
        Joins.clearJoined(m, node);

        return depart(m, ctx, node, DepartureCause.STALE, true);
    }

    private static ClusterModel depart(ClusterModel m, Ctx ctx, NodeId node, DepartureCause cause, boolean inferred) {
        var expected = m.records.get(node);
        var admission = m.admissions.get(node).or(Admission.UNKNOWN);
        var before = m.departing;

        m.departing = before.put(node,
                                 new PendingDeparture(admission,
                                                      expected,
                                                      Option.some(cause),
                                                      inferred,
                                                      ctx.monoNs(),
                                                      admissionEpochInFlight(m, node)));
        Holds.take(m, ctx, node, Option.some(cause));
        dropGoalsOf(m, node);
        dropPendingJoin(m, ctx, node);
        Directory.policyGone(m, ctx, node);
        Directory.assignmentGone(m, ctx, node);
        if (!inferred) {
            Absence.clear(m, node);
        }

        Outbox.direct(m, departureDraft(m, ctx, node, admission, expected, cause, inferred, 0));

        return Edge.entered(before, m.departing, node).fold(() -> Reconcile.request(m, ctx),
                                                            edge -> edge.request(m, ctx));
    }

    /// A leaving node's pending join is dropped; one reported unmatched is closed with the reason subject-gone (D.6 row 13).
    private static ClusterModel dropPendingJoin(ClusterModel m, Ctx ctx, NodeId node) {
        m.pendingJoins = m.pendingJoins.remove(node);

        return Warnings.raise(m,
                              Recoveries.JOIN_MATCHED,
                              node.id(),
                              Warnings.SINGLE,
                              Warnings.SINGLE,
                              Recoveries.gone(node.id(), "the node departed and its pending join was dropped"));
    }

    /// The pairs of a node that is leaving get no new goals.
    private static ClusterModel dropGoalsOf(ClusterModel m, NodeId node) {
        Idx.members(m.pendingByNode, node)
           .toList()
           .forEach(artifact -> dropGoal(m,
                                         SlicePair.slicePair(node, artifact)));
        m.artifactIntents.values()
                         .stream()
                         .flatMap(intent -> intent.goals()
                                                  .stream())
                         .filter(goal -> goal.pair()
                                             .node()
                                             .equals(node))
                         .forEach(goal -> Indexer.clearPending(m,
                                                               goal.pair()));
        m.artifactIntents.entries()
                         .forEach(entry -> Outbox.artifact(m,
                                                           entry.getKey(),
                                                           intent -> intent.withoutGoalsOf(node)));

        return m;
    }

    private static ClusterModel dropGoal(ClusterModel m, SlicePair pair) {
        Indexer.clearPending(m, pair);
        m.goalIntents = m.goalIntents.remove(pair);

        return m;
    }

    /// The one place that decides the token of a DEPARTED record: the token of `expected`, the record this draft was read against, when it is
    /// known, else that of `own`, the leader's own admission. A departure ends the incarnation the record names, and the leader may hold the
    /// token of a process that was never admitted (a worker J8 refused, C-4226-DEPTOKEN). A token read for an earlier draft never reaches a
    /// newer admission's record (#4226 I-EPOCH).
    private static TxDraft departureDraft(ClusterModel m,
                                          Ctx ctx,
                                          NodeId node,
                                          Admission own,
                                          Option<NodeDepartureValue> expected,
                                          DepartureCause cause,
                                          boolean inferred,
                                          int attempt) {
        var key = new NodeDepartureKey(node);
        var record = new NodeDepartureValue(DepartureState.DEPARTED,
                                            Departures.epochOf(expected),
                                            knownAdmission(own, expected).process(),
                                            Option.some(cause),
                                            ctx.nowMs());
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        mutations.add(new KVCommand.Mutation<>(key,
                                               expected.map(v -> (AetherValue) v),
                                               Option.some((AetherValue) record)));
        if (!inferred) {
            mutations.addAll(desiredRemovals(m, node));
            mutations.addAll(routeRemovals(m, node));
            mutations.addAll(topicRowRemovals(m, node));
        }

        return new TxDraft(inferred
                           ? SubmitKind.INFERRED_DEPARTURE
                           : SubmitKind.DEPARTURE,
                           key,
                           mutations,
                           List.of(),
                           Set.of(),
                           Option.some(node),
                           attempt,
                           List.of());
    }

    static List<KVCommand.Mutation<AetherKey, AetherValue>> desiredRemovals(ClusterModel m, NodeId node) {
        return sorted(Idx.members(m.desiredByNode, node).toList()).stream()
                     .flatMap(artifact -> m.desired.get(SlicePair.slicePair(node, artifact))
                                                   .map(value -> removal(SlicePair.slicePair(node, artifact).desiredKey(),
                                                                         value))
                                                   .stream())
                     .toList();
    }

    static List<KVCommand.Mutation<AetherKey, AetherValue>> routeRemovals(ClusterModel m, NodeId node) {
        return sorted(Idx.members(m.routesByNode, node).toList()).stream()
                     .flatMap(artifact -> m.routes.get(SlicePair.slicePair(node, artifact))
                                                  .map(value -> removal(new NodeRoutesKey(node, artifact),
                                                                        value))
                                                  .stream())
                     .toList();
    }

    /// #1337 (R-CF.15): the node's topic-subscription and topic-publisher rows at their committed values, as legacy's node-removal batch
    /// (`ClusterDeploymentState.topicRowCommandsForNode`) and stale sweep (`StaleEntryCleaner.cleanupStaleTopicRows`) remove them.
    static List<KVCommand.Mutation<AetherKey, AetherValue>> topicRowRemovals(ClusterModel m, NodeId node) {
        return Idx.members(m.topicRowsByNode, node)
                  .toList()
                  .stream()
                  .sorted(Comparator.comparing(AetherKey::asString))
                  .flatMap(key -> m.topicRows.get(key)
                                             .map(value -> removal(key, value))
                                             .stream())
                  .toList();
    }

    private static List<Artifact> sorted(List<Artifact> artifacts) {
        return artifacts.stream()
                        .sorted(Comparator.comparing(Artifact::asString))
                        .toList();
    }

    static KVCommand.Mutation<AetherKey, AetherValue> removal(AetherKey key, AetherValue value) {
        return new KVCommand.Mutation<>(key, Option.some(value), Option.none());
    }

    // -- C11c: the record as notified ------------------------------------------------------------------------------
    static ClusterModel onRecordPut(ClusterModel m, Ctx ctx, NodeId node, NodeDepartureValue value) {
        var previous = m.records.get(node);

        Indexer.indexRecord(m, node, value);
        if (m.departed.contains(node)) {
            Holds.onRecord(m, ctx, node, previous, value);
        }

        resolveInFlight(m, ctx, node);
        if (m.departed.contains(node)) {
            departed(m, ctx, node);
        } else if (value.state() == DepartureState.ADMITTED) {
            admitted(m, ctx, node, previous);
        } else if (Departures.isSuperseded(m, node, value)) {
            admittedRewrite(m, ctx, node);
        }

        Joins.reevaluate(m, ctx, node);

        return Reconcile.request(m, ctx);
    }

    static ClusterModel onRecordRemove(ClusterModel m, Ctx ctx, NodeId node) {
        m.records.get(node).filter(DepartureFlow::isInferred).onPresent(record -> confirmed(m, ctx, node, record));
        Indexer.removeRecord(m, node);
        resolveInFlight(m, ctx, node);
        Joins.reevaluate(m, ctx, node);

        return Reconcile.request(m, ctx);
    }

    /// R-4.3.0, "resolving an in-flight departure": a committed DEPARTED means it landed; an ADMITTED means it is obsolete.
    private static ClusterModel resolveInFlight(ClusterModel m, Ctx ctx, NodeId node) {
        if (m.departing.containsKey(node) && m.records.get(node)
                                                      .map(record -> !isUnchanged(m, node, record) && !admittedAtOrBelow(m,
                                                                                                                         node,
                                                                                                                         record))
                                                      .or(true)) {
            m.departing = m.departing.remove(node);
            Lifecycle.cancel(m, ctx, rereadTimer(node));
        }

        return m;
    }

    private static boolean admittedAtOrBelow(ClusterModel m, NodeId node, NodeDepartureValue record) {
        return record.state() == DepartureState.ADMITTED && m.departing.get(node)
                                                                       .map(pending -> record.epoch() <= pending.epoch())
                                                                       .or(false);
    }

    private static boolean isUnchanged(ClusterModel m, NodeId node, NodeDepartureValue record) {
        return m.departing.get(node)
                          .flatMap(PendingDeparture::expected)
                          .map(record::equals)
                          .or(false);
    }

    /// A current DEPARTED committed: the exclusions of the node end (R-4.2.5). C17b is built by the reconcile this input queues
    /// (step 10), which runs after the notifications of the same transaction (its desired and route removals) were applied to the
    /// mirror, so that C17b is built on what is really there [guess: C11c says "C17b" directly; the reconcile is the same
    /// transition one mailbox item later].
    private static ClusterModel departed(ClusterModel m, Ctx ctx, NodeId node) {
        Absence.clear(m, node);
        Idx.members(m.unresponsiveByNode, node).toList().forEach(artifact -> exclusionGone(m, node, artifact));
        // C17b runs from the reconcile this step queues (step 10): the committed transaction notifies its mutations in
        // order, so the desired and route removals of C17 arrive after the record, and a cleanup built now would expect
        // values that are about to go and be refused as a whole.
        return m;
    }

    /// A departed node's exclusion is cleared now, not at its expiry. D.6 rows 18/19: the reason is subject-gone; the recovery is raised once
    /// the artifact's committed exclusions reach none (`Judgments.exclusionsEnded`), so the C17b removal of the node's rows, which clears
    /// the same exclusion again (`Slices.onObservedRemove`), does not raise a second one.
    private static ClusterModel exclusionGone(ClusterModel m, NodeId node, Artifact artifact) {
        Outbox.artifact(m,
                        artifact,
                        intent -> intent.withOp(new JudgmentOp.ClearUnresponsive(node)));

        return Judgments.exclusionEnding(m,
                                         artifact,
                                         Recoveries.gone(artifact.asString(),
                                                         "node " + node.id() + " departed; its exclusion is cleared"));
    }

    /// An ADMITTED record committed. If it replaced a DEPARTED(STALE), the wrong recording is reversed (C11f, R-2.16). If the node's committed
    /// membership record says it departed, the admission was written before that record and landed after it: the node is removed again.
    private static ClusterModel admitted(ClusterModel m, Ctx ctx, NodeId node, Option<NodeDepartureValue> previous) {
        previous.filter(DepartureFlow::isInferred).onPresent(record -> reversed(m, ctx, node, record));

        return m.membership.isDeparted(node)
               ? onDeparture(m, ctx, node, DepartureCause.NODE_REMOVED)
               : m;
    }

    private static boolean isInferred(NodeDepartureValue record) {
        return record.state() == DepartureState.DEPARTED && record.cause()
                                                                  .map(DepartureCause.STALE::equals)
                                                                  .or(false);
    }

    /// D.6 row 6: an inferred departure (DEPARTED, STALE) whose record is retired (R-2.10) was a real one: `departure-inferred-confirmed`,
    /// same subject. The retirement is also the subject leaving the model, so this one emission is both the success and the subject-gone
    /// close. A reversal (`departure-inferred-reversed`, row 7) closes the other way.
    private static ClusterModel confirmed(ClusterModel m, Ctx ctx, NodeId node, NodeDepartureValue record) {
        ctx.warn(Recoveries.DEPARTURE_INFERRED_CONFIRMED,
                 node.id(),
                 Recoveries.gone(node.id(),
                                 "recorded departed (STALE) at " + record.decidedAt()
                                + ", its identity was retired; the inferred departure stands"));

        return m;
    }

    private static ClusterModel reversed(ClusterModel m, Ctx ctx, NodeId node, NodeDepartureValue record) {
        var replacements = Idx.members(m.desiredByNode, node).size();

        ctx.warn(Recoveries.DEPARTURE_INFERRED_REVERSED,
                 node.id(),
                 "Worker " + node.id()
                + " recorded departed (STALE) at " + record.decidedAt()
                + " was re-admitted; its slices were re-placed (" + replacements
                + " pair(s) still keyed)");
        ctx.metric("aether_deployment_fsm_departures_inferred_reversed_total", Map.of("fsm", "cluster"));

        return m;
    }

    // -- C17b ------------------------------------------------------------------------------------------------------
    /// One transaction, guarded on the committed DEPARTED record: the node's observed rows at their exact values (current
    /// or stale alike), any desired, route and topic-row (#1337) keys still present, and for a WORKER the id's [RetirementUnit] (#3828,
    /// design 3.4; #3193, CTO ruling 6b6de53d51 item 3, design 12 item 4b): its record, directive and receipt, each at the exact value read
    /// or witnessed absent, so the unit goes whole or not at all. A WORKER is told by its directive's role, else by its receipt's role
    /// (R3): a worker whose directive was removed and whose record has no other remover is retired here. For that worker the record's
    /// removal is the guard, and no R-4.3.3 follows: the record leaves `departed` first in notification order, so
    /// [Directory#onDirectiveRemove] only re-reconciles. A core (or an id with neither role evidence) takes the unit's guarding form: no
    /// removal, one witness on the record. Never the placement key. The directive's removal is what retires the worker from its
    /// community: the governor's roster is derived from the directives, so its next announcement drops the worker and
    /// `COMMUNITY_MEMBER_LEFT` is projected from that roster put. Removal is terminal for the NodeId: C11f does not re-admit a retired
    /// worker; a falsely declared-dead worker is replaced under a fresh NodeId (`FalseDeadWorkerRejoinTest`,
    /// `MembershipFsm.processEvidenceRefusal`), and a process that joins under the retired id is a new admission, which J5 directs (#3028).
    ///
    /// Not built for a **joined** node: a departed node is joined only when its admission names a different known process than its record, which
    /// J8's core arm admits (a joined node of the same process is superseded, so not departed; a token learned after the join, C11d, reaches
    /// this state only until the step-10 rewrite already in flight commits). That admission replaces the DEPARTED record; until it commits, or
    /// after it failed until the reconcile re-runs the pending join, a C17b would remove the rows of the process being admitted (W3', CTO ruling
    /// 2026-10-14). A removal input or a C17s clears `joined`, and C17b follows.
    ///
    /// Nor for a node whose slots are held (#3374): the worker may still write rows until its stop bound. The end of the hold runs a pass.
    static ClusterModel cleanup(ClusterModel m, Ctx ctx, NodeId node, int attempt) {
        if (Holds.isHeld(m, ctx, node)) {
            return m;
        }

        if (!m.departed.contains(node) || !m.records.containsKey(node) || cleanupInFlight(m, node) || m.joined.contains(node) || Liveness.isPending(m,
                                                                                                                                                    node)) {
            return m;
        }

        return cleanupDraft(cleanupUnit(m, node, true), cleanupRows(m, node), attempt).fold(() -> m,
                                                                                            draft -> Outbox.direct(m,
                                                                                                                   draft));
    }

    /// The unit read once from the mirror: in the retiring form when the id is retirable and the caller may retire, else the guarding form
    /// of the same read.
    private static RetirementUnit cleanupUnit(ClusterModel m, NodeId node, boolean mayRetire) {
        var unit = RetirementUnit.retirementUnit(mirror(m), node);

        return mayRetire && retirable(m, node)
               ? unit
               : unit.guarding();
    }

    static Function<AetherKey, Option<AetherValue>> mirror(ClusterModel m) {
        return key -> Outbox.mirrored(m, key);
    }

    /// R3 (#3828), #3374: an id is retirable when it is a departed WORKER's ([RetirementUnit#isDepartedWorker]), or when this leader took its
    /// departure as a worker's and its directive is gone, whatever role its receipt names (#4678). C17b is then the one remover of its record,
    /// directive, receipt and rows.
    static boolean retirable(ClusterModel m, NodeId node) {
        return RetirementUnit.retirementUnit(mirror(m), node).isDepartedWorker() || (m.departureHolds.containsKey(node) && !m.directives.containsKey(node));
    }

    /// A WORKER by its directive's role, else by its receipt's role. A CORE receipt is not evidence of a worker.
    static boolean isWorkerByRole(ClusterModel m, NodeId node) {
        return m.directives.get(node)
                           .map(ActivationDirectiveValue::role)
                           .orElse(() -> m.receipts.get(node)
                                                   .map(DirectiveReceiptValue::role))
                           .map(ActivationDirectiveValue.WORKER::equals)
                           .or(false);
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> cleanupRows(ClusterModel m, NodeId node) {
        return Stream.of(observedRemovals(m, node),
                         desiredRemovals(m, node),
                         routeRemovals(m, node),
                         topicRowRemovals(m, node))
                     .flatMap(List::stream)
                     .toList();
    }

    /// The node's observed rows at their exact values, current or stale alike.
    static List<KVCommand.Mutation<AetherKey, AetherValue>> observedRemovals(ClusterModel m, NodeId node) {
        return sorted(Idx.members(m.observedByNode, node).toList()).stream()
                     .flatMap(artifact -> m.observed.get(SlicePair.slicePair(node, artifact))
                                                    .map(value -> removal(SlicePair.slicePair(node, artifact).observedKey(),
                                                                          value))
                                                    .stream())
                     .toList();
    }

    /// The unit's removals followed by the rows (design 3.4: the draft keeps its unit beside its rows), guarded by the unit's witnesses: for a
    /// retiring unit the record's exact-value removal is the guard on the DEPARTED record, for a guarding unit a witness on it. Nothing when
    /// there is neither a removal nor a row.
    private static Option<TxDraft> cleanupDraft(RetirementUnit unit,
                                                List<KVCommand.Mutation<AetherKey, AetherValue>> rows,
                                                int attempt) {
        var mutations = Stream.concat(unit.removals().stream(),
                                      rows.stream()).toList();

        return mutations.isEmpty()
               ? Option.none()
               : Option.some(new TxDraft(SubmitKind.CLEANUP,
                                         mutations.getFirst().key(),
                                         mutations,
                                         unit.witnesses(),
                                         Set.of(),
                                         Option.some(unit.node()),
                                         attempt,
                                         List.of()).withUnit(unit));
    }

    private static boolean cleanupInFlight(ClusterModel m, NodeId node) {
        return m.submitted.values()
                          .stream()
                          .flatMap(submitted -> submitted.drafts()
                                                         .stream())
                          .anyMatch(draft -> draft.kind() == SubmitKind.CLEANUP && draft.node()
                                                                                        .equals(Option.some(node))) || m.outbox.stream()
                                                                                                                               .anyMatch(draft -> draft.kind() == SubmitKind.CLEANUP && draft.node()
                                                                                                                                                                                             .equals(Option.some(node)));
    }

    /// A refused C17b (R-5.7.2): stop for good if the record moved. Otherwise the rows whose keys moved are split out (a
    /// node that wrote a row keeps it), and the rest are resubmitted at once, at most five times, with a unit read again from the mirror.
    // FER (degrade forward): a refused C17b whose record moved is not resubmitted. Guarantee: nothing is removed against a record that
    // is no longer the one the cleanup was derived from. Mechanism: the unit's record member, asked through `recordUnchanged`; the departed
    // node's rows are collected by the next reconcile's step 10, which derives a fresh C17b from the mirror.
    // Design-out: a C17b always carries its unit (`cleanupDraft` sets it), so a draft without one cannot be built; the arm exists to total the
    // switch and nothing is lost by returning the model unchanged.
    static ClusterModel cleanupRefused(ClusterModel m, Ctx ctx, TxDraft draft) {
        return draft.unit()
                    .map(unit -> resubmitIfUnchanged(m, draft, unit))
                    .or(m);
    }

    // FER: a C17b past its bound, or whose record moved, is not resubmitted; the next reconcile builds a fresh one from the mirror.
    private static ClusterModel resubmitIfUnchanged(ClusterModel m, TxDraft draft, RetirementUnit unit) {
        return draft.attempt() < Outbox.GOAL_RESUBMISSIONS && unit.recordUnchanged(mirror(m))
               ? resubmitUnmoved(m, draft, unit)
               : m;
    }

    /// The unmoved rows of a refused C17b, at once, with the unit computed again from the mirror (never the refused draft's own unit
    /// filtered): in the retiring form when the refused one was and C17b's condition still holds, else the guarding form. A unit member
    /// that moved or appeared since derivation is read at its new value, so the id's record, directive and receipt still go together; an
    /// unmoved record is the only condition for resubmitting at once, and the unit's witnesses are not compared with the record (G4).
    private static ClusterModel resubmitUnmoved(ClusterModel m, TxDraft draft, RetirementUnit unit) {
        return cleanupDraft(cleanupUnit(m, unit.node(), unit.retires()),
                            unmovedRows(m, draft, unit),
                            draft.attempt() + 1).fold(() -> m, resubmitted -> Outbox.direct(m, resubmitted));
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> unmovedRows(ClusterModel m,
                                                                                TxDraft draft,
                                                                                RetirementUnit unit) {
        return draft.mutations()
                    .stream()
                    .filter(mutation -> !unit.removals()
                                             .contains(mutation))
                    .filter(mutation -> mutation.expected()
                                                .equals(Outbox.mirrored(m,
                                                                        mutation.key())))
                    .toList();
    }

    // -- the ADMITTED rewrite of a superseded record (R-4.3.0, step 10) ---------------------------------------------
    /// A superseded DEPARTED record leaves the node counted; it is replaced by `ADMITTED(e_d + 1)`, expecting the DEPARTED value. A
    /// node whose admission carries no known token (a core promoted by liveness evidence alone, C8) keeps the process the record names:
    /// the rewrite must not erase what the committed record knows `[guess: C8 fail-open applied to the rewrite]`.
    ///
    /// ```tla DirectiveReceipt:Admit
    /// \* W5, W6, W7 (read: any). This method is W7, the superseded rewrite; the departing arm and J8's core arm of Joins submit
    /// \* the same write. One action as wide as the widest: ADMITTED(NextEpoch, P) expecting any value of the record's domain, at
    /// \* any leader and any step, over any prefix i of the history the high-water is read from (#4226); the applier decides. No witness.
    /// \* Not fair.
    /// Admit(L) ==
    ///   /\ On("admit")
    ///   /\ \E x \in RecDom, i \in 1..Len(history) : NextEpoch(i, x) <= E_max /\ Submit(AdmitTx(L, x, NextEpoch(i, x), P, G))
    ///   /\ UNCHANGED <<role, history, term, mirror, pending, view, token, runs, live, directed, retirements, sticky, ranSince, mark>>
    /// ```
    ///
    /// The one admission that does not ask [Holds#mayAdmit] (#4678): this leader has the node joined, so it is not departed and its slots were never
    /// free. Leaving the record would silence the cores towards a running worker.
    static ClusterModel admittedRewrite(ClusterModel m, Ctx ctx, NodeId node) {
        var record = m.records.get(node);

        if (record.isEmpty() || admissionInFlight(m, node)) {
            return m;
        }

        return Joins.writeAdmission(m, ctx, node, rewriteAdmission(m, node, record), record);
    }

    private static Admission rewriteAdmission(ClusterModel m, NodeId node, Option<NodeDepartureValue> record) {
        return knownAdmission(m.admissions.get(node).or(Admission.UNKNOWN),
                              record);
    }

    /// The admission a departure or an ADMITTED rewrite of `n`'s record carries (not a join's write: that is a new admission, and it carries the
    /// join's own token): the process of the record the write expects when its token is known, else the leader's own (C-4226-DEPTOKEN). So neither
    /// write replaces a known token, with 0 (#4226 P2b ruling section 3 item 5: a leader that rebuilt after n left membership holds no admission
    /// for it, Lifecycle#rebuild, and R-ABA0 would lose the evidence) or with another process's. A rewrite never sees two known, unequal tokens:
    /// both its callers rewrite only a record that `Departures#isSuperseded`, which excludes a different process.
    private static Admission knownAdmission(Admission own, Option<NodeDepartureValue> record) {
        return record.map(value -> own.withProcess(value.process()))
                     .filter(Admission::tokenKnown)
                     .or(own);
    }

    /// Step 10, "the `departing` re-reads" (R-4.3.0): a departure that has stood for one consensus timeout without resolving
    /// is read again. A timer covers a submission that failed; this covers one whose draft was dropped (a suspended flush, an
    /// expired submission) and so never reached a settlement. A submission older than the timeout is dropped by
    /// `Outbox.expire`, which runs first in the same pass, so nothing in flight is submitted twice.
    static ClusterModel rereadOverdue(ClusterModel m, Ctx ctx) {
        var bound = ctx.settings().timing().departingReread() * 1_000_000L;

        m.departing.entries()
                   .stream()
                   .filter(entry -> ctx.monoNs() - entry.getValue()
                                                        .sinceMono() >= bound)
                   .sorted(Map.Entry.comparingByKey())
                   .forEach(entry -> rereadPending(m,
                                                   ctx,
                                                   entry.getKey(),
                                                   entry.getValue()));

        return m;
    }

    static boolean admissionInFlight(ClusterModel m, NodeId node) {
        return admissionsInFlight(m, node).findAny()
                                 .isPresent();
    }

    /// The epoch of the admission write in flight for `node`, 0 when there is none.
    private static long admissionEpochInFlight(ClusterModel m, NodeId node) {
        return admissionsInFlight(m, node).flatMap(draft -> draft.mutations()
                                                                 .stream())
                                 .flatMap(mutation -> mutation.replacement()
                                                              .stream())
                                 .filter(NodeDepartureValue.class::isInstance)
                                 .mapToLong(value -> ((NodeDepartureValue) value).epoch())
                                 .max()
                                 .orElse(0L);
    }

    private static Stream<TxDraft> admissionsInFlight(ClusterModel m, NodeId node) {
        return Stream.concat(m.submitted.values().stream().flatMap(submitted -> submitted.drafts()
                                                                                         .stream()),
                             m.outbox.stream())
                     .filter(draft -> draft.kind() == SubmitKind.ADMISSION && draft.node()
                                                                                   .equals(Option.some(node)));
    }

    // -- settlement of a departure write (R-4.3.0, 6.2) -------------------------------------------------------------
    /// Refused (after the re-read): an ADMITTED with an epoch at or above the departed one makes the departure obsolete;
    /// otherwise it is re-derived from the mirror. A C17s is re-derived only while step 7 still warrants it.
    // Design-out: every departure and admission draft carries its node (`departureDraft`, `admissionDraft`), so the empty arm cannot be reached.
    static ClusterModel refused(ClusterModel m, Ctx ctx, TxDraft draft) {
        return draft.node()
                    .fold(() -> m,
                          node -> refusedFor(m, ctx, draft, node));
    }

    // Design-out: a refusal for a node that is no longer `departing` was resolved meanwhile (a committed DEPARTED or a later ADMITTED); there is
    // nothing left to resubmit. Mechanism: `resolveInFlight` removed the entry when the record arrived.
    private static ClusterModel refusedFor(ClusterModel m, Ctx ctx, TxDraft draft, NodeId node) {
        if (draft.kind() == SubmitKind.ADMISSION) {
            return Joins.rerun(m, ctx, node);
        }

        return m.departing.get(node)
                          .fold(() -> m,
                                pending -> refusedPending(m,
                                                          ctx,
                                                          node,
                                                          pending,
                                                          draft.attempt() + 1));
    }

    private static ClusterModel refusedPending(ClusterModel m,
                                               Ctx ctx,
                                               NodeId node,
                                               PendingDeparture pending,
                                               int attempt) {
        return obsolete(m, node, pending)
               ? resolveObsolete(m, ctx, node)
               : resubmit(m, ctx, node, pending, attempt);
    }

    private static boolean obsolete(ClusterModel m, NodeId node, PendingDeparture pending) {
        return m.records.get(node)
                        .map(record -> record.state() == DepartureState.ADMITTED && record.epoch() > pending.epoch())
                        .or(false);
    }

    // Design-out: the departure is dropped only when a committed ADMITTED record shows the node was re-admitted (R-4.3.0), so there is
    // no failure to absorb. Mechanism: `obsolete` reads the committed record; the re-read timer is cancelled with it.
    private static ClusterModel resolveObsolete(ClusterModel m, Ctx ctx, NodeId node) {
        m.departing = m.departing.remove(node);

        return Lifecycle.cancel(m, ctx, rereadTimer(node));
    }

    /// Re-derive the identical write against the mirror's current record. A C17s is re-derived only while step 7 still
    /// warrants it for the node's class (R-4.3.0): a node present again, exempt, unjudgeable or behind a holding breaker
    /// gets no resubmission and leaves `departing`.
    // FER: a C17s that step 7 no longer warrants (the node is present again, exempt or unjudgeable) leaves `departing` without a resubmission;
    // the backstop re-derives it only if the absence returns.
    private static ClusterModel resubmit(ClusterModel m, Ctx ctx, NodeId node, PendingDeparture pending, int attempt) {
        if (pending.inferred() && !Backstop.warrants(m, ctx, node)) {
            return resolveObsolete(m, ctx, node);
        }

        if (attempt > Outbox.GOAL_RESUBMISSIONS) {
            return rereadLater(m, ctx, node);
        }

        var expected = m.records.get(node);
        var cause = pending.cause().or(DepartureCause.NODE_REMOVED);

        m.departing = m.departing.put(node,
                                      new PendingDeparture(pending.admission(),
                                                           expected,
                                                           pending.cause(),
                                                           pending.inferred(),
                                                           ctx.monoNs(),
                                                           0L));

        return Outbox.direct(m,
                             departureDraft(m,
                                            ctx,
                                            node,
                                            pending.admission(),
                                            expected,
                                            cause,
                                            pending.inferred(),
                                            attempt));
    }

    /// Failed or unattributable: n stays in `departing`, and a timer re-reads the record after one consensus timeout.
    // Design-out: departure drafts always carry their node, so the empty arm cannot be reached; a failed departure stays in `departing` and
    // its re-read timer (or the step-10 re-read) resubmits it.
    static ClusterModel failed(ClusterModel m, Ctx ctx, TxDraft draft) {
        return draft.kind() == SubmitKind.DEPARTURE || draft.kind() == SubmitKind.INFERRED_DEPARTURE
               ? draft.node()
                      .fold(() -> m,
                            node -> rereadLater(m, ctx, node))
               : m;
    }

    private static ClusterModel rereadLater(ClusterModel m, Ctx ctx, NodeId node) {
        return m.departing.containsKey(node) && !m.timers.contains(rereadTimer(node))
               ? Lifecycle.schedule(m,
                                    ctx,
                                    rereadTimer(node),
                                    ctx.settings().timing().departingReread())
               : m;
    }

    private static TimerId rereadTimer(NodeId node) {
        return TimerId.timerId(Kind.DEPARTING_REREAD, node.id());
    }

    /// The timer: the record is read again, and an unresolved departure is resubmitted identically (R-4.3.0).
    static ClusterModel reread(ClusterModel m, Ctx ctx, String subject) {
        var node = new NodeId(subject);

        return m.departing.get(node)
                          .fold(() -> m,
                                pending -> rereadPending(m, ctx, node, pending));
    }

    private static ClusterModel rereadPending(ClusterModel m, Ctx ctx, NodeId node, PendingDeparture pending) {
        if (obsolete(m, node, pending)) {
            return resolveObsolete(m, ctx, node);
        }

        if (m.records.get(node)
                     .map(record -> !isUnchanged(m, node, record) && !admittedAtOrBelow(m, node, record))
                     .or(false)) {
            m.departing = m.departing.remove(node);

            return m;
        }

        resubmit(m, ctx, node, pending, 1);

        return rereadLater(m, ctx, node);
    }

    // -- step 10: departed rows, records ---------------------------------------------------------------------------
    /// C17b for every departed node that still has rows, desired keys or route keys (C1, the tick), except a liveness-pending core
    /// (G-4), and the ADMITTED rewrite of superseded DEPARTED records. A record is removed here only with its retirement unit, in the
    /// C17b of a WORKER told by its directive's role, else by its receipt's role (#3193, design 12 item 4b; #3828, R3); the record of a
    /// core is never removed here (R-4.3.5 narrowed by MQ-4). First, the removal of every node that counts although its membership record departed.
    static ClusterModel sweep(ClusterModel m, Ctx ctx) {
        removeCounted(m, ctx);
        m.departed.toList().stream().sorted().forEach(node -> cleanup(m, ctx, node, 0));
        Holds.prune(m, ctx);
        m.records.entries()
                 .stream()
                 .filter(entry -> Departures.isSuperseded(m,
                                                          entry.getKey(),
                                                          entry.getValue()))
                 .map(Map.Entry::getKey)
                 .sorted()
                 .forEach(node -> admittedRewrite(m, ctx, node));

        return m;
    }

    /// The removal of every node that still counts although its committed membership record says it departed: the record was committed before
    /// this leader's `Rebuild`, so its put never arrives. It runs in the pass that places instances, and the removal drops the goals that pass
    /// derived for the node, so none is submitted. It ends: a node with a DEPARTED row, or with one in flight, does not count. Keys left of a
    /// node that does not count are no reason to remove it: the removals of one retirement arrive one by one, the row's first, and a pass
    /// between them would write a row that nothing removes. Such keys count at `Rebuild`, whose snapshot is atomic, and on the record's put.
    private static ClusterModel removeCounted(ClusterModel m, Ctx ctx) {
        m.membership.departedNodes()
                    .stream()
                    .filter(node -> Rows.counts(m, node))
                    .sorted()
                    .forEach(node -> onDeparture(m, ctx, node, DepartureCause.NODE_REMOVED));

        return m;
    }

    // -- step 10: stale rows (#1337 parity, #3374) ------------------------------------------------------------------
    /// Legacy parity: `ClusterDeploymentState.sweepStaleEntries` (`:3545-3560`) runs `StaleEntryCleaner.cleanupStaleTopicRows`
    /// (`StaleEntryCleaner.java:65-98`) on every pass, removing each topic row whose node is not a placement node: the counted cores plus the
    /// nodes with a committed WORKER directive (`placementNodes`, `:1600`), and nothing while the core membership is unwired
    /// (`coreMembershipResolved`, `:1614`; here an absent `coreView`). It reaches the rows no record covers: a row committed after R-4.3.3 removed
    /// the record, or one a removal batch lost across a leader change left behind. Three narrowings: a departing node is left to its C17 draft and
    /// a departed one to C17b (which keeps W3' and G-4); each removal expects the row's committed value, so a row rewritten meanwhile stays; and
    /// a node the leader's alive view lists keeps its rows, directive or not (#3374): it still runs the instance, publishers reach its
    /// subscribers by the topic row, and the slice floor of a drain counts it by the slice row. A dead one is not in that view, so a later pass
    /// (the 30 s tick at the latest) removes both kinds.
    /// In flight a removal is not sent again; a refused or lost one is derived again by the next pass (`Outbox.rederive`).
    ///
    /// The observed slice rows are swept by the same code (#3374): a worker that still ran could write one after C17b removed its record. A
    /// live worker keeps them by its committed WORKER directive (`isPlacementNode`), not by the want of a record. The further conditions for
    /// them leave work to others or leave it undone: a recorded node is left to its departure (C17b), a held or joined node is left alone,
    /// and so is a core, counted or not: a core that is merely away keeps its rows.
    static ClusterModel sweepStaleRows(ClusterModel m, Ctx ctx) {
        return m.seams.coreView()
                      .isEmpty()
               ? m
               : removeStaleRows(m, ctx);
    }

    private static ClusterModel removeStaleRows(ClusterModel m, Ctx ctx) {
        var topicRows = m.topicRowsByNode.keys()
                                         .stream()
                                         .filter(node -> isStaleRowNode(m, node))
                                         .sorted()
                                         .flatMap(node -> topicRowRemovals(m, node).stream());
        var sliceRows = m.observedByNode.keys()
                                        .stream()
                                        .filter(node -> isStaleRowNode(m, node) && isUnrecordedWorker(m, ctx, node))
                                        .sorted()
                                        .flatMap(node -> observedRemovals(m, node).stream());

        Stream.concat(topicRows, sliceRows)
              .filter(mutation -> !Outcomes.inFlight(m,
                                                     SubmitKind.STALE_TOPIC_ROW,
                                                     mutation.key()))
              .toList()
              .forEach(mutation -> Outbox.direct(m,
                                                 TxDraft.draft(SubmitKind.STALE_TOPIC_ROW,
                                                               mutation.key(),
                                                               List.of(mutation))));

        return m;
    }

    private static boolean isUnrecordedWorker(ClusterModel m, Ctx ctx, NodeId node) {
        return ! m.records.containsKey(node)
               && !m.joined.contains(node)
               && !Holds.isHeld(m, ctx, node)
               && Absence.classOf(m, ctx, node) != Absence.NodeClass.CORE;
    }

    private static boolean isLocallyAlive(ClusterModel m, NodeId node) {
        return m.seams.localAlive()
                      .filter(alive -> alive.contains(node))
                      .isPresent();
    }

    /// The one check of whose rows, topic and slice alike, the sweep may remove.
    private static boolean isStaleRowNode(ClusterModel m, NodeId node) {
        return ! m.departed.contains(node)
               && !m.departing.containsKey(node)
               && !isLocallyAlive(m, node)
               && !isPlacementNode(m, node);
    }

    /// Legacy `placementNodes` (`ClusterDeploymentState.java:1600`): the counted cores plus every node whose committed directive is WORKER.
    private static boolean isPlacementNode(ClusterModel m, NodeId node) {
        return m.seams.countedCores()
                      .contains(node) || m.directives.get(node)
                                                     .map(directive -> ActivationDirectiveValue.WORKER.equals(directive.role()))
                                                     .or(false);
    }

    record unused() implements DepartureFlow {}
}
