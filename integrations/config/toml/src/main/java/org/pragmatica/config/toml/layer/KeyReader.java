// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;


/// How one registered key reads from a [TomlDocument]: always a delegation to a [TomlDocument] getter,
/// so the type-mismatch ledger records exactly what it records for a direct read.
interface KeyReader<T> {
    Option<T> read(TomlDocument document, String section, String key);
}
