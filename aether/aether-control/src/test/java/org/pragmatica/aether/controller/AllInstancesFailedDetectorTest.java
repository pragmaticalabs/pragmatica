// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.invoke.SliceFailureEvent;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailed;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailureEnded;
import org.pragmatica.aether.invoke.SliceFailureEvent.Ending;
import org.pragmatica.aether.metrics.ExecutionOutcomeKeys;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #1573: the leader-side verdict over per-window DELTAS of the cumulative pong counters.
class AllInstancesFailedDetectorTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final Artifact V2 = Artifact.artifact("org.test:my-slice:2.0.0").unwrap();
    private static final Artifact V1 = Artifact.artifact("org.test:my-slice:1.0.0").unwrap();
    private static final NodeId A = NodeId.nodeId("node-a").unwrap();
    private static final NodeId B = NodeId.nodeId("node-b").unwrap();
    private static final String METHOD = "doSomething";

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final AtomicBoolean leader = new AtomicBoolean(true);
    private final Map<NodeId, MetricObservation> observations = new HashMap<>();
    private final Map<NodeId, Long> sequences = new HashMap<>();
    private final List<AllInstancesFailed> published = new ArrayList<>();
    private final List<AllInstancesFailureEnded> ended = new ArrayList<>();
    private final Map<Artifact, Set<NodeId>> active = new HashMap<>(Map.of(V2, Set.of(A, B)));
    private AllInstancesFailedDetector detector;

    @BeforeEach
    void setUp() {
        detector = AllInstancesFailedDetector.allInstancesFailedDetector(() -> Map.copyOf(observations),
                                                                         () -> Map.copyOf(active),
                                                                         leader::get,
                                                                         this::capture,
                                                                         clock::get);
    }

    @Test
    void everyHostOnlyDefects_publishesOnce() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 3);
        pong(B, 1, 0, 4);
        tick();
        tick();
        assertThat(published).hasSize(1);
        assertThat(published.getFirst().artifact()).isEqualTo(V2);
        assertThat(published.getFirst().attemptedNodes()).containsExactly(A, B);
    }

    @Test
    void cumulativeTotals_withoutAnyNewDefect_neverPublish() {
        pong(A, 1, 0, 50);
        pong(B, 1, 0, 50);
        tick();
        pong(A, 1, 0, 50);
        pong(B, 1, 0, 50);
        tick();
        assertThat(published).as("old cumulative defects are a baseline, not window activity").isEmpty();
    }

    @Test
    void oneSuccessOnOneHost_noEvent() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 1, 5);
        tick();
        assertThat(published).isEmpty();
    }

    @Test
    void oneHostBelowThreshold_noEvent() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 2);
        tick();
        assertThat(published).isEmpty();
    }

    @Test
    void staleHost_excludesTheVersion() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 5);
        tick();
        published.clear();
        advance(AllInstancesFailedDetector.FRESHNESS.millis() + 1);
        pong(A, 1, 0, 10);
        tick();
        assertThat(published).as("B's pong stopped advancing: undecidable, never a trigger").isEmpty();
    }

    /// v1608 N1: freshness ALONE decides here. `staleHost_excludesTheVersion` publishes (and latches) before B
    /// goes stale, so the latch keeps it green with the freshness check removed. Here nothing has published:
    /// B's defects are inside the window but B's pong stopped advancing before A's defects arrived, so every
    /// other condition holds and only B's staleness keeps the version undecidable.
    @Test
    void staleHostWithDefectsInTheWindow_neverTriggers_whenNothingHasPublishedYet() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(B, 1, 0, 5);
        tick();
        advance(AllInstancesFailedDetector.FRESHNESS.millis() + 1);
        pong(A, 1, 0, 5);
        tick();
        assertThat(published).as("B is stale: its in-window defects must not complete a verdict").isEmpty();
    }

    @Test
    void counterReset_isAFreshBaseline_notANegativeCount() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 5, 0);
        pong(B, 1, 0, 0);
        tick();
        // A restarts within the same incarnation view: its counters drop. The drop must neither count as
        // negative successes (which would erase A's success) nor as defects.
        pong(A, 1, 0, 3);
        pong(B, 1, 0, 3);
        tick();
        assertThat(published).as("A's earlier success is still in the window").isEmpty();
    }

    @Test
    void newIncarnation_isAFreshBaseline() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        observations.put(A, new MetricObservation(2, 1, clock.get(), counts(0, 100)));
        pong(B, 1, 0, 5);
        tick();
        assertThat(published).as("a restarted producer's cumulative defects are not a window delta").isEmpty();
    }

    @Test
    void defectsOutsideTheWindow_areForgotten() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        tick();
        advance(AllInstancesFailedDetector.WINDOW.millis() + 1);
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 5);
        tick();
        assertThat(published).as("A's defects aged out before B's arrived").isEmpty();
    }

    @Test
    void nonLeader_publishesNothing_andForgets() {
        leader.set(false);
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 5);
        tick();
        assertThat(published).isEmpty();
        leader.set(true);
        tick();
        assertThat(published).as("a new leader starts from fresh baselines").isEmpty();
    }

    @Test
    void latch_rearmsAfterTheVerdictClears() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 5);
        tick();
        pong(A, 1, 1, 5);
        tick();
        advance(AllInstancesFailedDetector.WINDOW.millis() + 1);
        pong(A, 1, 1, 10);
        pong(B, 1, 0, 10);
        tick();
        assertThat(published).hasSize(2);
    }

    /// #4061: the alert ends when its method serves again on a hosting node.
    @Test
    void methodServingAgain_endsTheEpisodeOnce() {
        failAll();
        pong(A, 1, 1, 5);
        tick();
        pong(A, 1, 2, 5);
        tick();
        assertThat(ended).containsExactly(endedOf(V2, Ending.SERVING_AGAIN));
    }

    @Test
    void silenceAfterTheFailure_doesNotEndTheEpisode() {
        failAll();
        advance(AllInstancesFailedDetector.WINDOW.millis() + 1);
        tick();
        assertThat(ended).as("no traffic is not recovery").isEmpty();
    }

    @Test
    void successAfterASilentWindow_stillEndsTheEpisode() {
        failAll();
        advance(AllInstancesFailedDetector.WINDOW.millis() + 1);
        tick();
        pong(A, 1, 1, 5);
        tick();
        assertThat(ended).containsExactly(endedOf(V2, Ending.SERVING_AGAIN));
    }

    @Test
    void successOfAnotherMethod_doesNotEndTheEpisode() {
        failAll();
        observations.put(A,
                         new MetricObservation(1,
                                               sequences.merge(A, 1L, Long::sum),
                                               clock.get(),
                                               Map.of(ExecutionOutcomeKeys.successKey(V2, "other"), 3.0)));
        tick();
        observations.put(A,
                         new MetricObservation(1,
                                               sequences.merge(A, 1L, Long::sum),
                                               clock.get(),
                                               Map.of(ExecutionOutcomeKeys.successKey(V2, "other"), 6.0)));
        tick();
        assertThat(ended).isEmpty();
    }

    @Test
    void successOnANodeThatHostsNothing_doesNotEndTheEpisode() {
        var stranger = NodeId.nodeId("node-c").unwrap();

        pong(stranger, 1, 0, 0);
        failAll();
        pong(stranger, 1, 4, 0);
        tick();
        assertThat(ended).isEmpty();
    }

    @Test
    void failingAgainAfterTheEnd_publishesExactlyOneNewEpisode() {
        failAll();
        pong(A, 1, 1, 5);
        tick();
        advance(AllInstancesFailedDetector.WINDOW.millis() + 1);
        pong(A, 1, 1, 10);
        pong(B, 1, 0, 10);
        tick();
        tick();
        assertThat(published).hasSize(2);
        assertThat(ended).hasSize(1);
    }

    @Test
    void leadershipLoss_endsTheEpisodeAsUnobservable_once() {
        failAll();
        leader.set(false);
        tick();
        tick();
        assertThat(ended).containsExactly(endedOf(V2, Ending.LEADERSHIP_LOST));
    }

    /// The rollback case: the failed version has no instance left and the method serves on the previous version.
    @Test
    void failedVersionGone_andMethodServingOnAnotherVersion_endsTheEpisode() {
        failAll();
        active.clear();
        active.put(V1, Set.of(A));
        servedByV1(1);
        tick();
        servedByV1(2);
        tick();
        assertThat(ended).containsExactly(endedOf(V2, Ending.SERVING_AGAIN));
    }

    @Test
    void anotherVersionServing_whileTheFailedOneIsStillHosted_doesNotEndTheEpisode() {
        failAll();
        active.put(V1, Set.of(A));
        servedByV1(1);
        tick();
        servedByV1(2);
        tick();
        assertThat(ended).isEmpty();
    }

    @Test
    void targetRemoved_endsTheEpisodeOnce_andInstancesStillUnloadingRaiseNoNewOne() {
        failAll();
        removeTarget();
        failAll();
        assertThat(ended).containsExactly(endedOf(V2, Ending.UNDEPLOYED));
        assertThat(published).hasSize(1);
    }

    @Test
    void targetSetAgain_theSliceIsDetectedAgain() {
        failAll();
        removeTarget();
        putTarget();
        failAll();
        assertThat(published).hasSize(2);
    }

    /// Stale rows and rows not yet written read like an undeploy; only the target's removal is one.
    @Test
    void staleOrAbsentRowsWithALiveTarget_keepTheEpisodeOpen() {
        putTarget();
        failAll();
        active.clear();
        tick();
        active.put(V2, Set.of());
        advance(AllInstancesFailedDetector.WINDOW.millis());
        tick();
        assertThat(ended).isEmpty();
    }

    private void removeTarget() {
        detector.onSliceTargetRemove(new KVStoreNotification.ValueRemove<>(new KVCommand.Remove<>(SliceTargetKey.sliceTargetKey(V2.base())),
                                                                           Option.empty()));
    }

    private void putTarget() {
        detector.onSliceTargetPut(new KVStoreNotification.ValuePut<>(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(V2.base()),
                                                                                         SliceTargetValue.sliceTargetValue(V2.version(),
                                                                                                                           2, TARGET_OWNER)),
                                                                     Option.empty()));
    }

    private void capture(SliceFailureEvent event) {
        switch (event) {
            case AllInstancesFailed failed -> published.add(failed);
            case AllInstancesFailureEnded end -> ended.add(end);
        }
    }

    private void failAll() {
        pong(A, 1, 0, 0);
        pong(B, 1, 0, 0);
        tick();
        pong(A, 1, 0, 5);
        pong(B, 1, 0, 5);
        tick();
    }

    private void servedByV1(long successes) {
        observations.put(A,
                         new MetricObservation(1,
                                               sequences.merge(A, 1L, Long::sum),
                                               clock.get(),
                                               Map.of(ExecutionOutcomeKeys.successKey(V1, METHOD), (double) successes)));
    }

    private static AllInstancesFailureEnded endedOf(Artifact artifact, Ending ending) {
        return AllInstancesFailureEnded.allInstancesFailureEnded(artifact,
                                                                 MethodName.methodName(METHOD).unwrap(),
                                                                 ending);
    }

    private void tick() {
        detector.tick();
        advance(1_000);
    }

    private void advance(long millis) {
        clock.addAndGet(millis);
    }

    private void pong(NodeId node, long incarnation, long successes, long defects) {
        var sequence = sequences.merge(node, 1L, Long::sum);

        observations.put(node, new MetricObservation(incarnation, sequence, clock.get(), counts(successes, defects)));
    }

    private static Map<String, Double> counts(long successes, long defects) {
        return Map.of(ExecutionOutcomeKeys.successKey(V2, METHOD),
                      (double) successes,
                      ExecutionOutcomeKeys.defectKey(V2, METHOD),
                      (double) defects,
                      "cpu",
                      0.5);
    }
}
