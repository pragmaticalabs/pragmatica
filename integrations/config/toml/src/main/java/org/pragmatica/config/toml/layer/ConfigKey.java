// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

/// A typed handle for one registered key of one config layer. Handles are made only by the layer's
/// [LayerBuilder] (through a [KeyScope]); a [LayerDocument] or [LayerView] reads through handles and
/// nothing else, so a parser cannot read a key the layer's registry does not hold.
///
/// @param <T> the value type the key reads as
public sealed interface ConfigKey<T> permits ValueKey {
    /// The layer whose builder created this handle.
    String layer();
    /// The registered scope the key lives in: a section name, a section pattern such as `storage.*`,
    /// a table array as `[[name]]`, or an inline table as `section.key{}`.
    String scope();
    /// The key name inside its scope.
    String name();
}
