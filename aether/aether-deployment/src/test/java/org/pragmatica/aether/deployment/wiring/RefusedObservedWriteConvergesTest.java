// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.pragmatica.aether.deployment.node.machine.LegCommand;
import org.pragmatica.aether.deployment.node.machine.LocalOutcome;
import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.deployment.wiring.WiringFixtures.StubCluster.Submission;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.BOOT_INCARNATION;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.G1;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.LEADER;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;

/// C-4334-STAMP am12 (2): an observed write the state machine refuses as stale ends in a converged row (the local state, or the goal when it
/// moved) after a bounded number of submissions, also when this node's applied mirror is behind the store that refused it.
///
/// The refusals are real: a second `KVStore` plays the committed state and judges every submission by the stamp in its id, and the rig's own
/// store is the mirror, which applies the admitted batches at once or, while it lags, when the test lets it.
class RefusedObservedWriteConvergesTest {
    private static final AetherKey ROW = SliceObservedKey.sliceObservedKey(SELF, ORDERS);
    private static final TopicSubscriptionKey TOPIC = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress("app:orders:1.0.0").unwrap(),
                                                                                                ORDERS,
                                                                                                MethodName.methodName("onOrder").unwrap(),
                                                                                                SELF);
    /// The step in which virtual time moves; every probe gap is a multiple of it.
    private static final long TICK_MS = 1_000L;
    /// Past every attempt of a write (3 x 35 s) and short of the tombstone grace (120 s), which removes an UNLOADED row.
    private static final long QUIET_MS = 110_000L;

    private enum Refusal {
        /// The row carries a stamp above the first submission's; the next id is above it.
        NEWER_STAMP,
        /// The first submission arrives after a probe of the same write committed: its version fence refuses the row, not its stamp.
        OVERTAKEN_BY_ITS_PROBE,
        /// Every submission of the write meets a newer stamp.
        ALWAYS
    }

    private enum Mirror {
        EXACT,
        BEHIND
    }

    /// The committed state, one slot per new submission; it judges the writes of `watched` as `refusal` says.
    private static final class Committed {
        private final NodeRig rig;
        private final SliceObservedState watched;
        private final Refusal refusal;
        private final Mirror mirror;
        private final KVStore<AetherKey, AetherValue> store = WiringFixtures.store();
        private final Set<Submission> slots = new LinkedHashSet<>();
        private final List<Submission> submissions = new ArrayList<>();
        private final List<Cause> refusals = new ArrayList<>();
        private final List<List<KVCommand<AetherKey>>> unapplied = new ArrayList<>();
        private final Promise<List<Object>> late = Promise.promise();
        private boolean lagging;

        private Committed(NodeRig rig, SliceObservedState watched, Refusal refusal, Mirror mirror) {
            this.rig = rig;
            this.watched = watched;
            this.refusal = refusal;
            this.mirror = mirror;
            rig.cluster.submissionScript = this::propose;
        }

        private synchronized Promise<List<Object>> propose(CorrelationId id, List<KVCommand<AetherKey>> commands) {
            var submission = new Submission(id, List.copyOf(commands));

            if (!writes(submission, watched)) {
                return arrive(submission);
            }

            submissions.add(submission);
            lagging |= submissions.size() == 1 && mirror == Mirror.BEHIND;

            if (refusal == Refusal.OVERTAKEN_BY_ITS_PROBE && submissions.size() == 1) {
                return late;
            }

            if (refusal == Refusal.ALWAYS || refusal == Refusal.NEWER_STAMP && submissions.size() == 1) {
                stampTheRowAnew();
            }

            return arrive(submission);
        }

        private Promise<List<Object>> arrive(Submission submission) {
            return slots.add(submission)
                   ? store.<Object> applyCommitted(store.createBatch(submission.id(), submission.commands()), store.committedRevision() + 1)
                          .onSuccess(_ -> mirrored(submission.commands()))
                          .onFailure(refusals::add)
                          .async()
                   : new ConsensusError.AlreadyCommitted(SELF, submission.id().id(), CommittedOutcome.APPLIED).promise();
        }

        /// The same row again, under a stamp above the submission that arrives now and below the node's next. Both come from the node's own
        /// source: one minted by an unrelated source in the same millisecond sorts on either side by chance. The row is version-fenced, so an
        /// equal version is admitted only after a removal, and the removal needs its witness.
        private void stampTheRowAnew() {
            var row = store.get(ROW).unwrap();
            var commands = List.<KVCommand<AetherKey>> of(new KVCommand.Remove<AetherKey>(ROW, Option.some(row)),
                                                          new KVCommand.Put<AetherKey, AetherValue>(ROW, row));

            store.<Object> applyCommitted(store.createBatch(rig.submissionIds.next(), commands), store.committedRevision() + 1).unwrap();
        }

        private void mirrored(List<KVCommand<AetherKey>> commands) {
            if (lagging) {
                unapplied.add(commands);
            } else {
                rig.applier.commit(commands);
            }
        }

        synchronized void theFirstArrivesNow() {
            var before = store.get(ROW);

            arrive(submissions.getFirst()).onResult(late::resolve);
            assertThat(late.await().isSuccess()).as("control: the late write is refused by a fence, not as stale").isTrue();
            assertThat(store.get(ROW)).as("control: the late write left the row as the probe wrote it").isEqualTo(before);
        }

        synchronized void theMirrorCatchesUp() {
            lagging = false;
            unapplied.forEach(rig.applier::commit);
            unapplied.clear();
        }

        synchronized List<Submission> submissions() {
            return List.copyOf(submissions);
        }

        synchronized List<Cause> refusals() {
            return List.copyOf(refusals);
        }

        synchronized Option<SliceObservedState> row() {
            return store.get(ROW)
                        .filter(SliceObservedValue.class::isInstance)
                        .map(SliceObservedValue.class::cast)
                        .map(SliceObservedValue::state);
        }
    }

    @ParameterizedTest(name = "{0} refused ({1}), mirror {2}, goal {3}: ends {4} in at most {5} submissions, role {6}")
    @CsvSource({
        "LOADED, NEWER_STAMP, EXACT, ACTIVE, ACTIVE, 4, CORE",
        "LOADED, NEWER_STAMP, BEHIND, ACTIVE, ACTIVE, 4, CORE",
        "ACTIVE, NEWER_STAMP, EXACT, ACTIVE, ACTIVE, 4, CORE",
        "ACTIVE, NEWER_STAMP, BEHIND, ACTIVE, ACTIVE, 4, CORE",
        "ACTIVE, NEWER_STAMP, EXACT, UNLOADED, UNLOADED, 4, CORE",
        "ACTIVE, NEWER_STAMP, BEHIND, UNLOADED, UNLOADED, 4, CORE",
        "ACTIVE, OVERTAKEN_BY_ITS_PROBE, EXACT, ACTIVE, ACTIVE, 4, CORE",
        "ACTIVE, OVERTAKEN_BY_ITS_PROBE, BEHIND, ACTIVE, ACTIVE, 4, CORE",
        "ACTIVE, OVERTAKEN_BY_ITS_PROBE, BEHIND, UNLOADED, UNLOADED, 4, CORE",
        "ACTIVE, ALWAYS, EXACT, ACTIVE, FAILED, 7, CORE",
        "FAILED, NEWER_STAMP, EXACT, ACTIVE, FAILED, 4, CORE",
        "FAILED, NEWER_STAMP, BEHIND, ACTIVE, FAILED, 4, CORE",
        "FAILED, NEWER_STAMP, BEHIND, UNLOADED, UNLOADED, 4, CORE",
        "ACTIVE, NEWER_STAMP, BEHIND, UNLOADED, UNLOADED, 4, WORKER",
        "FAILED, NEWER_STAMP, BEHIND, ACTIVE, FAILED, 4, WORKER",
        "FAILED, NEWER_STAMP, BEHIND, UNLOADED, UNLOADED, 4, WORKER"
    })
    void aRefusedObservedWrite_endsInAConvergedRow_inABoundedNumberOfSubmissions(SliceObservedState watched,
                                                                                 Refusal refusal,
                                                                                 Mirror mirror,
                                                                                 SliceGoal goal,
                                                                                 SliceObservedState end,
                                                                                 int bound,
                                                                                 ReplayRule role) {
        try (var rig = rig(watched, role)) {
            var committed = new Committed(rig, watched, refusal, mirror);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE).enter();
            awaitMet("the write under test left", () -> !committed.submissions().isEmpty());
            quiesce(rig);

            if (refusal == Refusal.OVERTAKEN_BY_ITS_PROBE) {
                advance(rig, rig.timings.probeOffsetsMs().getFirst());
                assertThat(committed.row()).as("control: the probe committed first").isEqualTo(Option.some(watched));
                assertThat(rig.stateOf(ORDERS).equals(committed.row())).as("control: the mirror shows it only when exact").isEqualTo(mirror == Mirror.EXACT);
                committed.theFirstArrivesNow();
            }

            awaitMet("the refusal arrived", () -> refusal == Refusal.OVERTAKEN_BY_ITS_PROBE || !committed.refusals().isEmpty());
            quiesce(rig);

            if (goal != SliceGoal.ACTIVE) {
                theGoalMoves(rig, goal);
                quiesce(rig);
            }

            // Two looks at a mirror that is still behind, then it catches up.
            advance(rig, rig.timings.probeOffsetsMs().get(1) + TICK_MS);
            committed.theMirrorCatchesUp();
            advance(rig, QUIET_MS);

            assertThat(committed.refusals()).as("control: refused as stale").allMatch(StaleSubmission.class::isInstance);

            switch (refusal) {
                case NEWER_STAMP -> assertThat(committed.refusals()).as("control: refused once").hasSize(1);
                case OVERTAKEN_BY_ITS_PROBE -> assertThat(committed.refusals()).as("control: never refused as stale").isEmpty();
                case ALWAYS -> assertThat(committed.refusals()).as("control: refused every time").hasSizeGreaterThan(1);
            }

            assertThat(committed.row()).as("the committed row").isEqualTo(Option.some(end));
            assertThat(rig.stateOf(ORDERS)).as("the mirror").isEqualTo(Option.some(end));

            if (end == SliceObservedState.ACTIVE) {
                assertThat(rig.localOps.steps()).as("the slice the row calls ACTIVE was started and not taken down")
                                                .contains(LocalStep.ACTIVATE)
                                                .doesNotContain(LocalStep.DEACTIVATE, LocalStep.UNLOAD, LocalStep.FORCED_CLEANUP);
            }

            assertThat(rig.cluster.submissions).as("the node writes its own rows, never the leader's goal")
                                               .noneMatch(RefusedObservedWriteConvergesTest::writesTheGoal);
            assertThat(committed.submissions()).as("no loop").hasSizeLessThanOrEqualTo(bound);

            var settled = rig.cluster.submissions.size();

            advance(rig, TICK_MS);
            assertThat(rig.cluster.submissions).as("nothing is submitted after convergence").hasSize(settled);
        }
    }

    /// The leader orders a new load while the worker's mirror is behind the store that refused the FAILED row: the load is carried out.
    @Test
    void aRefusedFailedRow_ofAWorkerBehind_yieldsToTheLeadersNewLoad() {
        try (var rig = rig(SliceObservedState.FAILED, ReplayRule.WORKER)) {
            var committed = new Committed(rig, SliceObservedState.FAILED, Refusal.NEWER_STAMP, Mirror.BEHIND);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE).enter();
            awaitMet("the refusal arrived", () -> !committed.refusals().isEmpty());
            quiesce(rig);
            rig.localOps.script.remove(LocalStep.LOAD);
            theGoalMoves(rig, SliceGoal.ACTIVE);
            quiesce(rig);
            advance(rig, rig.timings.probeOffsetsMs().get(1) + TICK_MS);
            committed.theMirrorCatchesUp();
            advance(rig, QUIET_MS);

            assertThat(committed.refusals()).as("control: refused once, as stale").singleElement().isInstanceOf(StaleSubmission.class);
            assertThat(committed.row()).as("the committed row").isEqualTo(Option.some(SliceObservedState.ACTIVE));
            assertThat(rig.stateOf(ORDERS)).as("the mirror").isEqualTo(Option.some(SliceObservedState.ACTIVE));
        }
    }

    /// A FAILED row comes from a load that fails; an ACTIVE batch carries a subscription the first time only, so its probe is another list.
    private static NodeRig rig(SliceObservedState watched, ReplayRule role) {
        var rig = new NodeRig(role);

        if (watched == SliceObservedState.FAILED) {
            rig.localOps.script.put(LocalStep.LOAD, () -> LocalOutcome.failed(Causes.cause("load failed")));
        }

        rig.localOps.script.put(LocalStep.BUILD_LEGS, () -> LocalOutcome.done(rig.localOps.count(LocalStep.BUILD_LEGS) == 1
                                                                              ? List.of(subscription())
                                                                              : List.of()));

        return rig;
    }

    /// The next goal at a new generation, as the leader issues it: a FAILED row of a generation already executed is settled (spec R-3.4.2).
    private static void theGoalMoves(NodeRig rig, SliceGoal goal) {
        var key = WiringFixtures.desiredKey(ORDERS);
        var next = new SliceDesiredValue(goal, new Generation(G1.viewSequence(), G1.counter() + 1), BOOT_INCARNATION);
        var move = new KVCommand.Mutation<AetherKey, AetherValue>(key, rig.store.get(key), Option.some(next));

        rig.applier.commit(List.of(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key, "goal-moved", LEADER, List.of(), List.of(move))));
    }

    private static LegCommand subscription() {
        return LegCommand.legCommand(LegCommand.LegKind.TOPIC_SUBSCRIPTION,
                                     new KVCommand.Put<AetherKey, AetherValue>(TOPIC, TopicSubscriptionValue.topicSubscriptionValue(SELF)));
    }

    private static boolean writesTheGoal(Submission submission) {
        return submission.commands().stream().anyMatch(command -> WiringFixtures.desiredKey(ORDERS).equals(command.key()));
    }

    private static boolean writes(Submission submission, SliceObservedState state) {
        return submission.commands().stream().anyMatch(command -> command instanceof KVCommand.Put<?, ?> put
                                                                  && put.key().equals(ROW)
                                                                  && put.value() instanceof SliceObservedValue row
                                                                  && row.state() == state);
    }

    private static void advance(NodeRig rig, long ms) {
        for (var passed = 0L; passed < ms; passed += TICK_MS) {
            rig.clock.advance(TICK_MS);
            quiesce(rig);
        }
    }

    /// Until a barrier is the only input the node stepped since the last one.
    private static void quiesce(NodeRig rig) {
        int before;

        do {
            before = rig.stepped.size();
            rig.settle();
        } while (rig.stepped.size() > before + 1);
    }

    private static void awaitMet(String what, BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, met -> met, Duration.ofSeconds(10)).assertMet(what);
    }
}
