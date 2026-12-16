// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.Locale;

import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;


/// The global deployment-engine selector of the harness (FSM replacement plan F1 item 7): the system property
/// [#PROPERTY] (`-Daether.deployment.engine=fsm2`) is read by every [EmberCluster] before it constructs any node. Absent
/// or `fsm2` means FSM2, the only engine since the LEGACY engine was removed (#2768; FSM2 default since F6, #2767).
/// Harness-scoped: nothing here reaches a production node.
///
/// `legacy` is refused with its own message naming the removal: a stale `-Daether.deployment.engine=legacy` left in a CI
/// job or a launch script that silently ran FSM2 would report a LEGACY run green while exercising the other engine. A value
/// that names no engine is a failure too, never the default. [EmberCluster] refuses to start on either.
public sealed interface EngineSelector {
    String PROPERTY = "aether.deployment.engine";

    Fn1<Cause, String> UNKNOWN_ENGINE = Causes.forOneValue("-D" + PROPERTY + "=%s names no deployment engine; use fsm2");

    Cause LEGACY_REMOVED = Causes.cause("-D" + PROPERTY
                                        + "=legacy is refused: the legacy deployment engine was removed (#2768); remove the property or use fsm2");

    /// The engine the property selects: absent or blank -> FSM2; `fsm2` in any case; `legacy` fails naming its removal; anything else fails.
    static Result<DeploymentEngine> engine(Option<String> raw) {
        return raw.filter(Verify.Is::notBlank)
                  .map(String::trim)
                  .map(EngineSelector::named)
                  .or(Result.success(DeploymentEngine.FSM2));
    }

    /// [#engine] over this JVM's system property.
    static Result<DeploymentEngine> fromSystemProperty() {
        return engine(Option.option(System.getProperty(PROPERTY)));
    }

    private static Result<DeploymentEngine> named(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "legacy" -> LEGACY_REMOVED.result();
            case "fsm2" -> Result.success(DeploymentEngine.FSM2);
            default -> UNKNOWN_ENGINE.apply(value).result();
        };
    }

    record unused() implements EngineSelector {}
}
