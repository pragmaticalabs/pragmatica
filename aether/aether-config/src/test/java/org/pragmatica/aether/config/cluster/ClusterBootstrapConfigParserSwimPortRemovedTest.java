// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #3899 invariant 5: `[operations.ports] swim` names nothing now that SWIM shares the cluster UDP port with QUIC, so a config
/// that still sets it is refused (PF-39) rather than silently ignored.
class ClusterBootstrapConfigParserSwimPortRemovedTest {
    private static final String BASE = """
        config_version = "1.0.0"

        [cluster]
        name = "swim-port-removed"
        version = "1.0.0"

        [source.local]
        type = "forge"

        [source.local.core]
        count = 3
        """;

    @Test
    void parse_swimPortPresent_isRefused_namingTheRemoval() {
        var result = ClusterBootstrapConfigParser.parse(BASE + """

            [operations.ports]
            cluster = 8090
            swim = 8190
            """);

        result.onSuccess(_ -> fail("[operations.ports] swim must refuse at parse: the key was removed in #3899"));
        result.onFailure(cause -> assertThat(cause.message()).contains("PF-39").contains("swim").contains("#3899"));
    }

    @Test
    void parse_swimPortAbsent_parsesAndMapsThreePorts() {
        var result = ClusterBootstrapConfigParser.parse(BASE + """

            [operations.ports]
            cluster = 8091
            """);

        result.onFailure(cause -> fail("control must parse: " + cause.message()));
        result.onSuccess(config -> assertThat(config.operations().ports().cluster()).isEqualTo(8091));
    }
}
