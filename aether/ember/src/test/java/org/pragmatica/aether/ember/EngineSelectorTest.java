// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// The global engine selector (FSM plan F1 item 7; default FSM2 since F6, #2767; LEGACY removed, #2768). A run is only evidence of the engine it
/// names if a typo cannot run the default: an unknown value fails, `legacy` fails with its own message naming the removal (never the generic
/// unknown-engine text, never a silent FSM2), and a cluster built under either refuses to start.
class EngineSelectorTest {
    @Test
    void engine_isFsm2_whenThePropertyIsAbsentOrBlank() {
        assertThat(EngineSelector.engine(Option.none())).isEqualTo(Result.success(DeploymentEngine.FSM2));
        assertThat(EngineSelector.engine(Option.some("  "))).isEqualTo(Result.success(DeploymentEngine.FSM2));
    }

    @Test
    void engine_namesFsm2_inAnyCase() {
        assertThat(EngineSelector.engine(Option.some("fsm2")).unwrap()).isEqualTo(DeploymentEngine.FSM2);
        assertThat(EngineSelector.engine(Option.some(" FSM2 ")).unwrap()).isEqualTo(DeploymentEngine.FSM2);
    }

    @Test
    void engine_refusesLegacy_namingTheRemoval_inAnyCase() {
        for (var raw : new String[] {"legacy", " Legacy ", "LEGACY"}) {
            var selected = EngineSelector.engine(Option.some(raw));

            assertThat(selected.isFailure()).as("'%s' must not select an engine", raw).isTrue();
            selected.onFailure(cause -> assertThat(cause.message()).contains("removed")
                                                                   .contains("legacy")
                                                                   .contains(EngineSelector.PROPERTY)
                                                                   .doesNotContain("names no deployment engine"));
        }
    }

    @Test
    void engine_fails_onAValueThatNamesNoEngine() {
        var selected = EngineSelector.engine(Option.some("fms2"));

        assertThat(selected.isFailure()).as("a misspelt engine never runs the default").isTrue();
        selected.onFailure(cause -> assertThat(cause.message()).contains("fms2")
                                                               .contains(EngineSelector.PROPERTY));
    }

    @Test
    void cluster_refusesToStart_whenThePropertyNamesNoEngine() {
        assertClusterRefusesToStart("fms2");
    }

    @Test
    void cluster_refusesToStart_whenThePropertyIsLegacy() {
        assertClusterRefusesToStart("legacy");
    }

    private static void assertClusterRefusesToStart(String propertyValue) {
        var previous = System.getProperty(EngineSelector.PROPERTY);

        System.setProperty(EngineSelector.PROPERTY, propertyValue);
        try {
            var cluster = EmberCluster.emberCluster(3);

            assertThat(cluster.start()
                              .await()
                              .isFailure()).as("start refused before any node is created")
                                           .isTrue();
            assertThat(cluster.status()
                              .nodes()).isEmpty();
        } finally {
            Option.option(previous)
                  .onPresent(value -> System.setProperty(EngineSelector.PROPERTY, value))
                  .onEmpty(() -> System.clearProperty(EngineSelector.PROPERTY));
        }
    }
}
