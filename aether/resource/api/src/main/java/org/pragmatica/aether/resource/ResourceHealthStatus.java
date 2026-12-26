// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.time.Instant;
import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// What [ResourceHealthMonitor] knows about one open resource.
///
/// `section` is the section the resource was first seen under and never changes, so a report made for it can be closed for
/// it; `holders` and `required` follow the slices that hold the resource now. `since` is when `state` was entered. `cause`
/// is the latest failure and is present only in [State#UNHEALTHY]; it can name hosts and users, see
/// [ResourceHealth.Unhealthy].
public record ResourceHealthStatus(Object id,
                                   String section,
                                   String type,
                                   boolean required,
                                   State state,
                                   Instant since,
                                   Option<Cause> cause,
                                   List<ResourceHolder> holders) {
    public enum State {
        /// No check has settled the state yet.
        PENDING,
        /// The resource's type has no health check.
        NOT_CHECKED,
        HEALTHY,
        UNHEALTHY
    }

    public ResourceHealthStatus {
        holders = List.copyOf(holders);
    }

    static ResourceHealthStatus resourceHealthStatus(ProvisionedResource resource,
                                                     String section,
                                                     State state,
                                                     Instant since,
                                                     Option<Cause> cause) {
        return new ResourceHealthStatus(resource.id(),
                                        section,
                                        resource.type(),
                                        resource.required(),
                                        state,
                                        since,
                                        cause,
                                        resource.holders());
    }
}
