// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #3899 invariant 5: SWIM shares the UDP port of `cluster_port` with QUIC, so `[worker] swim_port` names nothing. A key that
/// stays accepted while changing nothing would let an operator open the wrong firewall rule, so it is refused at parse,
/// naming the removal (the #673 `max_group_size` precedent). PRESENCE is the trigger, not type.
class WorkerConfigLoaderSwimPortRemovedTest {
    @Test
    void loadFromString_presentSwimPort_isRefused_namingTheRemoval() {
        var result = WorkerConfigLoader.loadFromString("""
            [worker]
            core_nodes = ["core-1:localhost:6000"]
            swim_port = 6100
            """);

        result.onSuccess(_ -> fail("swim_port must refuse at parse: the key was removed in #3899"));
        result.onFailure(cause -> assertThat(cause.message()).contains("swim_port")
                                                             .contains("#3899")
                                                             .contains("cluster_port"));
    }

    @Test
    void loadFromString_nonIntegerSwimPort_isStillRefused() {
        for (var literal : new String[]{"3.5", "true", "\"6100\"", "[1, 2]"}) {
            var result = WorkerConfigLoader.loadFromString("""
                [worker]
                core_nodes = ["core-1:localhost:6000"]
                swim_port = %s
                """.formatted(literal));

            result.onSuccess(_ -> fail("swim_port = " + literal + " must refuse at parse: presence is the trigger, not type"));
            result.onFailure(cause -> assertThat(cause.message()).contains("swim_port").contains("#3899"));
        }
    }

    /// Control: the same config without the key parses.
    @Test
    void loadFromString_absentSwimPort_parses() {
        var config = WorkerConfigLoader.loadFromString("""
            [worker]
            core_nodes = ["core-1:localhost:6000"]
            zone = "z1"
            """)
                                       .fold(cause -> fail("must parse: " + cause.message()),
                                             parsed -> parsed);

        assertThat(config.zone()).isEqualTo("z1");
    }
}
