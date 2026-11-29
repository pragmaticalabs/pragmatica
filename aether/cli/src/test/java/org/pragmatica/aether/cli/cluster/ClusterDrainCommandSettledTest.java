// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3345, #3413: a drain refused because the node is already winding down treats `SETTLED` like `DRAINING` (the node is draining, its
/// departure push has settled). The cli does not depend on the metrics module that owns the enum, so it matches the wire names and
/// this test pins the literal set of node-reported states with `isDraining()` true: the wire names of `NodeReportedState`
/// (aether/aether-metrics, `NodeReportedState.java`). `NodeReportedStateTest` pins the same literal set against the enum itself,
/// so a state added to one side without the other turns one of the two red.
/// Mutation: drop the `SETTLED` match from `isDrainingState`.
class ClusterDrainCommandSettledTest {
    private static final List<String> NODE_REPORTED_STATES = List.of("SYNCING", "READY", "DRAINING", "SETTLED");
    private static final List<String> DRAINING_WIRE_NAMES = List.of("DRAINING", "SETTLED");

    @Test
    void drainingStateSet_isExactlyTheEnumsDrainingSet() {
        var accepted = NODE_REPORTED_STATES.stream()
                                           .filter(ClusterDrainCommand::isDrainingState)
                                           .toList();

        assertThat(accepted).containsExactlyElementsOf(DRAINING_WIRE_NAMES);
    }

    @Test
    void retiredHeldIsNotADrainingState() {
        assertThat(ClusterDrainCommand.isDrainingState("HELD")).isFalse();
    }
}
