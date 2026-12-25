// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.AetherConfig;
import org.pragmatica.aether.config.ConfigLoader;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateProvider;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/// #4685: every `[timeouts.*]` key set in the file is the value in the node's config, through the path `Main.run` takes.
/// The keys are enumerated from the [TimeoutsConfig] records, never listed by hand: a component whose key is not parsed, or
/// is dropped between the file and the node config, keeps its default and turns this red.
class MainTimeoutsWiringTest {
    private static final String MINIMAL_CLUSTER = """
        [cluster]
        environment = "docker"
        nodes = 3
        """;

    @Test
    void nodeConfig_carriesEveryTimeoutKeySetInTheFile() {
        var defaults = leaves(TimeoutsConfig.timeoutsConfig());
        var configured = new TreeMap<String, Object>();
        defaults.forEach((key, value) -> configured.put(key, shifted(value)));

        assertThat(defaults).as("the enumeration found the records").hasSizeGreaterThan(30);
        assertThat(leaves(nodeConfigFrom(load(toml(configured))).timeouts())).isEqualTo(configured);
    }

    @Test
    void nodeConfig_keepsTheDefaults_whenTheFileSetsNoTimeouts() {
        assertThat(nodeConfigFrom(load("")).timeouts()).isEqualTo(TimeoutsConfig.timeoutsConfig());
    }

    @Test
    void nodeConfig_keepsTheDefaults_whenThereIsNoConfigFile() {
        assertThat(nodeConfigFrom(Option.none()).timeouts()).isEqualTo(TimeoutsConfig.timeoutsConfig());
    }

    /// `section.key` in the file's spelling, to the value the record holds.
    private static Map<String, Object> leaves(TimeoutsConfig timeouts) {
        var found = new TreeMap<String, Object>();

        for (var section : TimeoutsConfig.class.getRecordComponents()) {
            var group = valueOf(section, timeouts);

            for (var key : group.getClass().getRecordComponents()) {
                found.put(snakeCase(section.getName()) + "." + snakeCase(key.getName()), valueOf(key, group));
            }
        }

        return found;
    }

    /// One second (or one retry) past the default: different from it for every key, and it keeps every checked order.
    private static Object shifted(Object value) {
        return switch (value) {
            case TimeSpan span -> span.plus(TimeSpan.timeSpan(1).seconds());
            case Integer count -> count + 1;
            default -> fail("a timeouts key of a type this test cannot set: " + value.getClass());
        };
    }

    /// One table per section: the parser refuses a section written twice.
    private static String toml(Map<String, Object> values) {
        var sections = new TreeMap<String, StringBuilder>();

        values.forEach((path, value) -> sections.computeIfAbsent(path.substring(0, path.indexOf('.')), MainTimeoutsWiringTest::header)
                                                .append(path.substring(path.indexOf('.') + 1))
                                                .append(" = ")
                                                .append(value instanceof TimeSpan span ? "\"" + span.millis() + "ms\"" : value)
                                                .append('\n'));

        return String.join("", sections.values());
    }

    private static StringBuilder header(String section) {
        return new StringBuilder("\n[timeouts.").append(section).append("]\n");
    }

    private static Object valueOf(RecordComponent component, Object owner) {
        try {
            return component.getAccessor().invoke(owner);
        } catch (ReflectiveOperationException e) {
            return fail("cannot read " + component, e);
        }
    }

    private static String snakeCase(String name) {
        return name.replaceAll("([A-Z])", "_$1").toLowerCase();
    }

    private static Option<AetherConfig> load(String toml) {
        return Option.some(ConfigLoader.loadFromString(MINIMAL_CLUSTER + toml)
                                       .onFailure(cause -> fail(cause.message()))
                                       .unwrap());
    }

    private static AetherNodeConfig nodeConfigFrom(Option<AetherConfig> aetherConfig) {
        var self = NodeId.nodeId("main-4685").unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, NodeAddress.nodeAddress("localhost", 8090).unwrap());

        return Main.nodeConfig(self,
                               List.of(selfInfo),
                               AetherNodeConfig.MANAGEMENT_DISABLED,
                               SliceConfig.sliceConfig(),
                               1,
                               aetherConfig,
                               Option.none(),
                               new Main.TlsBundle(TlsConfig.selfSignedMutual(), mock(CertificateProvider.class)),
                               Option.none(),
                               Option.none());
    }
}
