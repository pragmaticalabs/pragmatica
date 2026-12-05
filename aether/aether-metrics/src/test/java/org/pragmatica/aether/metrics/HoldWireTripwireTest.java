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

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #3413 P6 pins of the deleted hold wire (Q3, R3-F5; r3:219-226, r5:885-887). Part A pinned each mechanism's behaviour at the base with an enabled
/// test beside a `@Disabled` one carrying the real assertion; part B deleted the enabled halves and enabled the real ones, which these are.
class HoldWireTripwireTest {
    private static final String HELD_REPORT = "org.pragmatica.cluster.metrics.HeldReport";
    private static final String HELD_END = "org.pragmatica.cluster.metrics.HeldEnd";

    // --- SETTLED replaces HELD (R3-F5) ---

    /// r5:885-887: `SETTLED.isDraining()` and `fromWire("SETTLED") == SETTLED`. Mutation: leave SETTLED out of `isDraining`, or out of `fromWire`.
    @Test
    void settled_isADrainingWireValue() {
        var settled = NodeReportedState.valueOf("SETTLED");

        assertThat(settled.isDraining()).isTrue();
        assertThat(NodeReportedState.fromWire("SETTLED")).isEqualTo(settled);
        assertThat(Arrays.stream(NodeReportedState.values()).map(Enum::name).toList()).doesNotContain("HELD");
    }

    // --- the pong loses its heldReport component (CSM:123) ---

    /// the pong has 15 components, without `heldReport`, ending at `directory` then `reported` (#3413 P7a appended `reported`). Mutation: keep the component.
    @Test
    void pongCarriesNoHeldReport() {
        assertThat(componentNames(ClusterSyncPong.class)).doesNotContain("heldReport")
                                                         .hasSize(15)
                                                         .endsWith("observedDirectoryGeneration", "directory", "reported");
    }

    // --- the types are deleted (HeldReport.java, HeldEnd.java) ---

    @Test
    void heldTypesAreGone() {
        assertThatThrownBy(() -> Class.forName(HELD_REPORT)).isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName(HELD_END)).isInstanceOf(ClassNotFoundException.class);
    }

    // --- the seams with no reader (r3:221) ---

    @Test
    void holdSeamsAreGone() {
        assertThat(methodNames(ClusterSyncCollector.class)).doesNotContain("setHeldReportSupplier");
        assertThat(methodNames(ClusterSyncPongSignalFan.class)).doesNotContain("latestHeldReport");
    }

    // --- tags 2960 and 2961 are retired, never reused (wire-tag-ranges.txt:61) ---

    /// neither name is pinned, and the two tags are unused. A reuse would be a silent wire change for a stale peer.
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
}
