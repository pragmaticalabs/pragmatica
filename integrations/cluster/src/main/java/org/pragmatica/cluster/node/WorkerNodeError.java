// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import org.pragmatica.lang.Cause;


/// Refusals of a [WorkerClusterNode].
public enum WorkerNodeError implements Cause {
    NO_CORE_NODES("A worker needs at least one core node other than itself in its topology configuration"),
    NO_CONSENSUS_ENGINE("A worker has no consensus engine: it applies no commands itself and proposes no leader");
    private final String message;
    WorkerNodeError(String message) {
        this.message = message;
    }
    @Override
    public String message() {
        return message;
    }
}
