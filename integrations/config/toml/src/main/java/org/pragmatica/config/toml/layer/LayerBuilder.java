// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;

import static org.pragmatica.config.toml.layer.TableKey.Kind;


/// Registers one layer's sections, patterns and table arrays, and hands out the only handles that can
/// read them. Single-threaded and used once, at layer definition time; [#build()] freezes the result.
public final class LayerBuilder {
    private final String layerName;
    private final Map<String, KeyScope> sections = new LinkedHashMap<>();
    private final Map<String, KeyScope> patterns = new LinkedHashMap<>();
    private final Map<String, KeyScope> tableArrays = new LinkedHashMap<>();
    private final Map<String, Entry> sectionRules = new LinkedHashMap<>();
    private final Map<String, String> retiredNotes = new LinkedHashMap<>();
    private final Map<String, KeyScope> retired = new LinkedHashMap<>();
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
        forgetRule(name);

        return sections.computeIfAbsent(name, key -> KeyScope.keyScope(layerName, key, key, Kind.SECTION, ""));
    }

    /// Register a free-form map section (e.g. `cloud.credentials`): every key is accepted, none is typed, and
    /// the values are read only as scalars through [LayerDocument#freeMap] with the returned handle. A name with `*`
    /// (e.g. `cloud.sources.*.credentials`) registers the free map under every instance of the pattern; the layer
    /// accepts it, and the handle has no accessor yet (a read of it is refused).
    public TableKey freeMap(String name) {
        forgetScope(name);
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

    /// Register an open section by name pattern (`*` matches one segment, e.g. `storage.*`;
    /// a last segment `**` matches one or more, e.g. `endpoints.**`): every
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
        forgetScope(name);
        sectionRules.put(name, Entry.Removed.removed(note));

        return this;
    }

    /// Register a whole section as removed, except for the keys registered on the returned scope with
    /// [KeyScope#removed] or [KeyScope#belongsIn]: such a key refuses with its own rule, any other key (or an
    /// empty section) refuses `removed in rc6: <note>`.
    public KeyScope removedSectionExcept(String name, String note) {
        sections.remove(name);
        sectionRules.remove(name);
        retiredNotes.put(name, note);

        return retired.computeIfAbsent(name, key -> KeyScope.keyScope(layerName, key, key, Kind.SECTION, ""));
    }

    /// Register a whole section as belonging to another layer: a document that has it refuses `belongs in <layer>`.
    public LayerBuilder belongsInSection(String name, String otherLayer) {
        forgetScope(name);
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

    /// Freeze the registrations into the layer. A whole-section rule (removed, belongs elsewhere) whose name carries a
    /// `*` is a pattern rule: it governs every instance, like an open section does.
    public ConfigLayer build() {
        var wholeSections = withRetired(merged(sections, sectionRules));

        return ConfigLayer.configLayer(layerName,
                                       matching(wholeSections, false),
                                       withPatternRules(tables(patterns), matching(wholeSections, true)),
                                       merged(tableArrays, tableArrayRules),
                                       resourceBound);
    }

    private static Map<String, Entry> matching(Map<String, Entry> rules, boolean patternNames) {
        return rules.entrySet()
                    .stream()
                    .filter(rule -> isPatternName(rule.getKey()) == patternNames)
                    .collect(Collectors.toMap(Map.Entry::getKey,
                                              Map.Entry::getValue,
                                              (_, later) -> later,
                                              LinkedHashMap::new));
    }

    /// A whole-section rule registered by pattern replaces an open section of the same pattern.
    private static Map<String, Entry> withPatternRules(Map<String, Entry> open, Map<String, Entry> rules) {
        return Stream.of(open, rules)
                     .flatMap(entries -> entries.entrySet()
                                                .stream())
                     .collect(Collectors.toMap(Map.Entry::getKey,
                                               Map.Entry::getValue,
                                               (_, later) -> later,
                                               LinkedHashMap::new));
    }

    private static boolean isPatternName(String name) {
        return SectionPattern.wildcards(name) > 0;
    }

    /// A section registered live replaces an earlier whole-section rule of the same name.
    @Contract
    private void forgetRule(String name) {
        sectionRules.remove(name);
        retired.remove(name);
        retiredNotes.remove(name);
    }

    /// A whole-section rule replaces an earlier live registration of the same name.
    @Contract
    private void forgetScope(String name) {
        sections.remove(name);
        retired.remove(name);
        retiredNotes.remove(name);
    }

    private Map<String, Entry> withRetired(Map<String, Entry> registered) {
        var result = new LinkedHashMap<>(registered);

        retired.forEach((name, scope) -> result.put(name,
                                                    Entry.RemovedExcept.removedExcept(retiredNotes.get(name),
                                                                                      scope.toEntry().keys())));

        return result;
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
