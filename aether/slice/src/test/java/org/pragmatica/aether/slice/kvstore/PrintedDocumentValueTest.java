// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The printed form of a value that holds a configuration document gives the length of the document, not its text.
class PrintedDocumentValueTest {
    private static final String DOCUMENT = "[jwt]\nsecret = \"MARK7\"\n";

    @Test
    void clusterConfiguration_isPrintedWithoutItsDocument() {
        var value = ClusterConfigValue.clusterConfigValue(DOCUMENT, "prod", "1.0.0", List.of(), 3, 5, "docker", 7L, 11L);

        assertThat(value.tomlContent()).isEqualTo(Option.some(DOCUMENT));
        assertThat(new KVCommand.Put<>(ClusterConfigKey.CURRENT, value).toString()).contains("clusterName=prod")
                                                               .contains("configVersion=7")
                                                               .contains(DOCUMENT.length() + " characters")
                                                               .doesNotContain("MARK7");
    }

    @Test
    void blueprint_isPrintedWithoutItsResourcesDocument() {
        var id = BlueprintId.blueprintId("org.example:orders-app:1.2.3").unwrap();
        var blueprint = ExpandedBlueprint.expandedBlueprint(id, List.of(), Option.some(DOCUMENT));
        var value = AppBlueprintValue.appBlueprintValue(blueprint, 11L);

        assertThat(value.blueprint().resourcesConfig()).isEqualTo(Option.some(DOCUMENT));
        assertThat(value.toString() + blueprint).contains("orders-app")
                                               .contains(DOCUMENT.length() + " characters")
                                               .doesNotContain("MARK7");
    }
}
