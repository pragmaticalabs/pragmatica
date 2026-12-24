// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.List;
import java.util.Map;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// One table of a [LayerDocument] opened for reading: an open-section instance, a table-array row, an
/// inline table or a fixed section. Reads take handles of exactly this table's scope; a handle of another
/// scope or layer is refused. Reads delegate to [TomlDocument], so the type-mismatch ledger of the
/// document records them.
public final class LayerView {
    private final String layerName;
    private final String scope;
    private final TomlDocument document;
    private final String section;
    private final List<String> names;

    private LayerView(String layerName, String scope, TomlDocument document, String section, List<String> names) {
        this.layerName = layerName;
        this.scope = scope;
        this.document = document;
        this.section = section;
        this.names = List.copyOf(names);
    }

    static LayerView layerView(String layerName,
                               String scope,
                               TomlDocument document,
                               String section,
                               List<String> names) {
        return new LayerView(layerName, scope, document, section, names);
    }

    /// A view over `values` (a row or an inline table) that shares `parent`'s mismatch ledger and
    /// reports its mismatches under `label`.
    static LayerView detached(String layerName,
                              String scope,
                              TomlDocument parent,
                              String label,
                              Map<String, Object> values,
                              List<String> names) {
        return layerView(layerName,
                         scope,
                         new TomlDocument(Map.of(label, values), Map.of(), parent.typeMismatchLedger()),
                         label,
                         names);
    }

    /// The name segments the open-section wildcards bound to (empty for rows and inline tables).
    public List<String> names() {
        return names;
    }

    /// Read a key registered in this table's scope: empty when absent, as [TomlDocument]'s getters do.
    public <T> Result<Option<T>> get(ConfigKey<T> key) {
        return HandleChecks.sameLayer(layerName,
                                      key.layer(),
                                      key.name())
                           .flatMap(() -> HandleChecks.sameScope(key.scope(),
                                                                 key.name(),
                                                                 scope))
                           .map(() -> read(key));
    }

    /// Open the inline table registered under this table's scope; empty when absent or not a table.
    public Result<Option<LayerView>> inlineTable(TableKey table) {
        return HandleChecks.sameLayer(layerName,
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.INLINE_TABLE))
                           .flatMap(() -> HandleChecks.sameScope(table.parentScope(),
                                                                 table.name(),
                                                                 scope))
                           .map(() -> inlineView(table));
    }

    private Option<LayerView> inlineView(TableKey table) {
        return document.getInlineTable(section,
                                       table.name())
                       .map(values -> detached(layerName,
                                               table.scope(),
                                               document,
                                               section + "." + table.name(),
                                               values,
                                               List.of()));
    }

    private <T> Option<T> read(ConfigKey<T> key) {
        return switch (key) {
            case ValueKey<T> valueKey -> valueKey.read(document, section);
        };
    }
}
