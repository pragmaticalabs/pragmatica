// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.slice.kvstore;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AppBlueprintValueTest {
    private static ExpandedBlueprint sampleBlueprint() {
        var bpId = BlueprintId.blueprintId("org.example:test-app:1.0.0").unwrap();
        var artifact = Artifact.artifact("org.example:slice-a:1.0.0").unwrap();
        var slice = ResolvedSlice.resolvedSlice(artifact, 1, false).unwrap();
        return ExpandedBlueprint.expandedBlueprint(bpId, List.of(slice));
    }

    @Test
    void appBlueprintValue_factoryDefaultsRegisterOnlyToFalse() {
        var bp = sampleBlueprint();
        var value = AppBlueprintValue.appBlueprintValue(bp, 1L);

        assertThat(value.blueprint()).isEqualTo(bp);
        assertThat(value.registerOnly()).isFalse();
    }

    @Test
    void appBlueprintValue_factoryWithExplicitRegisterOnlyTrue() {
        var bp = sampleBlueprint();
        var value = AppBlueprintValue.appBlueprintValue(bp, true, 1L);

        assertThat(value.blueprint()).isEqualTo(bp);
        assertThat(value.registerOnly()).isTrue();
    }

    @Test
    void appBlueprintValue_factoryWithExplicitRegisterOnlyFalse() {
        var bp = sampleBlueprint();
        var value = AppBlueprintValue.appBlueprintValue(bp, false, 1L);

        assertThat(value.blueprint()).isEqualTo(bp);
        assertThat(value.registerOnly()).isFalse();
    }

    @Test
    void appBlueprintValue_backwardCompatConstructorDefaultsRegisterOnlyToFalse() {
        var bp = sampleBlueprint();
        var value = AppBlueprintValue.appBlueprintValue(bp, 1L);

        assertThat(value.blueprint()).isEqualTo(bp);
        assertThat(value.registerOnly()).isFalse();
    }

    @Test
    void appBlueprintValue_canonicalConstructorPreservesRegisterOnly() {
        var bp = sampleBlueprint();
        var registerOnlyValue = AppBlueprintValue.appBlueprintValue(bp, true, 1L);
        var activeValue = AppBlueprintValue.appBlueprintValue(bp, false, 1L);

        assertThat(registerOnlyValue.registerOnly()).isTrue();
        assertThat(activeValue.registerOnly()).isFalse();
        assertThat(registerOnlyValue.blueprint()).isEqualTo(activeValue.blueprint());
    }
}
