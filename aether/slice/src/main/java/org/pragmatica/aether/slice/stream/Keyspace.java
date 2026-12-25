// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// The logical name of a durable entity family: any non-blank text without a `/`, the separator of the keys a keyspace is written into.
/// Colons and dots are legal, so a keyspace may look like the address of another kind of stream; [StreamAddress] still reads it one way.
@Codec
public record Keyspace(String value) {
    private static final String KEY_SEPARATOR = "/";

    private static final Fn1<Cause, String> INVALID_KEYSPACE = Causes.forOneValue("Keyspace must be non-blank and contain no '/': '%s'");

    public static Result<Keyspace> keyspace(String value) {
        return Verify.ensure(value, Keyspace::isKeyspace, INVALID_KEYSPACE).map(Keyspace::new);
    }

    /// The rule itself, for a caller that refuses a bad name with its own error.
    public static boolean isKeyspace(String value) {
        return Verify.Is.present(value) && Verify.Is.notContains(value, KEY_SEPARATOR);
    }

    @Override
    public String toString() {
        return value;
    }
}
