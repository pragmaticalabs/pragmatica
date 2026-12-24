// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

/// Where the endpoint of a CLI session came from (#3936). Declared in precedence order: each source is consulted only
/// when every one above it is absent. `--cluster X` is not listed: it is a per-command override of the whole session.
public enum EndpointSource {
    FLAG("-c/--connect"),
    CONFIG("--config"),
    VARIABLE("AETHER_ENDPOINT"),
    CONTEXT("active cluster context"),
    DEFAULT("built-in default");
    private final String label;
    EndpointSource(String label) {
        this.label = label;
    }
    String label() {
        return label;
    }
    /// Nothing the operator typed or exported pins the endpoint, so a REPL session moves with the active context.
    boolean followsContext() {
        return this == CONTEXT || this == DEFAULT;
    }
}
