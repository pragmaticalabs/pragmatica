// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.List;

import org.pragmatica.config.toml.layer.ConfigLayer;


/// The node layer (`aether.toml`) of the config key registry (#3922): which sections and keys a node's
/// TOML accepts. [#table()] is the declarative key table the layer is built from, one [Row] per registered
/// key (or per whole section or free-form map), so tests and docs read the same table the builder consumes.
///
/// STUB (S1a2, red-first): the table is empty and the layer registers nothing; S1b fills both and makes
/// `ConfigLoader` open its document through [#layer()] before any `populate*` step.
public sealed interface NodeLayer {
    /// The layer name a handle or a refusal carries.
    String NAME = "node";

    /// What a table row says about its scope and key.
    enum Status {
        /// A key a node reads (or that tooling writes for a node to carry); `kind` names its type.
        LIVE,
        /// A key (or, with an empty `key`, a whole section) that was removed; `detail` is the refusal note.
        REMOVED,
        /// A key (or, with an empty `key`, a whole section) that belongs to another layer; `detail` is that layer's name.
        BELONGS_IN,
        /// A free-form map section: every key is accepted, none is typed (S0 has no such section kind yet; S1b1 adds it).
        FREE_MAP
    }

    /// The type a live key is read as.
    enum Kind {
        /// Not a live key (removed, belongs-in, free-form map).
        NONE,
        STRING,
        INT,
        LONG,
        DOUBLE,
        BOOL,
        STRING_LIST,
        /// A duration text such as `30s`.
        TIME_SPAN,
        /// A size text such as `64MB`.
        DATA_SIZE,
        /// A text from a closed set of tokens.
        TOKEN,
        /// A scalar read through its text form, whatever its TOML type.
        RAW
    }

    /// One row of the key table.
    ///
    /// @param scope  a fixed section (`cluster.ports`) or an open-section pattern (`storage.*`)
    /// @param key    the key name; empty for a whole-section or free-form-map row
    /// @param status live, removed, belongs in another layer, or free-form map
    /// @param kind   the type of a live key, else [Kind#NONE]
    /// @param detail the refusal note (removed), the owning layer (belongs in), or the reader (live)
    record Row(String scope, String key, Status status, Kind kind, String detail) {
        public static Row row(String scope, String key, Status status, Kind kind, String detail) {
            return new Row(scope, key, status, kind, detail);
        }
    }

    /// The declarative key table of the node layer.
    static List<Row> table() {
        return List.of();
    }

    /// The node layer, built from [#table()].
    static ConfigLayer layer() {
        return ConfigLayer.builder(NAME).build();
    }

    record unused() implements NodeLayer {}
}
