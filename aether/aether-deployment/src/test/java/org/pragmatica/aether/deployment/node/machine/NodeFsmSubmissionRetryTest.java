// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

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
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.ARTIFACT;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G1;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G2;

/// #4333: consensus recognises a repeated submission only by an equal id over an equal command list. Every attempt of one write
/// carries both unchanged; a write that is decided again, or rebuilt from a newer mirror into another list, is another submission.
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
        void aProbeWhoseRebuildChangedTheList_isAnotherSubmission_andTheNextAttemptRepeatsTheFirst() {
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
            assertThat(attempts(submits)).hasSize(3);
            assertOneSubmission(attempts(submits));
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
}
