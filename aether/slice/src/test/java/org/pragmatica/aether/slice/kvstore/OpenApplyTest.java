// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #4395: when the apply record of a blueprint counts as open.
class OpenApplyTest {
    private static final String ATTEMPT = "attempt-2";
    private static final String OLDER = "attempt-1";
    private static final BlueprintId SHOP = BlueprintId.blueprintId("org.example:shop:1.0.0").unwrap();
    private static final DeploymentApplyValue APPLY = DeploymentApplyValue.deploymentApplyValue(SHOP, ATTEMPT, Option.none(), 1L, Map.of());

    // Red when: an apply that has no outcome record yet does not count as open.
    @Test
    void isOpen_withoutAnOutcome() {
        assertThat(OpenApply.isOpen(deploying(ATTEMPT), APPLY, Option.none())).isTrue();
    }

    // Red when: a terminal outcome leaves the apply open, or an outcome in progress closes it.
    @Test
    void isOpen_onlyWhileTheOutcomeOfItsAttemptIsInProgress() {
        for (var status : DeploymentOutcomeStatus.values()) {
            assertThat(OpenApply.isOpen(deploying(ATTEMPT), APPLY, outcome(status, ATTEMPT)))
                    .as("%s", status)
                    .isEqualTo(status == DeploymentOutcomeStatus.IN_PROGRESS);
        }
    }

    // Red when: the terminal outcome of an earlier attempt closes the apply of this one.
    @Test
    void isOpen_besideTheTerminalOutcomeOfAnotherAttempt() {
        assertThat(OpenApply.isOpen(deploying(ATTEMPT), APPLY, outcome(DeploymentOutcomeStatus.SUCCEEDED, OLDER))).isTrue();
    }

    // #4534. Red when: an outcome closes an apply the operator aborted, so the rollback that ends it is never derived.
    @Test
    void isOpen_whenAborted_whateverItsOutcome() {
        for (var status : DeploymentOutcomeStatus.values()) {
            assertThat(OpenApply.isOpen(deploying(ATTEMPT), APPLY.withAbortRequested(), outcome(status, ATTEMPT)))
                    .as("%s", status)
                    .isTrue();
        }
    }

    // Red when: a record that a newer publish of the blueprint left behind counts as open.
    @Test
    void isNotOpen_whenTheBlueprintIsAtAnotherAttempt() {
        assertThat(OpenApply.isOpen(deploying("attempt-3"), APPLY, Option.none())).isFalse();
    }

    // Red when: a blueprint that is registered and not deployed has an open apply.
    @Test
    void isNotOpen_whenTheBlueprintIsOnlyRegistered() {
        assertThat(OpenApply.isOpen(Option.some(blueprint(true, ATTEMPT)), APPLY, Option.none())).isFalse();
    }

    // Red when: a record whose blueprint is gone counts as open.
    @Test
    void isNotOpen_withoutTheBlueprint() {
        assertThat(OpenApply.isOpen(Option.none(), APPLY, Option.none())).isFalse();
    }

    private static Option<AppBlueprintValue> deploying(String attempt) {
        return Option.some(blueprint(false, attempt));
    }

    private static AppBlueprintValue blueprint(boolean registerOnly, String attempt) {
        var slice = ResolvedSlice.resolvedSlice(Artifact.artifact("org.example:orders:1.0.0").unwrap(), 1, false).unwrap();

        return AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(SHOP, List.of(slice)), registerOnly, attempt, 1L);
    }

    private static Option<DeploymentOutcomeValue> outcome(DeploymentOutcomeStatus status, String attempt) {
        return Option.some(new DeploymentOutcomeValue(status, List.of(), "", 1L, 1L, attempt));
    }
}
