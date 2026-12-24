// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AlertThresholdKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AlertThresholdValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4061: removing a threshold or losing a node ends the alerts no later evaluation could clear.
class ThresholdRemovalAlertTest {
    private static final String METRIC = "cpu.usage";
    private static final String OTHER = "memory.usage";
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");

    private final List<ClusterEvent> events = new CopyOnWriteArrayList<>();
    private AlertManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        manager = AlertManager.readOnly((KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
        manager.bindEventSink(events::add, HlcClock.hlcClock(NODE_A));
    }

    @Test
    void removingTheThreshold_endsThatMetricsAlertsOnly() {
        putThreshold(METRIC);
        putThreshold(OTHER);
        manager.checkThreshold(METRIC, NODE_A, 0.95);
        manager.checkThreshold(METRIC, NODE_B, 0.75);
        manager.checkThreshold(OTHER, NODE_A, 0.95);
        assertThat(listedMetrics()).containsExactlyInAnyOrder(METRIC, METRIC, OTHER);
        removeThreshold(METRIC);
        assertThat(listedMetrics()).containsExactly(OTHER);
        assertThat(clears()).hasSize(2)
                  .allSatisfy(event -> assertThat(event.details()).containsEntry("metric", METRIC)
                                                 .containsEntry("reason", "threshold_removed"));
    }

    @Test
    void thresholdSetAgain_raisesANewAlert() {
        putThreshold(METRIC);
        manager.checkThreshold(METRIC, NODE_A, 0.95);
        removeThreshold(METRIC);
        putThreshold(METRIC);
        manager.checkThreshold(METRIC, NODE_A, 0.95);
        assertThat(events).filteredOn(ClusterEvent.ThresholdBreached.class::isInstance).hasSize(2);
        assertThat(listedMetrics()).containsExactly(METRIC);
    }

    /// Order of the race: the tick reads the threshold, the removal commits and sweeps, the tick records its alert.
    @Test
    void tickThatReadTheThresholdBeforeItsRemoval_leavesNothingListed() {
        putThreshold(METRIC);
        removeThreshold(METRIC);
        manager.evaluateThreshold(new AlertManager.Threshold(0.7, 0.9), METRIC, NODE_A, 0.95);
        assertThat(listedMetrics()).isEmpty();
        assertThat(clears()).hasSize(1);
    }

    @Test
    void departedNode_endsItsAlertsOnly_withTheReason() {
        putThreshold(METRIC);
        manager.checkThreshold(METRIC, NODE_A, 0.95);
        manager.checkThreshold(METRIC, NODE_B, 0.95);
        manager.onNodeDeparted(NODE_A);
        manager.checkThreshold(METRIC, NODE_A, 0.95);
        assertThat(manager.activeAlertCount()).isEqualTo(1);
        assertThat(events).filteredOn(ClusterEvent.ThresholdBreached.class::isInstance).hasSize(2);
        assertThat(clears()).hasSize(1)
                  .allSatisfy(event -> assertThat(event.details()).containsEntry("nodeId",
                                                                                 NODE_A.id())
                                                 .containsEntry("reason", "node_departed"));
    }

    /// Order of the race: the tick passes the departed check, the departure sweeps, the tick records its alert.
    @Test
    void tickThatPassedTheDepartedCheckBeforeTheDeparture_leavesNothingListed() {
        putThreshold(METRIC);
        manager.onNodeDeparted(NODE_A);
        manager.evaluateThreshold(new AlertManager.Threshold(0.7, 0.9), METRIC, NODE_A, 0.95);
        assertThat(listedMetrics()).isEmpty();
        assertThat(clears()).hasSize(1);
    }

    private void putThreshold(String metric) {
        manager.onAlertThresholdPut(new KVStoreNotification.ValuePut<>(new KVCommand.Put<>(new AlertThresholdKey(metric),
                                                                                           AlertThresholdValue.alertThresholdValue(metric,
                                                                                                                                   0.7,
                                                                                                                                   0.9)),
                                                                       Option.empty()));
    }

    private void removeThreshold(String metric) {
        manager.onAlertThresholdRemove(new KVStoreNotification.ValueRemove<>(new KVCommand.Remove<>(new AlertThresholdKey(metric)),
                                                                             Option.empty()));
    }

    private List<String> listedMetrics() {
        return manager.activeAlertsAsList()
                      .await(timeSpan(10).seconds())
                      .unwrap()
                      .stream()
                      .map(AlertManager.AlertView::metric)
                      .toList();
    }

    private List<ClusterEvent> clears() {
        return events.stream()
                     .filter(ClusterEvent.ThresholdCleared.class::isInstance)
                     .toList();
    }
}
