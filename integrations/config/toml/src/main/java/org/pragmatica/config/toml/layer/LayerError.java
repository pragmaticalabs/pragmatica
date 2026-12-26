// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.List;

import org.pragmatica.config.toml.PrintedKey;
import org.pragmatica.lang.Cause;


/// Typed failures of the config layer registry.
public sealed interface LayerError extends Cause {
    /// A document holds keys, sections or table arrays its layer does not accept; every offender is listed.
    record Refused(String layer, List<String> findings, String message) implements LayerError {}

    /// A handle made for another layer was used on this layer's document.
    record ForeignKey(String keyLayer, String key, String documentLayer, String message) implements LayerError {}

    /// A handle of one scope was used on a table of another scope.
    record WrongScope(String keyScope, String key, String viewScope, String message) implements LayerError {}

    /// A table handle was used with an accessor for another kind of table.
    record WrongKind(String scope, String expected, String actual, String message) implements LayerError {}

    /// An open-section instance was addressed with the wrong number of name segments.
    record WrongNames(String pattern, int expected, int actual, String message) implements LayerError {}

    /// A free-map section holds a value that is not a scalar (string, integer, float or boolean).
    record NotScalar(String section, List<String> keys, String message) implements LayerError {}

    static LayerError refused(String layer, List<String> findings) {
        return new Refused(layer, findings, "Config layer '" + layer + "' refused: " + String.join("; ", findings));
    }

    static LayerError notScalar(String section, List<String> keys) {
        var printedSection = PrintedKey.printedKey(section);
        var printedKeys = keys.stream().map(key -> PrintedKey.printedKey(section, key)).toList();

        return new NotScalar(printedSection,
                             printedKeys,
                             "Free-map section [" + printedSection
                            + "] is read as scalars only, but key(s) " + String.join(", ", printedKeys)
                            + " hold a non-scalar value");
    }

    static LayerError foreignKey(String keyLayer, String key, String documentLayer) {
        return new ForeignKey(keyLayer,
                              key,
                              documentLayer,
                              "Config handle '" + key
                             + "' was created for layer '" + keyLayer
                             + "', but this document belongs to layer '" + documentLayer
                             + "'");
    }

    static LayerError wrongScope(String keyScope, String key, String viewScope) {
        return new WrongScope(keyScope,
                              key,
                              viewScope,
                              "Config handle '" + key
                             + "' belongs to scope '" + keyScope
                             + "', but was read from scope '" + viewScope
                             + "'");
    }

    static LayerError wrongKind(String scope, String expected, String actual) {
        return new WrongKind(scope,
                             expected,
                             actual,
                             "Config table '" + scope + "' is a " + actual + ", not a " + expected);
    }

    static LayerError wrongNames(String pattern, int expected, int actual) {
        return new WrongNames(pattern,
                              expected,
                              actual,
                              "Config section pattern '" + pattern + "' takes " + expected + " name(s), got " + actual);
    }
}
