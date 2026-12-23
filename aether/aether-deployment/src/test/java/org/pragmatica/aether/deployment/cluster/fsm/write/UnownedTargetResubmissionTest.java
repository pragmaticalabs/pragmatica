// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm.write;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.TwoCoreCluster;
import org.pragmatica.aether.deployment.TwoCoreCluster.Attempt;
import org.pragmatica.aether.deployment.TwoCoreCluster.Fate;
import org.pragmatica.aether.deployment.cluster.ClusterDeploymentManager.Blueprint;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentContext.AwaitedTarget;
import org.pragmatica.aether.deployment.cluster.fsm.ClusterDeploymentState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.fsm.write.WriteFixture.OTHER;
import static org.pragmatica.aether.deployment.cluster.fsm.write.WriteFixture.SELF;
import static org.pragmatica.aether.deployment.cluster.fsm.write.WriteFixture.commitLeader;
import static org.pragmatica.aether.deployment.cluster.fsm.write.WriteFixture.freshStore;

/// #4333: the leader puts the target of an unowned slice again once per bound (#1109). Those repeats are attempts of one
/// submission while the state the value is made from stays the same, and a new submission once it changed or once the put was
/// applied. Driven through the leader's own gate and clock.
///
/// The leader's store never receives the target here, so its view lags behind the cluster and it keeps repeating. That is the
/// only case in which it repeats a put that is already committed.
class UnownedTargetResubmissionTest {
    private static final Artifact SLICE = Artifact.artifact("com.example:slice-a:1.0.0").unwrap();
    private static final SliceTargetKey TARGET_KEY = SliceTargetKey.sliceTargetKey(SLICE.base());

    private final AtomicLong clock = new AtomicLong(10_000_000L);
    private final KVStore<AetherKey, AetherValue> store = freshStore();
    private final TwoCoreCluster cluster = TwoCoreCluster.alternatingCores(SELF);
    private ClusterDeploymentState.Active active;

    @BeforeEach
    void leaderRefusingAnUnownedSlice() {
        commitLeader(store, SELF, 1);
        active = WriteFixture.active(WriteFixture.activeLeader(new TargetPutsOnly(cluster), store, Set.of(SELF, OTHER), clock::get));
        mirror(1);
        cluster.onEachAttempt(UnownedTargetResubmissionTest::passAMillisecond);
        active.reconcile();
        assertThat(cluster.attempts()).as("control: nothing is put before the bound").isEmpty();
    }

    @Test
    void firstAttemptDeliveredAfterALaterTarget_theLaterTargetStands() {
        cluster.script(Fate.STAYS_PENDING, Fate.COMMITS);
        var later = target(5);

        nextBound(1);
        nextBound(2);
        assertThat(cluster.attempts().get(1).core()).as("control: the repeat went to the other core")
                                                    .isNotEqualTo(cluster.attempts().get(0).core());
        cluster.apply(List.of(put(later)));
        cluster.deliverPending();

        assertThat(cluster.stored(TARGET_KEY)).as("the late first attempt must not overwrite the later target").isEqualTo(later);
        assertSameSubmission(cluster.attempts().subList(0, 2));
        assertThat(cluster.slotCount()).as("the put and the later target took one slot each").isEqualTo(2);
    }

    @Test
    void attemptAfterTheCommit_takesNoSecondSlot() {
        cluster.script(Fate.COMMITS_UNANSWERED);

        nextBound(1);
        nextBound(2);

        assertSameSubmission(cluster.attempts());
        assertThat(cluster.slotCount()).as("the repeat took no slot").isEqualTo(1);
    }

    @Test
    void targetReplacedAfterTheAnsweredCommit_isPutByANewSubmission() {
        nextBound(1);
        awaitForgotten();
        cluster.apply(List.of(put(target(5))));
        nextBound(3);

        assertNewSubmission(cluster.attempts().get(0), cluster.attempts().get(2));
        assertThat(cluster.stored(TARGET_KEY)).as("the new put landed").isEqualTo(valueOf(cluster.attempts().get(2)));
    }

    /// The confirmation comes from a repeat: it ends the submission as the answer of the first attempt would have.
    @Test
    void targetReplacedAfterTheConfirmedCommit_isPutByANewSubmission() {
        cluster.script(Fate.COMMITS_UNANSWERED);

        nextBound(1);
        nextBound(2);
        awaitForgotten();
        cluster.apply(List.of(put(target(5))));
        nextBound(4);

        assertNewSubmission(cluster.attempts().get(0), cluster.attempts().get(3));
        assertThat(cluster.stored(TARGET_KEY)).as("the new put landed").isEqualTo(valueOf(cluster.attempts().get(3)));
    }

    /// #4334: the same submission is refused every time, so the refused one is forgotten and the next bound decides again.
    @Test
    void refusedPut_isForgotten_andTheNextBoundIsANewSubmission() {
        cluster.script(Fate.REFUSED);

        nextBound(1);
        awaitForgotten();
        nextBound(2);

        assertNewSubmission(cluster.attempts().get(0), cluster.attempts().get(1));
        assertThat(cluster.stored(TARGET_KEY)).as("the new put landed").isEqualTo(valueOf(cluster.attempts().get(1)));
    }

    @Test
    void outcomeUnknown_isNotSuccess() {
        assertKeepsTheSubmission(Fate.OUTCOME_UNKNOWN);
    }

    @Test
    void committedButNotReportedApplied_isNotSuccess() {
        assertKeepsTheSubmission(Fate.COMMITTED_NOT_APPLIED);
    }

    @Test
    void changedBlueprint_isANewSubmission() {
        cluster.script(Fate.STAYS_PENDING);

        nextBound(1);
        mirror(3);
        nextBound(2);

        assertNewSubmission(cluster.attempts().get(0), cluster.attempts().get(1));
        assertThat(valueOf(cluster.attempts().get(1)).targetInstances()).as("built from the changed blueprint").isEqualTo(3);
    }

    /// The value the leader last submitted is the other input of the decision: the mirror's blueprint is unchanged here.
    @Test
    void changedLastSubmittedTarget_isANewSubmission() {
        var lastPut = target(4);
        cluster.script(Fate.STAYS_PENDING);

        nextBound(1);
        active.ctx().pendingTargetPuts().put(SLICE.base(), lastPut);
        nextBound(2);

        assertNewSubmission(cluster.attempts().get(0), cluster.attempts().get(1));
        assertThat(valueOf(cluster.attempts().get(1))).isEqualTo(lastPut);
    }

    private void assertKeepsTheSubmission(Fate fate) {
        cluster.script(fate, fate);

        nextBound(1);
        nextBound(2);
        nextBound(3);

        assertSameSubmission(cluster.attempts());
        assertThat(cluster.slotCount()).as("only the third attempt took a slot").isEqualTo(1);
    }

    /// The leader's next repeat, and its answer handled: a promise's continuations run on another thread.
    private void nextBound(int expectedAttempts) {
        clock.addAndGet(active.ctx().awaitedTargetBound().millis());
        active.reconcile();
        assertThat(cluster.attempts()).as("one put per bound").hasSize(expectedAttempts);
        await().pollDelay(Duration.ofMillis(100)).until(() -> true);
    }

    private void awaitForgotten() {
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> submissionInProgress().isEmpty());
        } catch (ConditionTimeoutException _) {
            Assertions.fail("an applied put must be forgotten: " + submissionInProgress());
        }
    }

    private Option<CorrelationId> submissionInProgress() {
        return Option.option(active.ctx().awaitedTargets().get(SLICE))
                     .flatMap(AwaitedTarget::resubmission)
                     .map(resubmission -> resubmission.submissionId());
    }

    private void mirror(int instances) {
        active.blueprints().put(SLICE, Blueprint.blueprint(SLICE, instances, 1, Option.none(), true));
    }

    /// `SliceTargetValue` stamps the wall clock, so a value rebuilt for a repeat differs once a millisecond has passed.
    private static void passAMillisecond() {
        var before = System.currentTimeMillis();

        await().pollInterval(Duration.ofMillis(1)).until(() -> System.currentTimeMillis() > before);
    }

    private static void assertSameSubmission(List<Attempt> attempts) {
        assertThat(attempts).hasSizeGreaterThan(1);
        assertThat(attempts).extracting(Attempt::submissionId).as("one id").containsOnly(attempts.getFirst().submissionId());
        assertThat(attempts).extracting(Attempt::commands).as("one command list").containsOnly(attempts.getFirst().commands());
    }

    private static void assertNewSubmission(Attempt earlier, Attempt later) {
        assertThat(later.submissionId()).as("another id").isNotEqualTo(earlier.submissionId());
        assertThat(later.commands()).as("commands built again").isNotEqualTo(earlier.commands());
    }

    private static SliceTargetValue valueOf(Attempt attempt) {
        return attempt.commands().getFirst() instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof SliceTargetValue value
               ? value
               : Assertions.fail("not a target put: " + attempt.commands());
    }

    private static SliceTargetValue target(int instances) {
        return SliceTargetValue.sliceTargetValue(SLICE.version(), instances, 1, Option.none());
    }

    private static KVCommand<AetherKey> put(SliceTargetValue value) {
        return new KVCommand.Put<>(TARGET_KEY, value);
    }

    /// Hands the plain puts of the slice's target to the two cores; every other write of the leader is accepted and dropped.
    private record TargetPutsOnly(TwoCoreCluster cores) implements ClusterNode<KVCommand<AetherKey>> {
        @Override public NodeId self() {return cores.self();}

        @Override public TopologyManager topologyManager() {return WriteFixture.stubTopologyManager(SELF);}

        @Override public Promise<Unit> start() {return Promise.unitPromise();}

        @Override public Promise<Unit> stop() {return Promise.unitPromise();}

        @Override public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            return apply(CorrelationId.randomCorrelationId(), commands);
        }

        @Override public <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
            return commands.stream().anyMatch(TargetPutsOnly::isTargetPut)
                   ? cores.apply(submissionId, commands)
                   : Promise.success(List.of());
        }

        private static boolean isTargetPut(KVCommand<AetherKey> command) {
            return command instanceof KVCommand.Put<AetherKey, ?> put && put.key().equals(TARGET_KEY);
        }
    }
}
