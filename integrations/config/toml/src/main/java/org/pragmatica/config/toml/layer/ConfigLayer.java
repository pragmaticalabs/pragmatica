// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// The key registry of one config layer (node, cluster bootstrap, blueprint, ...): which sections,
/// section patterns and table arrays exist, and what every key in them is -- live, removed, or
/// belonging to another layer. A TOML key is accepted iff it is registered for the layer and the
/// section it appears in; [#open] is the only way to a [LayerDocument]. A layer that opted in
/// ([LayerBuilder#admitResourceBound()]) also admits a top-level section it does not register, as
/// resource-bound, unless its name is a near-miss of a registered one.
///
/// Built by [LayerBuilder] only; immutable once built.
public final class ConfigLayer {
    private final String name;
    private final Map<String, Entry> sections;
    private final Map<String, Entry> patterns;
    private final Map<String, Entry> tableArrays;
    private final boolean resourceBound;

    private ConfigLayer(String name,
                        Map<String, Entry> sections,
                        Map<String, Entry> patterns,
                        Map<String, Entry> tableArrays,
                        boolean resourceBound) {
        this.name = name;
        this.sections = Map.copyOf(sections);
        this.patterns = Map.copyOf(patterns);
        this.tableArrays = Map.copyOf(tableArrays);
        this.resourceBound = resourceBound;
    }

    static ConfigLayer configLayer(String name,
                                   Map<String, Entry> sections,
                                   Map<String, Entry> patterns,
                                   Map<String, Entry> tableArrays,
                                   boolean resourceBound) {
        return new ConfigLayer(name, sections, patterns, tableArrays, resourceBound);
    }

    /// Start registering a layer; the builder is the only source of key handles.
    public static LayerBuilder builder(String name) {
        return LayerBuilder.layerBuilder(name);
    }

    /// Open `document` as a document of `layer`: fails, listing every offender sorted, when it holds
    /// any key, section or table array the layer does not accept as live.
    public static Result<LayerDocument> open(ConfigLayer layer, TomlDocument document) {
        var findings = LayerValidation.findings(layer, document);

        return findings.isEmpty()
               ? success(LayerDocument.layerDocument(layer, document))
               : LayerError.refused(layer.name, findings).result();
    }

    /// The layer's name, as a handle's [ConfigKey#layer()] carries it.
    public String name() {
        return name;
    }

    /// The rule for a section as it appears in a document: an exact registration, else the best
    /// matching pattern, else (the root section only) an empty table.
    Option<Entry> sectionRule(String section) {
        return option(sections.get(section)).orElse(() -> matchingPattern(section).map(patterns::get))
                     .orElse(() -> rootDefault(section));
    }

    /// The registered pattern a section name instantiates, fewest wildcards first.
    Option<String> matchingPattern(String section) {
        return Option.from(patterns.keySet()
                                   .stream()
                                   .filter(pattern -> instantiates(pattern, section))
                                   .min(Comparator.comparingInt(SectionPattern::wildcards).thenComparing(Comparator.naturalOrder())));
    }

    Option<Entry> tableArrayRule(String arrayName) {
        return option(tableArrays.get(arrayName));
    }

    boolean isUnregisteredSection(String section) {
        return sectionRule(section).isEmpty();
    }

    boolean isUnregisteredTableArray(String arrayName) {
        return tableArrayRule(arrayName).isEmpty();
    }

    /// Whether the layer opted in to admitting unregistered sections as resource-bound.
    boolean admitsResourceBound() {
        return resourceBound;
    }

    /// The registered section names an unregistered name can be mistaken for: fixed sections, free-map
    /// sections and section patterns (wildcards kept as `*`); never the root and never a removed or
    /// belongs-elsewhere row.
    Stream<String> liveSectionNames() {
        return Stream.concat(sections.entrySet().stream(),
                             patterns.entrySet().stream())
                     .filter(ConfigLayer::isLiveSection)
                     .filter(this::holdsSomething)
                     .map(Map.Entry::getKey)
                     .filter(name -> !name.isEmpty());
    }

    boolean isFreeMap(String section) {
        return sections.get(section) instanceof Entry.FreeMap;
    }

    boolean isFixedSection(String section) {
        return sections.get(section) instanceof Entry.LiveTable;
    }

    boolean isTableArray(String arrayName) {
        return tableArrays.get(arrayName) instanceof Entry.LiveTable;
    }

    boolean isPattern(String pattern) {
        return patterns.get(pattern) instanceof Entry.LiveTable;
    }

    private static boolean isLiveSection(Map.Entry<String, Entry> registration) {
        return registration.getValue() instanceof Entry.LiveTable || registration.getValue() instanceof Entry.FreeMap;
    }

    /// False for a section that takes no key and has no section below it. Nothing written into it is lost by a
    /// mistyped name, so it is never suggested and the names that resemble it stay free for resource sections.
    private boolean holdsSomething(Map.Entry<String, Entry> registration) {
        return ! (registration.getValue() instanceof Entry.LiveTable table && table.keys()
                                                                                   .isEmpty()) || hasSectionBelow(registration.getKey());
    }

    private boolean hasSectionBelow(String name) {
        return Stream.concat(sections.keySet().stream(),
                             patterns.keySet().stream())
                     .anyMatch(other -> other.startsWith(name + "."));
    }

    private static boolean instantiates(String pattern, String section) {
        return SectionPattern.bindings(pattern, section).isPresent();
    }

    private static Option<Entry> rootDefault(String section) {
        return section.isEmpty()
               ? some(Entry.LiveTable.liveTable(Map.of()))
               : none();
    }
}
