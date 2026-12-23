// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.parser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


public final class PostgresGrammar {
    private PostgresGrammar() {}

    public static final String GRAMMAR = loadGrammar().unwrap();

    private static Result<String> loadGrammar() {
        var url = PostgresGrammar.class.getResource("postgres.peg");

        if (url == null) {
            return Causes.cause("postgres.peg resource not found").result();
        }

        try {
            var connection = url.openConnection();
            // #4345: the JVM-shared `jar:` cache can hold a jar another class loader has closed.
            connection.setUseCaches(false);
            try (var stream = connection.getInputStream()) {
                return Result.success(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            return Causes.cause("Failed to load postgres.peg: " + e.getMessage()).result();
        }
    }
}
