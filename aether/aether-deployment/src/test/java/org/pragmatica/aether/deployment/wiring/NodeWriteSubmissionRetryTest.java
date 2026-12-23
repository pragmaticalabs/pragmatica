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
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.node.machine.LegCommand;
import org.pragmatica.aether.deployment.node.machine.LocalOutcome;
import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.deployment.wiring.WiringFixtures.StubCluster.Submission;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;

/// #4333, the node FSM over a consensus that gives an equal (id, commands) one slot: however many attempts of a write arrive, and however
/// late, its commands are applied once. The witness is the write's topic subscription: the observed row is version-fenced, the leg is not.
class NodeWriteSubmissionRetryTest {
    private static final TopicSubscriptionKey TOPIC = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress("app:orders:1.0.0").unwrap(),
                                                                                                ORDERS,
                                                                                                MethodName.methodName("onOrder").unwrap(),
                                                                                                SELF);

    /// What happens to one attempt of the write under test.
    private enum Fate {
        COMMITS,
        /// The caller is told it timed out; the batch is still on its way ([Consensus#arrive]).
        FAILS_AND_ARRIVES_LATE,
        /// Nothing is answered; the batch is still on its way.
        HANGS,
        /// It has its slot, but this node has not applied it yet and the caller is told it timed out ([Consensus#applyHere]).
        COMMITS_UNSEEN,
        /// The slot is taken and nobody can say what it did.
        OUTCOME_UNKNOWN
    }

    /// Every submission but those of (`artifact`, `state`) commits at once; those meet the fate of their attempt number, from 1.
    private static final class Consensus {
        private final NodeRig rig;
        private final Artifact artifact;
        private final SliceObservedState state;
        private final IntFunction<Fate> fates;
        private final Set<Submission> slots = new LinkedHashSet<>();
        private final List<Submission> attempts = new ArrayList<>();

        private Consensus(NodeRig rig, Artifact artifact, SliceObservedState state, IntFunction<Fate> fates) {
            this.rig = rig;
            this.artifact = artifact;
            this.state = state;
            this.fates = fates;
            rig.cluster.submissionScript = this::propose;
        }

        private synchronized Promise<List<Object>> propose(CorrelationId id, List<KVCommand<AetherKey>> commands) {
            var submission = new Submission(id, List.copyOf(commands));

            if (!writes(submission, artifact, state)) {
                return arrive(submission);
            }

            attempts.add(submission);

            return switch (fates.apply(attempts.size())) {
                case COMMITS -> arrive(submission);
                case FAILS_AND_ARRIVES_LATE -> Causes.cause("apply timeout").promise();
                case HANGS -> Promise.promise();
                case COMMITS_UNSEEN -> {
                    slots.add(submission);
                    yield Causes.cause("apply timeout").promise();
                }
                case OUTCOME_UNKNOWN -> new ConsensusError.CommittedOutcomeUnknown(SELF, id.id()).promise();
            };
        }

        /// The batch reaches consensus: a new submission is applied, a known one is only answered.
        synchronized Promise<List<Object>> arrive(Submission submission) {
            return slots.add(submission)
                   ? Promise.success(rig.applier.commit(submission.commands()))
                   : new ConsensusError.AlreadyCommitted(SELF, submission.id().id(), CommittedOutcome.APPLIED).promise();
        }

        synchronized void applyHere(Submission submission) {
            rig.applier.commit(submission.commands());
        }

        synchronized List<Submission> attempts() {
            return List.copyOf(attempts);
        }

        synchronized List<Submission> slotsOf(Artifact artifact, SliceObservedState state) {
            return slots.stream().filter(submission -> writes(submission, artifact, state)).toList();
        }
    }

    private static boolean writes(Submission submission, Artifact artifact, SliceObservedState state) {
        return submission.commands().stream().anyMatch(command -> command instanceof KVCommand.Put<?, ?> put
                                                                  && put.key().equals(SliceObservedKey.sliceObservedKey(SELF, artifact))
                                                                  && put.value() instanceof SliceObservedValue row
                                                                  && row.state() == state);
    }

    private static void awaitMet(String what, BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, met -> met, Duration.ofSeconds(10)).assertMet(what);
    }

    private static void awaitRow(NodeRig rig, Artifact artifact, SliceObservedState state) {
        awaitMet(artifact + " is " + state, () -> rig.stateOf(artifact).map(state::equals).or(false));
    }

    private static NodeRig withATopicSubscription() {
        var rig = new NodeRig();

        rig.localOps.script.put(LocalStep.BUILD_LEGS, () -> LocalOutcome.done(List.of(subscription())));

        return rig;
    }

    private static LegCommand subscription() {
        return LegCommand.legCommand(LegCommand.LegKind.TOPIC_SUBSCRIPTION,
                                     new KVCommand.Put<AetherKey, AetherValue>(TOPIC, TopicSubscriptionValue.topicSubscriptionValue(SELF)));
    }

    private static void removeTheSubscription(NodeRig rig) {
        assertThat(rig.store.get(TOPIC).isPresent()).as("the write subscribed").isTrue();
        rig.applier.commit(List.of(new KVCommand.Remove<AetherKey>(TOPIC)));
        assertThat(rig.store.get(TOPIC).isEmpty()).as("a later write removed the subscription").isTrue();
    }

    @Test
    void theFirstAttemptOfARetriedWrite_arrivingAfterALaterRemove_changesNothing() {
        try (var rig = withATopicSubscription()) {
            var consensus = new Consensus(rig, ORDERS, SliceObservedState.ACTIVE, attempt -> attempt == 1 ? Fate.FAILS_AND_ARRIVES_LATE : Fate.COMMITS);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE).enter();
            awaitRow(rig, ORDERS, SliceObservedState.ACTIVE);
            removeTheSubscription(rig);

            consensus.arrive(consensus.attempts().getFirst());

            assertThat(consensus.attempts()).hasSize(2);
            assertThat(rig.store.get(TOPIC).isEmpty()).as("the late attempt did not subscribe again").isTrue();
        }
    }

    @Test
    void theFirstAttemptOfAProbedWrite_arrivingAfterALaterRemove_changesNothing() {
        try (var rig = withATopicSubscription()) {
            var consensus = new Consensus(rig, ORDERS, SliceObservedState.ACTIVE, attempt -> attempt == 1 ? Fate.HANGS : Fate.COMMITS);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE).enter();
            awaitMet("the ACTIVE write left", () -> consensus.attempts().size() == 1);
            rig.settle();
            rig.clock.advance(rig.timings.probeOffsetsMs().getFirst());
            awaitRow(rig, ORDERS, SliceObservedState.ACTIVE);
            removeTheSubscription(rig);

            consensus.arrive(consensus.attempts().getFirst());

            assertThat(consensus.attempts()).hasSize(2);
            assertThat(rig.store.get(TOPIC).isEmpty()).as("the late attempt did not subscribe again").isTrue();
        }
    }

    /// Two writes decided in one step, one of them retried: its attempts are one submission only if the first one left without the other write.
    @Test
    void oneOfTwoWritesOfAStep_isRetriedAsTheSameSubmission() {
        try (var rig = new NodeRig()) {
            var consensus = new Consensus(rig, ORDERS, SliceObservedState.LOADING, attempt -> attempt == 1 ? Fate.FAILS_AND_ARRIVES_LATE : Fate.COMMITS);

            rig.localOps.held.add(LocalStep.LOAD);
            rig.permit(ORDERS).permit(BILLING).goal(ORDERS, SliceGoal.LOADED).goal(BILLING, SliceGoal.LOADED).enter();
            awaitRow(rig, ORDERS, SliceObservedState.LOADING);
            awaitRow(rig, BILLING, SliceObservedState.LOADING);

            consensus.arrive(consensus.attempts().getFirst());

            assertThat(consensus.attempts()).hasSize(2).containsOnly(consensus.attempts().getFirst());
            assertThat(consensus.slotsOf(ORDERS, SliceObservedState.LOADING)).as("one slot for the retried write").hasSize(1);
            assertThat(consensus.slotsOf(BILLING, SliceObservedState.LOADING)).as("one slot for the other write").hasSize(1);
        }
    }

    /// The retry is answered "already applied", which settles it: the write waits for its own row, it does not submit again.
    @Test
    void aRetryOfAWriteCommittedButNotYetAppliedHere_isAccepted_andWaitsForTheRow() {
        try (var rig = new NodeRig()) {
            var consensus = new Consensus(rig, ORDERS, SliceObservedState.LOADING, attempt -> attempt == 1 ? Fate.COMMITS_UNSEEN : Fate.COMMITS);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.LOADED).enter();
            awaitMet("the write was retried", () -> consensus.attempts().size() >= 2);
            awaitMet("both attempts were settled", () -> rig.countOf("WriteSettled") >= 2);
            rig.settle();

            assertThat(consensus.attempts()).as("an accepted attempt is not followed by another").hasSize(2);
            assertThat(consensus.slotsOf(ORDERS, SliceObservedState.LOADING)).hasSize(1);
            assertThat(rig.stateOf(ORDERS).isEmpty()).as("not applied here yet").isTrue();

            consensus.applyHere(consensus.attempts().getFirst());

            awaitRow(rig, ORDERS, SliceObservedState.LOADED);
            assertThat(consensus.attempts()).hasSize(2);
        }
    }

    /// An unknown outcome is no confirmation: the write is attempted to its bound and then given up.
    @Test
    void anUnknownOutcome_neverSettlesTheWrite() {
        try (var rig = new NodeRig()) {
            var consensus = new Consensus(rig, ORDERS, SliceObservedState.LOADING, _ -> Fate.OUTCOME_UNKNOWN);

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.LOADED).enter();

            awaitRow(rig, ORDERS, SliceObservedState.FAILED);
            assertThat(consensus.attempts()).hasSize(rig.timings.writeAttempts()).containsOnly(consensus.attempts().getFirst());
        }
    }
}
