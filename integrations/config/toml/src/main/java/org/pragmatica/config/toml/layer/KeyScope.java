// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;


/// The keys registered inside one table (a section, a section pattern, a table array, an inline
/// table). Each method registers a live key and returns its handle; [#removed] and [#belongsIn]
/// register keys that must be refused, which have no handle. Made by [LayerBuilder] only.
public final class KeyScope {
    private final String layerName;
    private final String scopeId;
    private final String tableName;
    private final TableKey.Kind kind;
    private final String parentScope;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, KeyScope> inlineTables = new LinkedHashMap<>();

    private KeyScope(String layerName, String scopeId, String tableName, TableKey.Kind kind, String parentScope) {
        this.layerName = layerName;
        this.scopeId = scopeId;
        this.tableName = tableName;
        this.kind = kind;
        this.parentScope = parentScope;
    }

    static KeyScope keyScope(String layerName,
                             String scopeId,
                             String tableName,
                             TableKey.Kind kind,
                             String parentScope) {
        return new KeyScope(layerName, scopeId, tableName, kind, parentScope);
    }

    /// A string key.
    public ConfigKey<String> string(String name) {
        return register(name, "string", TomlDocument::getString);
    }

    /// An integer key (32-bit).
    public ConfigKey<Integer> integer(String name) {
        return register(name, "integer", TomlDocument::getInt);
    }

    /// An integer key (64-bit).
    public ConfigKey<Long> longValue(String name) {
        return register(name, "long", TomlDocument::getLong);
    }

    /// A floating-point key.
    public ConfigKey<Double> decimal(String name) {
        return register(name, "float", TomlDocument::getDouble);
    }

    /// A boolean key.
    public ConfigKey<Boolean> bool(String name) {
        return register(name, "boolean", TomlDocument::getBoolean);
    }

    /// An array-of-strings key.
    public ConfigKey<List<String>> stringList(String name) {
        return register(name, "array of strings", TomlDocument::getStringList);
    }

    /// A key whose text is parsed (an enumeration token, a duration, a size); a rejected text is
    /// recorded as a type mismatch exactly as [TomlDocument#getParsed] does.
    public <T> ConfigKey<T> parsed(String name, String expected, Fn1<Option<T>, String> parser) {
        return register(name, expected, (document, section, key) -> document.getParsed(section, key, expected, parser));
    }

    /// A key that legitimately holds one of several shapes; the caller dispatches on the shape
    /// (see [TomlDocument#rawValue]).
    public ConfigKey<Object> raw(String name) {
        return register(name, "any", TomlDocument::rawValue);
    }

    /// Register an inline-table key; the returned scope holds the keys the inline table accepts.
    public KeyScope inlineTable(String name) {
        entries.remove(name);

        return inlineTables.computeIfAbsent(name,
                                            key -> keyScope(layerName,
                                                            scopeId + "." + key + "{}",
                                                            key,
                                                            TableKey.Kind.INLINE_TABLE,
                                                            scopeId));
    }

    /// Register a key as removed: a document that still sets it refuses `removed in rc6: <note>`.
    public KeyScope removed(String name, String note) {
        inlineTables.remove(name);
        entries.put(name, Entry.Removed.removed(note));

        return this;
    }

    /// Register a key as belonging to another layer: a document that sets it refuses `belongs in <layer>`.
    public KeyScope belongsIn(String name, String otherLayer) {
        inlineTables.remove(name);
        entries.put(name, Entry.BelongsIn.belongsIn(otherLayer));

        return this;
    }

    /// The handle for reading this table (a section, the instances of a pattern, the rows of a table
    /// array, an inline table).
    public TableKey handle() {
        return TableHandle.tableHandle(layerName, scopeId, tableName, kind, parentScope);
    }

    Entry.LiveTable toEntry() {
        var keys = new LinkedHashMap<>(entries);

        inlineTables.forEach((name, scope) -> keys.put(name, scope.toEntry()));

        return Entry.LiveTable.liveTable(keys);
    }

    private <T> ConfigKey<T> register(String name, String type, KeyReader<T> reader) {
        inlineTables.remove(name);
        entries.put(name, Entry.Live.live(type));

        return ValueKey.valueKey(layerName, scopeId, name, reader);
    }
}
