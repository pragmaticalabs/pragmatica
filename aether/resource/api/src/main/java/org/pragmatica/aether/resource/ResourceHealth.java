// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import org.pragmatica.lang.Cause;


/// What one health check of a provisioned resource found, as answered by [ResourceFactory#health].
///
/// It describes the resource, never the node: a shared database that dies is unhealthy on every node at once, so this
/// answer must not reach node state, placement, membership or liveness.
public sealed interface ResourceHealth {
    /// The factory has no health check for this resource type. It says nothing about the resource.
    record NotChecked() implements ResourceHealth {
        public static NotChecked notChecked() {
            return new NotChecked();
        }
    }

    /// The resource answered.
    record Healthy() implements ResourceHealth {
        public static Healthy healthy() {
            return new Healthy();
        }
    }

    /// The resource did not answer, or answered with a failure. `cause` can name hosts and users: it is for operators and
    /// must not be shown to a caller who is not logged in.
    record Unhealthy(Cause cause) implements ResourceHealth {
        public static Unhealthy unhealthy(Cause cause) {
            return new Unhealthy(cause);
        }
    }
}
