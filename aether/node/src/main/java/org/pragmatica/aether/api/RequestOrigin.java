// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.HashMap;
import java.util.Map;

import org.pragmatica.aether.http.handler.security.Principal;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.invoke.InvocationContext;


/// #2356: who asked and under which request id, as every management event records it. A request with no authenticated
/// principal (security off) is recorded as anonymous. An action the node takes on its own is recorded under a [SystemActor].
public record RequestOrigin(String actor, String requestId) {
    public static RequestOrigin requestOrigin(String actor, String requestId) {
        return new RequestOrigin(actor, requestId);
    }

    /// The parts of a node that act with no request behind them.
    public enum SystemActor {
        NODE_REPLACEMENT("system:node-replacement"),
        RETENTION_WATCH("system:retention-watch");

        private final String actorName;

        SystemActor(String actorName) {
            this.actorName = actorName;
        }
    }

    /// The origin of one action the node takes on its own: the acting part of the node, and a request id of its own.
    public static RequestOrigin systemOrigin(SystemActor actor) {
        return requestOrigin(actor.actorName, InvocationContext.generateRequestId());
    }

    /// Call on the dispatching thread only: both bindings are scoped values and are gone in an asynchronous continuation.
    public static RequestOrigin current() {
        return requestOrigin(SecurityContextHolder.currentContext()
                                                  .map(context -> context.principal()
                                                                         .value())
                                                  .or(Principal.ANONYMOUS.value()),
                             InvocationContext.currentRequestId().or(""));
    }

    /// The details of an event, with this origin added.
    public Map<String, String> addedTo(Map<String, String> details) {
        var result = new HashMap<>(details);

        result.put("requestedBy", actor);
        result.put("requestId", requestId);

        return Map.copyOf(result);
    }
}
