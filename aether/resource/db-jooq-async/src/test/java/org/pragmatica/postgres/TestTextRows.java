// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.postgres;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.pragmatica.postgres.conversion.DataConverter;
import org.pragmatica.postgres.message.backend.DataRow;


/// Builds a text-format driver row without a server; `PgRow`'s constructor is package-private.
public final class TestTextRows {
    private TestTextRows() {}

    /// The description of one column `name` of type `type`.
    public static PgColumn column(String name, Oid type) {
        return new PgColumn(0, name, type, (short) 0);
    }

    /// A row with the single column `column`, holding the given wire text.
    public static PgRow single(PgColumn column, String text) {
        var data = text.getBytes(StandardCharsets.UTF_8);

        return new PgRow(new DataRow(data, new int[]{0}, new int[]{data.length}),
                         Map.of(column.name(), column),
                         new PgColumn[]{column},
                         new DataConverter(List.of(), StandardCharsets.UTF_8));
    }
}
