// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.pragmatica.config.toml.layer.TableKey.Kind;


/// Registers one layer's sections, patterns and table arrays, and hands out the only handles that can
/// read them. Single-threaded and used once, at layer definition time; [#build()] freezes the result.
public final class LayerBuilder {
    private final String layerName;
    private final Map<String, KeyScope> sections = new LinkedHashMap<>();
    private final Map<String, KeyScope> patterns = new LinkedHashMap<>();
    private final Map<String, KeyScope> tableArrays = new LinkedHashMap<>();
    private final Map<String, Entry> sectionRules = new LinkedHashMap<>();
    private final Map<String, Entry> tableArrayRules = new LinkedHashMap<>();
    private boolean resourceBound = false;

    private LayerBuilder(String layerName) {
        this.layerName = layerName;
    }

    static LayerBuilder layerBuilder(String layerName) {
        return new LayerBuilder(layerName);
    }

    /// Register a fixed section (`""` is the root) and return its key scope.
    public KeyScope section(String name) {
        sectionRules.remove(name);

        return sections.computeIfAbsent(name, key -> KeyScope.keyScope(layerName, key, key, Kind.SECTION, ""));
    }

    /// Register a free-form map section (e.g. `cloud.credentials`): every key is accepted, none is typed, and
    /// the values are read only as scalars through [LayerDocument#freeMap] with the returned handle.
    public TableKey freeMap(String name) {
        sections.remove(name);
        sectionRules.put(name, Entry.FreeMap.freeMap());

        return TableHandle.tableHandle(layerName, name, name, Kind.FREE_MAP, "");
    }

    /// Opt this layer in to resource-bound sections: a top-level section that is not registered is admitted
    /// (and listed by [LayerDocument#resourceBoundSections()]) unless its name is a near-miss of a registered
    /// section name, which refuses with "did you mean". Without this call every unregistered section refuses.
    public LayerBuilder admitResourceBound() {
        resourceBound = true;

        return this;
    }

    /// Register an open section by name pattern (`*` matches one segment, e.g. `storage.*`): every
    /// instance accepts exactly the keys registered on the returned scope.
    public KeyScope openSection(String pattern) {
        return patterns.computeIfAbsent(pattern, key -> KeyScope.keyScope(layerName, key, key, Kind.OPEN_SECTION, ""));
    }

    /// Register a table array (`[[name]]`): every row accepts exactly the keys registered on the returned scope.
    public KeyScope tableArray(String name) {
        tableArrayRules.remove(name);

        return tableArrays.computeIfAbsent(name,
                                           key -> KeyScope.keyScope(layerName,
                                                                    "[[" + key + "]]",
                                                                    key,
                                                                    Kind.TABLE_ARRAY,
                                                                    ""));
    }

    /// Register a whole section as removed: a document that still has it refuses `removed in rc6: <note>`.
    public LayerBuilder removedSection(String name, String note) {
        sections.remove(name);
        sectionRules.put(name, Entry.Removed.removed(note));

        return this;
    }

    /// Register a whole section as belonging to another layer: a document that has it refuses `belongs in <layer>`.
    public LayerBuilder belongsInSection(String name, String otherLayer) {
        sections.remove(name);
        sectionRules.put(name, Entry.BelongsIn.belongsIn(otherLayer));

        return this;
    }

    /// Register a whole table array as removed.
    public LayerBuilder removedTableArray(String name, String note) {
        tableArrays.remove(name);
        tableArrayRules.put(name, Entry.Removed.removed(note));

        return this;
    }

    /// Register a whole table array as belonging to another layer.
    public LayerBuilder belongsInTableArray(String name, String otherLayer) {
        tableArrays.remove(name);
        tableArrayRules.put(name, Entry.BelongsIn.belongsIn(otherLayer));

        return this;
    }

    /// Freeze the registrations into the layer.
    public ConfigLayer build() {
        return ConfigLayer.configLayer(layerName,
                                       merged(sections, sectionRules),
                                       tables(patterns),
                                       merged(tableArrays, tableArrayRules),
                                       resourceBound);
    }

    private static Map<String, Entry> merged(Map<String, KeyScope> scopes, Map<String, Entry> rules) {
        var result = new LinkedHashMap<>(tables(scopes));

        result.putAll(rules);

        return result;
    }

    private static Map<String, Entry> tables(Map<String, KeyScope> scopes) {
        var result = new LinkedHashMap<String, Entry>();

        scopes.forEach((name, scope) -> result.put(name, scope.toEntry()));

        return result;
    }
}
