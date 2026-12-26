// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import org.pragmatica.lang.Unit;


/// Told by [ResourceHealthMonitor] when a resource changes. For one resource the calls come one at a time and in order. The
/// next check of the resource waits for the call to return.
@FunctionalInterface
public interface ResourceHealthListener {
    enum Change {
        /// The resource failed [ResourceHealthMonitor#FAILURES_TO_UNHEALTHY] checks in a row.
        UNHEALTHY,
        /// An unhealthy resource answered again.
        RECOVERED,
        /// An unhealthy resource is no longer open: nothing will report its recovery.
        RELEASED
    }

    Unit changed(Change change, ResourceHealthStatus status);
}
