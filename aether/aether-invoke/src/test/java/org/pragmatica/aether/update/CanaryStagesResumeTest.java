// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.pragmatica.aether.artifact.ArtifactCodecsSlice;
import org.pragmatica.aether.slice.SliceCodecsSlice;
import org.pragmatica.aether.slice.SliceCodecsSliceApi;
import org.pragmatica.aether.slice.blueprint.BlueprintCodecsSlice;
import org.pragmatica.aether.slice.delegation.DelegationCodecsSlice;
import org.pragmatica.aether.slice.generation.GenerationCodecsSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.KvstoreCodecsSlice;
import org.pragmatica.aether.slice.resource.ResourceCodecsSliceApi;
import org.pragmatica.aether.slice.stream.StreamCodecsSliceApi;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KvstoreCodecs;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SliceCodec.TypeCodec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.CanaryRollouts.CUSTOM_CONFIG;
import static org.pragmatica.aether.update.CanaryRollouts.CUSTOM_STAGES;
import static org.pragmatica.aether.update.CanaryRollouts.activate;
import static org.pragmatica.aether.update.CanaryRollouts.activeManager;
import static org.pragmatica.aether.update.CanaryRollouts.clusterStore;
import static org.pragmatica.aether.update.CanaryRollouts.deactivate;
import static org.pragmatica.aether.update.CanaryRollouts.emptyStore;
import static org.pragmatica.aether.update.CanaryRollouts.leaderChange;
import static org.pragmatica.aether.update.CanaryRollouts.seedAll;
import static org.pragmatica.aether.update.CanaryRollouts.startCanary;
import static org.pragmatica.aether.update.CanaryRollouts.succeeded;
import static org.pragmatica.aether.update.CanaryRollouts.trafficPercent;
import static org.assertj.core.api.Assertions.assertThat;


/// #4401: a canary steps through the stages it was started with, whichever node serves the promote and however the deployment
/// record was brought back. The expected step is always taken from the operator's stages, relative to the committed traffic share, so
/// these tests say nothing about which stage the first promote takes.
class CanaryStagesResumeTest {
    private static final List<Integer> CUSTOM_PERCENTS = CUSTOM_STAGES.stream()
                                                                      .map(CanaryStage::trafficPercent)
                                                                      .toList();

    /// Enough to pass every custom stage but the last, from which any stage list leads to all traffic.
    private static final int STEPS = CUSTOM_STAGES.size() - 1;

    private KVStore<AetherKey, AetherValue> store;
    private DeploymentManager manager;
    private String deploymentId;

    @BeforeEach
    void startedCanary() {
        store = clusterStore();
        manager = activeManager(store);
        deploymentId = startCanary(manager);
    }

    /// Control of the instrument: while one manager serves the canary, every step is one of its own stages.
    @Test
    void promote_sameLeaderThroughout_stepsThroughTheCustomStages() {
        assertThat(walk(UnaryOperator.identity())).isSubsetOf(CUSTOM_PERCENTS).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void promote_afterLeaderChangeToAnotherNode_takesTheNextCustomStage() {
        succeeded(manager.promote(deploymentId));
        var expected = nextCustomPercent();
        var newLeader = leaderChange(manager, store);

        succeeded(newLeader.promote(deploymentId));
        assertThat(trafficPercent(store)).as("traffic share after the new leader's promote").isEqualTo(expected);
    }

    @Test
    void promote_afterDeactivateAndActivateOnTheSameNode_takesTheNextCustomStage() {
        succeeded(manager.promote(deploymentId));
        var expected = nextCustomPercent();

        deactivate(manager);
        activate(manager);
        succeeded(manager.promote(deploymentId));
        assertThat(trafficPercent(store)).as("traffic share after the reactivated manager's promote")
                  .isEqualTo(expected);
    }

    @Test
    void promote_leaderChangeBeforeEveryStep_takesTheSameStepsAsOneLeader() {
        var oneLeader = walk(UnaryOperator.identity());

        startedCanary();
        assertThat(walk(current -> leaderChange(current, store))).as("traffic shares with a leader change before every promote")
                  .isEqualTo(oneLeader);
    }

    /// The observation times are part of the stages too; no promote shows them.
    @Test
    void status_afterLeaderChange_reportsTheStagesTheCanaryWasStartedWith() {
        var resumed = leaderChange(manager, store).status(deploymentId).unwrap();

        assertThat(resumed.strategyConfig()).isEqualTo(CUSTOM_CONFIG);
    }

    /// A cold restart from a backup: the new cluster's manager is active before the restore lands, the entries come out of the backup
    /// document, and the restore hook then calls [DeploymentManager#reloadRestoredState].
    @Test
    void promote_afterRestoreFromBackup_takesTheNextCustomStage() {
        succeeded(manager.promote(deploymentId));
        var expected = nextCustomPercent();
        var restoredStore = emptyStore();
        var restoredManager = activeManager(restoredStore);

        seedAll(restoredStore, throughBackup(store.snapshot()));
        restoredManager.reloadRestoredState();
        succeeded(restoredManager.promote(deploymentId));
        assertThat(trafficPercent(restoredStore)).as("traffic share after the restored cluster's promote")
                  .isEqualTo(expected);
    }

    /// The traffic share after each of [#STEPS] promotes, each one served by what `handover` makes of the manager before it.
    private List<Integer> walk(UnaryOperator<DeploymentManager> handover) {
        var shares = new ArrayList<Integer>();
        var serving = manager;

        for (int step = 0; step < STEPS; step++) {
            serving = handover.apply(serving);
            succeeded(serving.promote(deploymentId));
            shares.add(trafficPercent(store));
        }

        return shares;
    }

    private int nextCustomPercent() {
        var current = trafficPercent(store);

        assertThat(CUSTOM_PERCENTS).as("the canary stands on one of its own stages").contains(current);

        return CUSTOM_PERCENTS.stream()
                              .filter(percent -> percent > current)
                              .findFirst()
                              .orElseThrow();
    }

    private static Map<AetherKey, AetherValue> throughBackup(Map<AetherKey, AetherValue> entries) {
        var codec = BackupEntryCodec.backupEntryCodec(kvCodec());

        return codec.encode(1L, entries)
                    .flatMap(codec::decode)
                    .unwrap()
                    .entries();
    }

    private static SliceCodec kvCodec() {
        var codecs = new ArrayList<TypeCodec<?>>();

        codecs.addAll(ArtifactCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSliceApi.CODECS);
        codecs.addAll(StreamCodecsSliceApi.CODECS);
        codecs.addAll(ResourceCodecsSliceApi.CODECS);
        codecs.addAll(DelegationCodecsSlice.CODECS);
        codecs.addAll(GenerationCodecsSlice.CODECS);
        codecs.addAll(BlueprintCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecs.CODECS);

        return SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), codecs);
    }
}
