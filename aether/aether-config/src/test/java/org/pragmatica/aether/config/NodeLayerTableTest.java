// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.NodeLayerModel.Entry;

import static org.assertj.core.api.Assertions.assertThat;

/// #3922 — `NodeLayer.table()` is the model of [NodeLayerModel], row for row: scope, key, status and kind. The detail
/// text (refusal note, owning layer) is prose and is not compared. A row the table lacks, or carries beyond the model,
/// is listed in the failure message, so the diff is readable without a debugger.
class NodeLayerTableTest {
    @Test
    void table_equalsTheModel_rowForRow() {
        var expected = NodeLayerModel.entries()
                                     .stream()
                                     .map(NodeLayerTableTest::describe)
                                     .toList();
        var actual = NodeLayer.table()
                              .stream()
                              .map(NodeLayerTableTest::describe)
                              .toList();
        var missing = without(expected, actual);
        var extra = without(actual, expected);

        assertThat(missing.isEmpty() && extra.isEmpty()).as(diff(expected.size(), actual.size(), missing, extra))
                                                        .isTrue();
    }

    private static String describe(Entry entry) {
        return describe(entry.scope(), entry.key(), entry.status().name(), entry.kind().name());
    }

    private static String describe(NodeLayer.Row row) {
        return describe(row.scope(), row.key(), row.status().name(), row.kind().name());
    }

    private static String describe(String scope, String key, String status, String kind) {
        return "[" + scope + "] " + (key.isEmpty() ? "(whole section)" : key) + " " + status + " " + kind;
    }

    /// The rows of `from` that `other` does not cover, counting duplicates: one `other` row cancels one `from` row.
    private static List<String> without(List<String> from, List<String> other) {
        var remaining = new ArrayList<>(other);

        return from.stream()
                   .filter(row -> !remaining.remove(row))
                   .toList();
    }

    private static String diff(int expectedCount, int actualCount, List<String> missing, List<String> extra) {
        return "NodeLayer.table() must equal the model: model has " + expectedCount + " rows, table has " + actualCount
               + ".\nMISSING from the table (" + missing.size() + "):\n" + lines(missing)
               + "\nEXTRA in the table (" + extra.size() + "):\n" + lines(extra);
    }

    private static String lines(List<String> rows) {
        return rows.isEmpty()
               ? "  (none)"
               : "  " + String.join("\n  ", rows);
    }
}
