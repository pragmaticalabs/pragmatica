// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3922 — the node reports once, at load, the sections it admitted as resource-bound (not its own, so not checked):
/// the sink of the load gets the sorted name list on every document that opens, and nothing on a document the node layer refuses.
class ConfigLoaderResourceBoundLogTest {
    @Test
    void admittedSections_areHandedToTheSinkOnce_sorted() {
        var seen = new ArrayList<List<String>>();
        var result = ConfigLoader.loadFromString("[database.pool_config]\nx = 1\n\n[click-events]\nx = 1\n",
                                                 _ -> null,
                                                 seen::add);

        assertThat(result.isSuccess()).isTrue();
        assertThat(seen).containsExactly(List.of("click-events", "database.pool_config"));
    }

    @Test
    void documentWithoutResourceBoundSections_handsTheSinkAnEmptyList() {
        var seen = new ArrayList<List<String>>();

        ConfigLoader.loadFromString("[cluster]\nnodes = 3\n", _ -> null, seen::add);
        assertThat(seen).containsExactly(List.of());
    }

    @Test
    void refusedDocument_doesNotReachTheSink() {
        var seen = new ArrayList<List<String>>();
        var result = ConfigLoader.loadFromString("[cluster]\nbogus = 1\n\n[click-events]\nx = 1\n", _ -> null, seen::add);

        assertThat(result.isFailure()).isTrue();
        assertThat(seen).isEmpty();
    }
}
