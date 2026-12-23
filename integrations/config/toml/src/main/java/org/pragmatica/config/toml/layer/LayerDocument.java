// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


/// A [TomlDocument] that [ConfigLayer#open] has verified against its layer's registry: every key in it
/// is registered, live, for the section it appears in. Constructed only by [ConfigLayer#open]; read only
/// through [ConfigKey] and [TableKey] handles of the same layer. Reads delegate to the [TomlDocument], so
/// [#requireNoTypeMismatches()] gates exactly the reads made through this document.
public final class LayerDocument {
    private final ConfigLayer layer;
    private final TomlDocument document;

    private LayerDocument(ConfigLayer layer, TomlDocument document) {
        this.layer = layer;
        this.document = document;
    }

    static LayerDocument layerDocument(ConfigLayer layer, TomlDocument document) {
        return new LayerDocument(layer, document);
    }

    /// The layer this document was opened as.
    public String layerName() {
        return layer.name();
    }

    /// Read a key of a fixed section: empty when absent. A handle of another layer, or of a pattern,
    /// table-array or inline-table scope, is refused.
    public <T> Result<Option<T>> get(ConfigKey<T> key) {
        return HandleChecks.sameLayer(layer.name(),
                                      key.layer(),
                                      key.name())
                           .flatMap(() -> HandleChecks.fixedSection(layer,
                                                                    key.scope()))
                           .flatMap(() -> view(key.scope(),
                                               key.scope(),
                                               List.of()).get(key));
    }

    /// Open a fixed section for reading (its inline tables included).
    public Result<LayerView> section(TableKey table) {
        return HandleChecks.sameLayer(layer.name(),
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.SECTION))
                           .map(() -> view(table.scope(),
                                           table.name(),
                                           List.of()));
    }

    /// Every present instance of an open section, in section-name order.
    public Result<List<LayerView>> instances(TableKey table) {
        return HandleChecks.sameLayer(layer.name(),
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.OPEN_SECTION))
                           .map(() -> instanceViews(table));
    }

    /// One instance of an open section, addressed by the names its wildcards bind; empty when absent.
    public Result<Option<LayerView>> instance(TableKey table, String... names) {
        return HandleChecks.sameLayer(layer.name(),
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.OPEN_SECTION))
                           .flatMap(() -> HandleChecks.nameCount(table.name(),
                                                                 names.length))
                           .map(() -> instanceView(table,
                                                   List.of(names)));
    }

    /// The rows of a table array, in document order (empty when the array is absent).
    public Result<List<LayerView>> rows(TableKey table) {
        return HandleChecks.sameLayer(layer.name(),
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.TABLE_ARRAY))
                           .map(() -> rowViews(table));
    }

    /// The scalar values of a free-map section as text, in document order (empty when the section is
    /// absent). The only read of a free map: a value that is not a string, number or boolean fails,
    /// naming every such key; a handle of another layer or of another kind of table is refused, and so is the handle
    /// of a free map registered by pattern (it names no single section to read).
    public Result<Map<String, String>> freeMap(TableKey table) {
        return HandleChecks.sameLayer(layer.name(),
                                      table.layer(),
                                      table.name())
                           .flatMap(() -> HandleChecks.kind(table, TableKey.Kind.FREE_MAP))
                           .flatMap(() -> HandleChecks.nameCount(table.name(),
                                                                 0))
                           .flatMap(() -> scalars(table.name()));
    }

    /// The sections this document holds that the layer does not register, admitted as resource-bound:
    /// sorted, for the node's once-at-boot log. Always empty for a layer that did not opt in.
    public List<String> resourceBoundSections() {
        return document.sectionNames()
                       .stream()
                       .filter(layer::isUnregisteredSection)
                       .sorted()
                       .toList();
    }

    /// The load-time gate of [TomlDocument#requireNoTypeMismatches()], answering this document.
    public Result<LayerDocument> requireNoTypeMismatches() {
        return document.requireNoTypeMismatches()
                       .map(_ -> this);
    }

    private Result<Map<String, String>> scalars(String section) {
        Map<String, Object> values = document.sections().getOrDefault(section, Map.of());
        var offenders = nonScalarKeys(values);

        return offenders.isEmpty()
               ? success(asText(values))
               : LayerError.notScalar(section, offenders).result();
    }

    private static List<String> nonScalarKeys(Map<String, Object> values) {
        return values.entrySet()
                     .stream()
                     .filter(value -> !isScalar(value.getValue()))
                     .map(Map.Entry::getKey)
                     .sorted()
                     .toList();
    }

    private static Map<String, String> asText(Map<String, Object> values) {
        return values.entrySet()
                     .stream()
                     .collect(Collectors.toMap(Map.Entry::getKey,
                                               value -> String.valueOf(value.getValue()),
                                               (first, _) -> first,
                                               LinkedHashMap::new));
    }

    private static boolean isScalar(Object value) {
        return value instanceof CharSequence || value instanceof Number || value instanceof Boolean;
    }

    private LayerView view(String scope, String section, List<String> names) {
        return LayerView.layerView(layer.name(), scope, document, section, names);
    }

    private List<LayerView> instanceViews(TableKey table) {
        return document.sectionNames()
                       .stream()
                       .sorted()
                       .filter(section -> instantiates(table.name(),
                                                       section))
                       .flatMap(section -> instanceViewsOf(table, section))
                       .toList();
    }

    private Stream<LayerView> instanceViewsOf(TableKey table, String section) {
        return SectionPattern.bindings(table.name(),
                                       section)
                             .fold(Stream::empty,
                                   bound -> Stream.of(view(table.scope(),
                                                           section,
                                                           bound)));
    }

    private Option<LayerView> instanceView(TableKey table, List<String> names) {
        return SectionPattern.fill(table.name(),
                                   names)
                             .filter(document::hasSection)
                             .map(section -> view(table.scope(),
                                                  section,
                                                  names));
    }

    private boolean instantiates(String pattern, String section) {
        return ! layer.isFixedSection(section)
               && !layer.isFreeMap(section)
               && layer.matchingPattern(section)
                       .filter(pattern::equals)
                       .isPresent();
    }

    private List<LayerView> rowViews(TableKey table) {
        return document.getTableArray(table.name())
                       .map(rows -> rowViews(table, rows))
                       .or(List.of());
    }

    private List<LayerView> rowViews(TableKey table, List<Map<String, Object>> rows) {
        return IntStream.range(0,
                               rows.size())
                        .mapToObj(index -> LayerView.detached(layer.name(),
                                                              table.scope(),
                                                              document,
                                                              table.name() + "[" + index + "]",
                                                              rows.get(index),
                                                              List.of()))
                        .toList();
    }
}
