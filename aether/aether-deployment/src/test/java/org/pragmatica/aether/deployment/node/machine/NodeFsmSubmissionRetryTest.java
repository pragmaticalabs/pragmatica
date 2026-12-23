// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistryValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.StreamRegistryEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.ARTIFACT;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G1;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G2;

/// #4333: consensus recognises a repeated submission only by an equal id over an equal command list. Across the attempts and probes
/// of one write, two consecutive submissions share an id if and only if their lists are equal; a write that is decided again is
/// another submission.
class NodeFsmSubmissionRetryTest {
    private static final StreamRegistryEntry REF = StreamRegistryEntry.blueprint(ResourceAddress.resourceAddress("app:orders:1.0.0").unwrap(),
                                                                                  RetentionPolicy.retentionPolicy(),
                                                                                  Instant.EPOCH);

    private static NodeHarness losing(NodeHarness h, Predicate<NodeFsmEffect.Submit> lost) {
        h.writeScript = submitted -> lost.test(submitted.submit()) ? NodeHarness.WriteMode.LOST : null;

        return h;
    }

    private static boolean writes(NodeFsmEffect.Submit submit, SliceObservedState state) {
        return NodeHarness.putOf(submit).map(row -> row.state() == state).or(false);
    }

    private static boolean removes(NodeFsmEffect.Submit submit) {
        return submit.commands().getFirst() instanceof KVCommand.Remove<?>;
    }

    private static List<NodeFsmEffect.Submit> submits(NodeHarness h, Predicate<NodeFsmEffect.Submit> of) {
        return h.effectsOf(NodeFsmEffect.Submit.class).stream().filter(of).toList();
    }

    private static List<NodeFsmEffect.Submit> attempts(List<NodeFsmEffect.Submit> submits) {
        return submits.stream().filter(submit -> !submit.isProbe()).toList();
    }

    private static List<NodeFsmEffect.Submit> probes(List<NodeFsmEffect.Submit> submits) {
        return submits.stream().filter(NodeFsmEffect.Submit::isProbe).toList();
    }

    private static void assertOneSubmission(List<NodeFsmEffect.Submit> submits) {
        assertThat(submits).extracting(NodeFsmEffect.Submit::submissionId).containsOnly(submits.getFirst().submissionId());
        assertThat(submits).extracting(NodeFsmEffect.Submit::commands).containsOnly(submits.getFirst().commands());
        assertThat(submits).extracting(NodeFsmEffect.Submit::correlation).as("each attempt settles on its own").doesNotHaveDuplicates();
    }

    private static NodeHarness activeWithATopicLeg() {
        return new NodeHarness().script(LocalStep.BUILD_LEGS,
                                        LocalOutcome.done(List.of(NodeHarness.leg(LegCommand.LegKind.TOPIC_SUBSCRIPTION, ARTIFACT))));
    }

    private static NodeHarness allAttempts(NodeHarness h) {
        return h.advance(h.timings.writeAttempts() * h.timings.writeAttemptMs() - 1L);
    }

    @Nested
    class Retry {
        /// Red when a retry mints an id, or stamps or rebuilds its list: the clock moves between the attempts.
        @Test
        void everyAttemptOfAChainWriteWithALeg_isOneSubmission() {
            var h = losing(activeWithATopicLeg(), submit -> writes(submit, SliceObservedState.ACTIVE));

            h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
            allAttempts(h);

            var attempts = attempts(submits(h, submit -> writes(submit, SliceObservedState.ACTIVE)));

            assertThat(attempts).extracting(NodeFsmEffect.Submit::attempt).containsExactly(1, 2, 3);
            assertThat(attempts.getFirst().commands()).as("the row and the leg").hasSize(2);
            assertOneSubmission(attempts);
        }

        @Test
        void everyAttemptOfATombstoneRemove_isOneSubmission() {
            var h = losing(new NodeHarness(), NodeFsmSubmissionRetryTest::removes);

            h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1).goal(ARTIFACT, SliceGoal.UNLOADED, G2);
            h.clearEffects().advance(h.timings.tombstoneGraceMs());
            allAttempts(h);

            var attempts = attempts(submits(h, NodeFsmSubmissionRetryTest::removes));

            assertThat(attempts).extracting(NodeFsmEffect.Submit::attempt).containsExactly(1, 2, 3);
            assertOneSubmission(attempts);
        }

        /// A FAILED cycle retries one submission; the next cycle (N19) stamps the row again, so it is another one.
        @Test
        void everyAttemptOfAFailedRow_isOneSubmission_andTheNextCycleIsAnother() {
            var h = losing(new NodeHarness(), submit -> writes(submit, SliceObservedState.FAILED));

            h.script(LocalStep.LOAD, LocalOutcome.failed(Causes.cause("corrupt jar"))).establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.LOADED, G1);
            h.advance(2 * h.timings.writeAttempts() * h.timings.writeAttemptMs() + h.timings.failedRetryMs() - 1L);

            var attempts = attempts(submits(h, submit -> writes(submit, SliceObservedState.FAILED)));

            assertThat(attempts).extracting(NodeFsmEffect.Submit::attempt).containsExactly(1, 2, 3, 1, 2, 3);
            assertOneSubmission(attempts.subList(0, 3));
            assertOneSubmission(attempts.subList(3, 6));
            assertThat(attempts.get(3).commands()).as("stamped again").isNotEqualTo(attempts.getFirst().commands());
            assertThat(attempts.get(3).submissionId()).isNotEqualTo(attempts.getFirst().submissionId());
        }

        @Test
        void everyWriteOfAChain_isASubmissionOfItsOwn() {
            var h = activeWithATopicLeg().establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
            var writes = h.effectsOf(NodeFsmEffect.Submit.class);

            assertThat(h.observed(ARTIFACT).map(row -> row.state() == SliceObservedState.ACTIVE).or(false)).isTrue();
            assertThat(writes).hasSizeGreaterThan(1);
            assertThat(writes).extracting(NodeFsmEffect.Submit::submissionId).doesNotHaveDuplicates();
        }
    }

    @Nested
    class Probe {
        @Test
        void aProbeOfAWriteWithoutBuilders_isTheSameSubmission() {
            var h = losing(new NodeHarness(), submit -> writes(submit, SliceObservedState.LOADING));

            h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.LOADED, G1);
            allAttempts(h);

            var submits = submits(h, submit -> writes(submit, SliceObservedState.LOADING));

            assertThat(probes(submits)).isNotEmpty();
            assertThat(attempts(submits)).hasSize(3);
            assertOneSubmission(submits);
        }

        @Test
        void aProbeWhoseRebuildChangedNothing_isTheSameSubmission() {
            var h = losing(activeWithATopicLeg(), submit -> writes(submit, SliceObservedState.ACTIVE));

            h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
            allAttempts(h);

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));

            assertThat(h.localRuns).as("the probe rebuilt the legs").filteredOn(run -> run.step() == LocalStep.BUILD_LEGS).hasSizeGreaterThan(1);
            assertThat(probes(submits)).isNotEmpty();
            assertOneSubmission(submits);
        }

        /// The same id over another list would let consensus answer "applied" for commands it never applied.
        @Test
        void aProbeWhoseRebuildChangedTheList_isAnotherSubmission_andSoIsTheNextAttempt() {
            var h = losing(new NodeHarness(), submit -> writes(submit, SliceObservedState.ACTIVE));

            h.scriptWith(LocalStep.DESCRIBE_ACTIVE, () -> LocalOutcome.described(List.of("handle"), List.of(acquire(refCount(h) + 1))));
            h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
            h.applyBatch(List.of(acquire(1).command()));
            allAttempts(h);

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));
            var first = submits.getFirst();

            assertThat(probes(submits)).isNotEmpty().allSatisfy(probe -> {
                assertThat(probe.commands()).as("rebuilt from the newer mirror").isNotEqualTo(first.commands());
                assertThat(probe.submissionId()).isNotEqualTo(first.submissionId());
            });
            assertThat(probes(submits).stream().collect(Collectors.groupingBy(NodeFsmEffect.Submit::attempt)).values())
                    .as("the probes of one attempt rebuilt one list")
                    .hasSize(3)
                    .allSatisfy(ofOneAttempt -> {
                        assertThat(ofOneAttempt).hasSizeGreaterThan(1);
                        assertOneSubmission(ofOneAttempt);
                    });
            assertThat(probes(submits).stream().map(NodeFsmEffect.Submit::submissionId).distinct())
                    .as("each attempt sent its own list in between")
                    .hasSize(3);
            assertThat(attempts(submits)).hasSize(3);
            assertThat(attempts(submits)).extracting(NodeFsmEffect.Submit::commands).containsOnly(first.commands());
            assertThat(attempts(submits)).extracting(NodeFsmEffect.Submit::submissionId).as("a probe sent another list before each retry").doesNotHaveDuplicates();
        }

        /// The mirror moves between the probes. Only the last list is remembered, so a list that returns after another one is a new
        /// decision from a newer mirror.
        @Test
        void aProbeRepeatingTheLastList_isTheSameSubmission_andAListThatReturnsAfterAnotherIsANewOne() {
            var repeated = probesAsTheMirrorMoves(1, 1, 2);
            var returned = probesAsTheMirrorMoves(1, 2, 1);

            assertThat(repeated.get(0).commands()).isEqualTo(repeated.get(1).commands()).isNotEqualTo(repeated.get(2).commands());
            assertThat(repeated.get(1).submissionId()).as("B, B").isEqualTo(repeated.get(0).submissionId());
            assertThat(repeated.get(2).submissionId()).as("B, C").isNotEqualTo(repeated.get(1).submissionId());

            assertThat(returned.get(0).commands()).isEqualTo(returned.get(2).commands()).isNotEqualTo(returned.get(1).commands());
            assertThat(returned).as("B, C, B").extracting(NodeFsmEffect.Submit::submissionId).doesNotHaveDuplicates();
        }

        /// Attempt A, probe B, probe A. Under A's first id consensus could answer the last A from the first one, although B went between.
        @Test
        void aProbeReturningToTheAttemptsListAfterAnother_isANewSubmission() {
            var h = activeLostWithACountedLeg();

            probeWithStoredCount(h, 0, 1);
            probeWithStoredCount(h, 1, 0);

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));

            assertThat(submits).extracting(NodeFsmEffect.Submit::isProbe).containsExactly(false, true, true);
            assertThat(submits.get(2).commands()).as("A, B, A").isEqualTo(submits.get(0).commands()).isNotEqualTo(submits.get(1).commands());
            assertThat(submits).extracting(NodeFsmEffect.Submit::submissionId).doesNotHaveDuplicates();
        }

        /// Attempt A, probe B, attempt A: the next attempt resends its own list, but B was submitted last.
        @Test
        void theNextAttemptAfterAProbeSentAnotherList_isANewSubmission() {
            var h = activeLostWithACountedLeg();

            h.applyBatch(List.of(acquire(1).command()));
            h.advance(h.timings.writeAttemptMs());

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));
            var attempts = attempts(submits);
            var probe = probes(submits).getFirst();

            assertThat(attempts).extracting(NodeFsmEffect.Submit::attempt).containsExactly(1, 2);
            assertThat(attempts.get(1).commands()).as("A, B, A").isEqualTo(attempts.get(0).commands()).isNotEqualTo(probe.commands());
            assertThat(List.of(attempts.get(0), probe, attempts.get(1))).extracting(NodeFsmEffect.Submit::submissionId).doesNotHaveDuplicates();
        }

        /// Attempt A, probe B, probe A, attempt A: the last probe sent the attempt's own list, so the next attempt repeats that probe.
        @Test
        void theNextAttemptAfterAProbeReturnedToItsList_repeatsThatProbe() {
            var h = activeLostWithACountedLeg();

            probeWithStoredCount(h, 0, 1);
            h.applyBatch(List.of(acquire(0).command()));
            h.advance(h.timings.writeAttemptMs() - h.timings.probeDelayAfter(0).unwrap());

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));
            var second = attempts(submits).get(1);
            var lastProbe = submits.get(submits.indexOf(second) - 1);

            assertThat(lastProbe.isProbe()).isTrue();
            assertThat(second.commands()).isEqualTo(lastProbe.commands());
            assertThat(second.submissionId()).isEqualTo(lastProbe.submissionId()).isNotEqualTo(submits.getFirst().submissionId());
        }

        private static NodeHarness activeLostWithACountedLeg() {
            var h = losing(new NodeHarness(), submit -> writes(submit, SliceObservedState.ACTIVE));

            h.scriptWith(LocalStep.DESCRIBE_ACTIVE, () -> LocalOutcome.described(List.of("handle"), List.of(acquire(refCount(h) + 1))));

            return h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        }

        private static void probeWithStoredCount(NodeHarness h, int fired, int count) {
            h.applyBatch(List.of(acquire(count).command()));
            h.advance(h.timings.probeDelayAfter(fired).unwrap());
        }

        /// The probes of the first attempt; before each one the stored count is set to the next of `counts`.
        private static List<NodeFsmEffect.Submit> probesAsTheMirrorMoves(int... counts) {
            var h = activeLostWithACountedLeg();

            for (int fired = 0; fired < counts.length; fired++) {
                probeWithStoredCount(h, fired, counts[fired]);
            }

            var submits = submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));

            assertThat(attempts(submits)).as("still the first attempt").hasSize(1);
            assertThat(probes(submits)).hasSize(counts.length).extracting(NodeFsmEffect.Submit::submissionId).doesNotContain(submits.getFirst().submissionId());

            return probes(submits);
        }

        /// A leg whose value is read from the mirror: the stored count plus one (as in NodeFsmWriteProbeTest).
        private static LegCommand acquire(int count) {
            return LegCommand.legCommand(LegCommand.LegKind.STREAM_REF,
                                         new KVCommand.Put<AetherKey, AetherValue>(StreamRegistryKey.streamRegistryKey(REF.address()),
                                                                                   StreamRegistryValue.streamRegistryValue(REF.withRefCount(count))));
        }

        private static int refCount(NodeHarness h) {
            return h.store.get(StreamRegistryKey.streamRegistryKey(REF.address()))
                    .filter(StreamRegistryValue.class::isInstance)
                    .map(value -> ((StreamRegistryValue) value).entry().refCount())
                    .or(0);
        }
    }

    /// #4334: the state machine refused a submission. Its list is not sent again by an attempt; only probes submit, each a batch built
    /// from the mirror as it is then, under an id that was not refused.
    @Nested
    class Refused {
        @Test
        void aRefusedAttempt_isNotSentAgain_andAProbeRebuildsTheBatchFromTheMirror() {
            var h = scripted(submit -> submit.isProbe() ? NodeHarness.WriteMode.LOST : NodeHarness.WriteMode.REFUSE);

            h.applyBatch(List.of(Probe.acquire(1).command()));
            h.advance(2 * h.timings.writeAttemptMs() - 1L);

            assertOnlyProbesFollow(activeSubmits(h));
        }

        /// The probes of the attempt are spent before the refusal arrives: the next attempt arms a new series.
        @Test
        void anAttemptRefusedAfterItsLastProbe_isFollowedByAProbeStill() {
            var h = scripted(_ -> NodeHarness.WriteMode.LOST);
            var first = activeSubmits(h).getFirst();

            h.applyBatch(List.of(Probe.acquire(1).command()));
            h.advance(h.timings.writeAttemptMs() - 1L);

            var before = activeSubmits(h).size();

            h.feed(NodeHarness.refusalOf(first));
            assertThat(activeSubmits(h)).as("the refusal itself sends nothing").hasSize(before);
            h.advance(h.timings.probeDelayAfter(0).unwrap());

            assertThat(activeSubmits(h)).as("a probe follows").hasSize(before + 1);
            assertOnlyProbesFollow(activeSubmits(h));
        }

        @Test
        void aRefusedProbe_isFollowedByANewSubmission_andTheAttemptsListIsNotSentAgain() {
            var h = scripted(submit -> isFirstProbe(submit) ? NodeHarness.WriteMode.REFUSE : NodeHarness.WriteMode.LOST);

            h.applyBatch(List.of(Probe.acquire(1).command()));
            allAttempts(h);

            var submits = activeSubmits(h);
            var probes = probes(submits);

            assertOnlyProbesFollow(submits);
            assertThat(probes.get(1).commands()).as("control: the mirror did not move between the probes").isEqualTo(probes.get(0).commands());
            assertThat(probes.subList(1, probes.size())).extracting(NodeFsmEffect.Submit::submissionId)
                                                        .as("the refused id is not used again")
                                                        .doesNotContain(probes.getFirst().submissionId());
        }

        /// Both probes carry one id. The first one's answer names an id that was sent again since; it is not sent a third time.
        @Test
        void aProbeRefusedAfterTheNextProbeRepeatedItsId_isFollowedByANewSubmission() {
            var h = scripted(_ -> NodeHarness.WriteMode.LOST);

            h.advance(h.timings.probeDelayAfter(0).unwrap());
            h.advance(h.timings.probeDelayAfter(1).unwrap());

            var submits = activeSubmits(h);

            assertThat(submits).as("control: the attempt and two probes are one submission").hasSize(3);
            assertOneSubmission(submits);
            assertTheNextSubmissionIsNew(h, submits.get(1));
        }

        /// The first attempt ran out unanswered and the second repeated its id; then the first one's answer arrives.
        @Test
        void anAttemptRefusedAfterTheNextAttemptRepeatedItsId_isFollowedByANewSubmission() {
            var h = scripted(_ -> NodeHarness.WriteMode.LOST);

            h.advance(h.timings.writeAttemptMs());

            var submits = activeSubmits(h);

            assertThat(submits.getLast().attempt()).as("control: the second attempt is sent").isEqualTo(2);
            assertOneSubmission(submits);
            assertTheNextSubmissionIsNew(h, submits.getFirst());
        }

        /// The probe's id was minted before the refusal arrived, so it may be below the stamp that refused the attempt.
        @Test
        void anAttemptRefusedAfterAProbeSentAnotherList_isFollowedByANewSubmissionOfThatList() {
            var h = scripted(_ -> NodeHarness.WriteMode.LOST);

            h.applyBatch(List.of(Probe.acquire(1).command()));
            h.advance(h.timings.probeDelayAfter(0).unwrap());

            var submits = activeSubmits(h);

            assertThat(submits).as("control: the attempt and one probe").hasSize(2);
            assertThat(submits.getLast().submissionId()).as("control: another list, another id").isNotEqualTo(submits.getFirst().submissionId());
            assertTheNextSubmissionIsNew(h, submits.getFirst());
        }

        private static void assertTheNextSubmissionIsNew(NodeHarness h, NodeFsmEffect.Submit refused) {
            var before = activeSubmits(h);

            h.feed(NodeHarness.refusalOf(refused));
            h.advance(h.timings.writeAttemptMs());

            var next = activeSubmits(h).get(before.size());

            assertThat(next.commands()).as("control: the list did not change").isEqualTo(before.getLast().commands());
            assertThat(before).extracting(NodeFsmEffect.Submit::submissionId)
                              .as("no id from before the refusal is used again")
                              .doesNotContain(next.submissionId());
        }

        /// A refused write that lands through a probe confirms, and the chain goes on.
        @Test
        void aProbeAcceptedAfterARefusal_confirmsTheWrite() {
            var h = scripted(submit -> submit.isProbe() ? NodeHarness.WriteMode.APPLY : NodeHarness.WriteMode.REFUSE);

            assertThat(h.state(ARTIFACT)).as("control: a refusal is not read as applied").isNotEqualTo(Option.some(SliceObservedState.ACTIVE));
            h.advance(h.timings.probeDelayAfter(0).unwrap());

            assertThat(h.state(ARTIFACT)).isEqualTo(Option.some(SliceObservedState.ACTIVE));
            assertThat(activeSubmits(h)).as("one refused attempt, one probe").hasSize(2);
        }

        private static NodeHarness scripted(Function<NodeFsmEffect.Submit, NodeHarness.WriteMode> ofActive) {
            var h = new NodeHarness();

            h.writeScript = submitted -> writes(submitted.submit(), SliceObservedState.ACTIVE) ? ofActive.apply(submitted.submit()) : null;
            h.scriptWith(LocalStep.DESCRIBE_ACTIVE, () -> LocalOutcome.described(List.of("handle"), List.of(Probe.acquire(Probe.refCount(h) + 1))));

            return h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        }

        private static boolean isFirstProbe(NodeFsmEffect.Submit submit) {
            return submit.attempt() == 1 && submit.probe() == 1;
        }

        private static List<NodeFsmEffect.Submit> activeSubmits(NodeHarness h) {
            return submits(h, submit -> writes(submit, SliceObservedState.ACTIVE));
        }

        private static void assertOnlyProbesFollow(List<NodeFsmEffect.Submit> submits) {
            var first = submits.getFirst();
            var later = submits.subList(1, submits.size());

            assertThat(first.isProbe()).as("control: the first submission is the attempt's").isFalse();
            assertThat(later).as("a probe follows").isNotEmpty().allMatch(NodeFsmEffect.Submit::isProbe);
            assertThat(later).extracting(NodeFsmEffect.Submit::commands).as("the first list is not sent again").doesNotContain(first.commands());
            assertThat(later).extracting(NodeFsmEffect.Submit::submissionId).doesNotContain(first.submissionId());
        }
    }
}
