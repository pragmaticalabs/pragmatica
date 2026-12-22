// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.config.NodeLayerModel.Entry;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/// #3922 — the node layer refuses what it does not register, through `ConfigLoader.loadFromString`. The expectation
/// comes from [NodeLayerModel], not from `NodeLayer.table()`, so a table that drifts from the model fails here.
/// Messages for the C-3922-2 cases (near-miss, resource-bound admission) are marked guesses: those tests assert the
/// section names, not the prose.
class NodeLayerRegistryTest {
    private static final String REMOVED = "removed in rc6";

    @TestFactory
    Stream<DynamicTest> unknownKey_inEachFixedSection_isRefusedNamingSectionAndKey() {
        return NodeLayerModel.sections()
                             .stream()
                             .map(section -> dynamicTest("[" + section + "] bogus",
                                                         () -> assertThat(refusal("[" + section + "]\nbogus = \"x\"\n"))
                                                                   .contains("[" + section + "] unknown key(s) bogus")));
    }

    @TestFactory
    Stream<DynamicTest> removedKey_isRefusedAsRemovedInRc6() {
        return NodeLayerModel.removed()
                             .stream()
                             .map(entry -> dynamicTest(label(entry), () -> assertRemoved(entry)));
    }

    @TestFactory
    Stream<DynamicTest> belongsInKey_isRefusedNamingTheOwningLayer() {
        var rows = NodeLayerModel.belongsIn();

        return rows.isEmpty()
               ? Stream.of(dynamicTest("no belongs-in rows enumerated",
                                       () -> Assumptions.abort("raw.tsv carries no belongs-in keys; add rows to NodeLayerModel")))
               : rows.stream()
                     .map(entry -> dynamicTest(label(entry), () -> assertBelongsIn(entry)));
    }

    @Test
    void twoOffendersInTwoSections_areListedTogetherSorted() {
        var message = refusal("[node]\nbogus_node = \"x\"\n\n[cluster]\nbogus_cluster = \"x\"\n");
        var cluster = "[cluster] unknown key(s) bogus_cluster";
        var node = "[node] unknown key(s) bogus_node";

        assertThat(message).contains(cluster, node);
        assertThat(message.indexOf(cluster)).as("findings are sorted by section").isLessThan(message.indexOf(node));
    }

    @TestFactory
    Stream<DynamicTest> unknownKey_inInstanceOfOpenPattern_isRefused() {
        return NodeLayerModel.patterns()
                             .stream()
                             .map(pattern -> dynamicTest(pattern, () -> assertInstanceRefused(pattern)));
    }

    @TestFactory
    Stream<DynamicTest> arbitraryInstanceName_ofOpenPattern_loads() {
        return NodeLayerModel.patterns()
                             .stream()
                             .map(pattern -> dynamicTest(pattern, () -> assertInstanceLoads(pattern)));
    }

    @Test
    void misspelledSection_isRefusedNamingTheNearMiss() {
        var message = refusal("[clustr]\nx = 1\n");

        assertThat(message).contains("clustr").contains("[cluster]");
    }

    @Test
    void timeoutsSection_withBogusKey_isRefused() {
        var message = refusal("[timeouts]\nbogus = 1\n");

        assertThat(message).contains("Config layer 'node' refused").contains("timeouts").contains("bogus");
    }

    @Test
    void resourceBoundSections_areAdmitted() {
        assertThat(ConfigLoader.loadFromString("[click-events]\nx = 1\n").isSuccess()).as("[click-events]").isTrue();
        assertThat(ConfigLoader.loadFromString("[database.pool_config]\nx = 1\n").isSuccess()).as("[database.pool_config]")
                                                                                              .isTrue();
    }

    @Test
    void endpointsSection_withMistypedKey_isRefused() {
        assertThat(refusal("[endpoints.db]\nhots = \"db.internal\"\n")).contains("[endpoints.db] unknown key(s) hots");
    }

    @TestFactory
    Stream<DynamicTest> removedSection_isRefusedNamingTheSectionAndTheReason() {
        return Stream.of("enabled = true", "max_group_size = 3")
                     .map(line -> dynamicTest("[worker] " + line, () -> assertRemovedSection(line)));
    }

    private static void assertRemovedSection(String line) {
        var message = refusal("[worker]\n" + line + "\n");

        assertThat(message).contains("worker").contains(REMOVED);
    }

    private static void assertRemoved(Entry entry) {
        var message = refusal(entry.document());

        assertThat(message).contains(REMOVED).contains("[" + entry.concreteScope() + "]");
        assertThat(entry.isWholeSection() || message.contains(entry.key())).as("the removed key is named").isTrue();
    }

    private static void assertBelongsIn(Entry entry) {
        var message = refusal(entry.document());

        assertThat(message).contains("belongs in " + entry.detail()).contains("[" + entry.concreteScope() + "]");
        assertThat(entry.isWholeSection() || message.contains(entry.key())).as("the key is named").isTrue();
    }

    private static void assertInstanceRefused(String pattern) {
        var header = pattern.replace("*", "main");

        assertThat(refusal("[" + header + "]\nbogus = \"x\"\n")).contains("unknown key(s) bogus");
    }

    private static void assertInstanceLoads(String pattern) {
        var header = pattern.replace("*", "arbitrary-name");
        var live = NodeLayerModel.firstLive(pattern);
        var toml = "[" + header + "]\n" + live.key() + " = " + live.sample() + "\n";

        assertThat(ConfigLoader.loadFromString(toml).isSuccess()).as(header).isTrue();
    }

    private static String label(Entry entry) {
        return entry.isWholeSection()
               ? "[" + entry.concreteScope() + "]"
               : "[" + entry.concreteScope() + "] " + entry.key();
    }

    /// The refusal text, or the marker `LOADED` when the document loaded (so the assertion fails by value, not by exception).
    private static String refusal(String toml) {
        return ConfigLoader.loadFromString(toml)
                           .fold(Cause::message, config -> "LOADED");
    }
}
