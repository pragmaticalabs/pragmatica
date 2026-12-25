// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import org.pragmatica.lang.Option;

import tools.jackson.core.io.JsonStringEncoder;


/// #4064: the one encoder for a string placed between quotes in hand-written JSON. Quote, backslash and every control character
/// are escaped by the JSON library, so what is written parses back to the same string. An absent value is written empty.
public sealed interface JsonText {
    static String escape(String value) {
        return Option.option(value)
                     .map(present -> new String(JsonStringEncoder.getInstance().quoteAsCharArray(present)))
                     .or("");
    }

    record unused() implements JsonText {}
}
