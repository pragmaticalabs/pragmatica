// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;


/// One table of an array, telling `onRead` which keys were asked for. Walking its entries asks for none.
final class RecordedTable extends AbstractMap<String, Object> {
    private final Map<String, Object> table;
    private final Consumer<String> onRead;

    RecordedTable(Map<String, Object> table, Consumer<String> onRead) {
        this.table = table;
        this.onRead = onRead;
    }

    @Override
    public Object get(Object key) {
        onRead.accept(String.valueOf(key));

        return table.get(key);
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return table.entrySet();
    }
}
