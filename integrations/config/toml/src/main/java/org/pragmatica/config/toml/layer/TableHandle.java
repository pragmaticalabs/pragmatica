// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

/// The one [TableKey]; package-private so only the builder can make it.
record TableHandle(String layer, String scope, String name, Kind kind, String parentScope) implements TableKey {
    static TableHandle tableHandle(String layer, String scope, String name, Kind kind, String parentScope) {
        return new TableHandle(layer, scope, name, kind, parentScope);
    }
}
