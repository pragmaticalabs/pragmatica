// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.lang.Option;


/// What [BlueprintService#abort] found or did (#4534). Only [Aborted] and [Pending] leave the abort mark committed; the others changed nothing.
public sealed interface AbortResult {
    /// The rollback committed. `restored` is the version that came back, none when the first deployment of the application was aborted.
    record Aborted(BlueprintId id, String attempt, Option<BlueprintId> restored) implements AbortResult {
        public static Aborted aborted(BlueprintId id, String attempt, Option<BlueprintId> restored) {
            return new Aborted(id, attempt, restored);
        }
    }

    /// The mark is committed and the rollback is not: it waits for the end of the rolling updates of `rollingUpdates`, or, when that is empty,
    /// for the leader to commit it.
    record Pending(BlueprintId id, String attempt, List<ArtifactBase> rollingUpdates) implements AbortResult {
        public static Pending pending(BlueprintId id, String attempt, List<ArtifactBase> rollingUpdates) {
            return new Pending(id, attempt, List.copyOf(rollingUpdates));
        }
    }

    /// An earlier abort ended the attempt. A repeated request counts as a success.
    record AlreadyAborted(BlueprintId id, String attempt) implements AbortResult {
        public static AlreadyAborted alreadyAborted(BlueprintId id, String attempt) {
            return new AlreadyAborted(id, attempt);
        }
    }

    /// Another version or attempt of the application is open.
    record StaleAttempt(BlueprintId openId, String openAttempt) implements AbortResult {
        public static StaleAttempt staleAttempt(BlueprintId openId, String openAttempt) {
            return new StaleAttempt(openId, openAttempt);
        }
    }

    /// No deployment of the application is open. `ended` is the terminal outcome of the named attempt, none when it is not known.
    record NothingOpen(Option<DeploymentOutcomeValue> ended) implements AbortResult {
        public static NothingOpen nothingOpen(Option<DeploymentOutcomeValue> ended) {
            return new NothingOpen(ended);
        }
    }

    /// Neither a blueprint nor an outcome is committed under the id.
    record UnknownBlueprint(BlueprintId id) implements AbortResult {
        public static UnknownBlueprint unknownBlueprint(BlueprintId id) {
            return new UnknownBlueprint(id);
        }
    }
}
