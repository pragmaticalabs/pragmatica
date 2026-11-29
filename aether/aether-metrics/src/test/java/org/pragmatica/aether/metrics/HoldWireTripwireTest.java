// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;

import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.serialization.SystemTags;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #3413 P6 tripwires for the deletion of the hold wire (Q3, R3-F5; r3:219-226, r5:885-887). Each mechanism has a pair: the ENABLED test asserts
/// today's behaviour and goes red when the deletion lands, the `@Disabled` test beside it carries the real assertion and is enabled in part B.
/// Part B deletes the enabled half and removes the `@Disabled` from the other.
class HoldWireTripwireTest {
    private static final String HELD_REPORT = "org.pragmatica.cluster.metrics.HeldReport";
    private static final String HELD_END = "org.pragmatica.cluster.metrics.HeldEnd";

    // --- SETTLED replaces HELD (R3-F5) ---

    @Test
    void today_settledIsNotAState_andHeldIs() {
        assertThat(Arrays.stream(NodeReportedState.values()).map(Enum::name).toList())
            .as("P6 tripwire: SETTLED is not a state yet; part B replaces HELD by it")
            .containsExactly("SYNCING", "READY", "DRAINING", "HELD");
        assertThat(NodeReportedState.fromWire("SETTLED")).as("an unknown wire name folds to SYNCING today").isEqualTo(NodeReportedState.SYNCING);
    }

    /// Real assertion (r5:885-887): `SETTLED.isDraining()` and `fromWire("SETTLED") == SETTLED`. Mutation: leave SETTLED out of `isDraining`, or out of `fromWire`.
    @Disabled("#3413 P6 part B: enable when SETTLED replaces HELD")
    @Test
    void settled_isADrainingWireValue() {
        var settled = NodeReportedState.valueOf("SETTLED");

        assertThat(settled.isDraining()).isTrue();
        assertThat(NodeReportedState.fromWire("SETTLED")).isEqualTo(settled);
        assertThat(Arrays.stream(NodeReportedState.values()).map(Enum::name).toList()).doesNotContain("HELD");
    }

    // --- the pong loses its heldReport component (CSM:123) ---

    @Test
    void today_pongCarriesHeldReport() {
        assertThat(componentNames(ClusterSyncPong.class)).as("P6 tripwire: the pong's last component is the held report today")
                                                         .endsWith("observedDirectoryGeneration", "directory", "heldReport");
    }

    /// Real assertion: the pong ends at `directory`, 14 components. Mutation: keep the component.
    @Disabled("#3413 P6 part B: enable when the held report leaves the pong")
    @Test
    void pongCarriesNoHeldReport() {
        assertThat(componentNames(ClusterSyncPong.class)).doesNotContain("heldReport")
                                                         .hasSize(14)
                                                         .endsWith("observedDirectoryGeneration", "directory");
    }

    // --- the types are deleted (HeldReport.java, HeldEnd.java) ---

    @Test
    void today_heldTypesExist() {
        assertThat(loads(HELD_REPORT)).as("P6 tripwire").isTrue();
        assertThat(loads(HELD_END)).as("P6 tripwire").isTrue();
    }

    @Disabled("#3413 P6 part B: enable when HeldReport and HeldEnd are deleted")
    @Test
    void heldTypesAreGone() {
        assertThatThrownBy(() -> Class.forName(HELD_REPORT)).isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName(HELD_END)).isInstanceOf(ClassNotFoundException.class);
    }

    // --- the seams with no reader (r3:221) ---

    @Test
    void today_holdSeamsAreDeclared() {
        assertThat(methodNames(ClusterSyncCollector.class)).as("P6 tripwire").contains("setHeldReportSupplier");
        assertThat(methodNames(ClusterSyncPongSignalFan.class)).as("P6 tripwire").contains("latestHeldReport");
    }

    @Disabled("#3413 P6 part B: enable when both seams are deleted")
    @Test
    void holdSeamsAreGone() {
        assertThat(methodNames(ClusterSyncCollector.class)).doesNotContain("setHeldReportSupplier");
        assertThat(methodNames(ClusterSyncPongSignalFan.class)).doesNotContain("latestHeldReport");
    }

    // --- tags 2960 and 2961 are retired, never reused (wire-tag-ranges.txt:61) ---

    @Test
    void today_tags2960And2961AreHeldTypes() {
        assertThat(SystemTags.tagFor(HELD_REPORT)).as("P6 tripwire").isEqualTo(2960);
        assertThat(SystemTags.tagFor(HELD_END)).as("P6 tripwire").isEqualTo(2961);
    }

    /// Real assertion: neither name is pinned, and the two tags are unused. A reuse would be a silent wire change for a stale peer.
    @Disabled("#3413 P6 part B: enable when the tags are retired")
    @Test
    void tags2960And2961AreRetired() {
        assertThat(SystemTags.tagFor(HELD_REPORT)).isEqualTo(SystemTags.NOT_PINNED);
        assertThat(SystemTags.tagFor(HELD_END)).isEqualTo(SystemTags.NOT_PINNED);
        assertThat(SystemTags.TAGS.values()).doesNotContain(2960, 2961);
    }

    private static List<String> componentNames(Class<? extends Record> type) {
        return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
    }

    private static List<String> methodNames(Class<?> type) {
        return Arrays.stream(type.getMethods()).map(Method::getName).toList();
    }

    private static boolean loads(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (ClassNotFoundException _) {
            return false;
        }
    }
}
