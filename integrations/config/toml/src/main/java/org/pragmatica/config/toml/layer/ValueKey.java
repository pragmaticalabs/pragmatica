// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;


/// The one [ConfigKey]; package-private so only the builder can make it.
record ValueKey<T>(String layer, String scope, String name, KeyReader<T> reader) implements ConfigKey<T> {
    static <T> ValueKey<T> valueKey(String layer, String scope, String name, KeyReader<T> reader) {
        return new ValueKey<>(layer, scope, name, reader);
    }

    Option<T> read(TomlDocument document, String section) {
        return reader.read(document, section, name);
    }
}
