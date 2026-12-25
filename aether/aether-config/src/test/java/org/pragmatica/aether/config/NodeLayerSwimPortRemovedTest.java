// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// #3899 invariant 5: SWIM shares the UDP port of `[cluster.ports] cluster` with QUIC, so `[worker] swim_port` names nothing. The
/// whole `[worker]` section is refused since #3922; this pins that the refusal still NAMES `swim_port` and its removal, so an
/// operator learns which port to open. PRESENCE is the trigger, not type.
class NodeLayerSwimPortRemovedTest {
    @Test
    void loadFromString_presentSwimPort_isRefused_namingTheRemoval() {
        assertRefusedNamingTheRemoval("6100");
    }

    @Test
    void loadFromString_nonIntegerSwimPort_isStillRefused() {
        for (var literal : new String[]{"3.5", "true", "\"6100\"", "[1, 2]"}) {
            assertRefusedNamingTheRemoval(literal);
        }
    }

    /// Control: the port that replaces it is accepted.
    @Test
    void loadFromString_clusterPort_loads() {
        assertThat(load("[cluster.ports]\ncluster = 6100\n")).isEqualTo("LOADED");
    }

    private static void assertRefusedNamingTheRemoval(String literal) {
        assertThat(load("[worker]\nswim_port = " + literal + "\n")).as("swim_port = " + literal)
                                                                  .contains("[worker]")
                                                                  .contains("swim_port")
                                                                  .contains("removed in rc6")
                                                                  .contains("#3899")
                                                                  .contains("[cluster.ports] cluster");
    }

    private static String load(String toml) {
        return ConfigLoader.loadFromString(toml)
                           .fold(Cause::message, _ -> "LOADED");
    }
}
