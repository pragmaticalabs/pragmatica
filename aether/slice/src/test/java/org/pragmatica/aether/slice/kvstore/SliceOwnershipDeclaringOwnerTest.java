// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership.Declarer;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// Which version of a blueprint a new slice target names. Each case holds for both orders the records can be read in.
class SliceOwnershipDeclaringOwnerTest {
    private static final Artifact SLICE_V1 = Artifact.artifact("org.test:my-slice:1.0.0").unwrap();
    private static final Artifact SLICE_V2 = Artifact.artifact("org.test:my-slice:2.0.0").unwrap();

    @Test
    void declaringOwner_deployingVersionDeclaresAnotherArtifact_isStillPreferredToARegisteredOne() {
        assertOwner("org.test:shop:1.0.0",
                    declarer("org.test:shop:1.0.0", SLICE_V2, false),
                    declarer("org.test:shop:2.0.0", SLICE_V1, true));
    }

    @Test
    void declaringOwner_lowerVersionDeclaresTheArtifact_isPreferredToAHigherOne() {
        assertOwner("org.test:shop:1.0.0",
                    declarer("org.test:shop:1.0.0", SLICE_V1, false),
                    declarer("org.test:shop:2.0.0", SLICE_V2, false));
    }

    @Test
    void declaringOwner_sameArtifact_isTheHighestVersionByNumber() {
        assertOwner("org.test:shop:10.0.0",
                    declarer("org.test:shop:9.0.0", SLICE_V1, false),
                    declarer("org.test:shop:10.0.0", SLICE_V1, false));
    }

    /// The version comparison ignores the case of a qualifier, so these two are equal in it and only the id tells them apart.
    @Test
    void declaringOwner_versionsThatCompareEqual_isTheLastIdInEitherOrder() {
        assertOwner("org.test:shop:1.0.0-rc1",
                    declarer("org.test:shop:1.0.0-RC1", SLICE_V1, false),
                    declarer("org.test:shop:1.0.0-rc1", SLICE_V1, false));
    }

    @Test
    void declaringOwner_noDeclarerOrSeveralBlueprints_isNone() {
        assertThat(SliceOwnership.declaringOwner(List.of(), SLICE_V1)).isEqualTo(Option.none());
        assertThat(SliceOwnership.declaringOwner(List.of(declarer("org.test:shop:1.0.0", SLICE_V1, false),
                                                         declarer("org.test:billing:1.0.0", SLICE_V1, false)),
                                                 SLICE_V1)).isEqualTo(Option.none());
    }

    private static void assertOwner(String expected, Declarer one, Declarer other) {
        var owner = Option.some(BlueprintId.blueprintId(expected).unwrap());

        assertThat(SliceOwnership.declaringOwner(List.of(one, other), SLICE_V1)).isEqualTo(owner);
        assertThat(SliceOwnership.declaringOwner(List.of(other, one), SLICE_V1)).isEqualTo(owner);
    }

    private static Declarer declarer(String blueprint, Artifact slice, boolean registerOnly) {
        var id = BlueprintId.blueprintId(blueprint).unwrap();
        var resolved = ResolvedSlice.resolvedSlice(slice, 3, false).unwrap();

        return Declarer.declarer(AppBlueprintKey.appBlueprintKey(id),
                                 AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(id, List.of(resolved)),
                                                                     registerOnly,
                                                                     1L));
    }
}
