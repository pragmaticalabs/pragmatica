// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.deployment.cluster;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BlueprintAtomicityTest {
    @Nested
    class DeploymentAtomicityParsingTests {
        @Test
        void parse_allOrNothing_kebabCase() {
            assertThat(DeploymentAtomicity.parse("all-or-nothing"))
                .isEqualTo(DeploymentAtomicity.ALL_OR_NOTHING);
        }

        @Test
        void parse_allOrNothing_snakeCase() {
            assertThat(DeploymentAtomicity.parse("ALL_OR_NOTHING"))
                .isEqualTo(DeploymentAtomicity.ALL_OR_NOTHING);
        }

        @Test
        void parse_bestEffort_kebabCase() {
            assertThat(DeploymentAtomicity.parse("best-effort"))
                .isEqualTo(DeploymentAtomicity.BEST_EFFORT);
        }

        @Test
        void parse_bestEffort_snakeCase() {
            assertThat(DeploymentAtomicity.parse("BEST_EFFORT"))
                .isEqualTo(DeploymentAtomicity.BEST_EFFORT);
        }

        @Test
        void parse_null_defaultsToAllOrNothing() {
            assertThat(DeploymentAtomicity.parse(null))
                .isEqualTo(DeploymentAtomicity.ALL_OR_NOTHING);
        }

        @Test
        void parse_empty_defaultsToAllOrNothing() {
            assertThat(DeploymentAtomicity.parse(""))
                .isEqualTo(DeploymentAtomicity.ALL_OR_NOTHING);
        }

        @Test
        void parse_unknown_defaultsToAllOrNothing() {
            assertThat(DeploymentAtomicity.parse("unknown"))
                .isEqualTo(DeploymentAtomicity.ALL_OR_NOTHING);
        }
    }
}
