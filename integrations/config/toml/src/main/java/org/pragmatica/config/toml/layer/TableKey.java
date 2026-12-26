// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

/// A handle for a registered table: a fixed section, an open (pattern) section, a table array, an
/// inline table or a free-form map section. Made only by the layer's [LayerBuilder].
public sealed interface TableKey permits TableHandle {
    /// What kind of table this handle names.
    enum Kind {
        SECTION,
        OPEN_SECTION,
        TABLE_ARRAY,
        INLINE_TABLE,
        FREE_MAP
    }

    /// The layer whose builder created this handle.
    String layer();
    /// The scope id the handle's columns carry (see [ConfigKey#scope()]).
    String scope();
    /// The registered name: section name, section pattern, array name, or the inline table's key.
    String name();
    /// The kind of table.
    Kind kind();
    /// The scope the handle can be read from: its own for a section, the enclosing scope for an inline table.
    String parentScope();
}
