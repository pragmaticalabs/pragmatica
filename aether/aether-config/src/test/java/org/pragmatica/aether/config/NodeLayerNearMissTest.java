// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;


/// #3922 -- which section names the node layer takes for a mistyped node section. A dotted name is judged by its
/// first segment only, so the sections a resource owns load on a node; a typo under a node-owned first segment
/// is still refused.
class NodeLayerNearMissTest {
    private static final Path RESOURCE_REFERENCE = Path.of("..", "docs", "slice-developers", "resource-reference.md");
    private static final Pattern SECTION_HEADER = Pattern.compile("^\\s*\\[([A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*)]\\s*(?:#.*)?$");

    @TestFactory
    Stream<DynamicTest> resourceSection_isAdmitted() {
        return Stream.of("database.test",
                         "database.reports",
                         "database.db",
                         "notification.sms",
                         "endpoints.db",
                         "http.tax",
                         "messaging.dlq",
                         "topics.event")
                     .map(name -> dynamicTest("[" + name + "]", () -> assertAdmitted(name)));
    }

    @Test
    void everySectionNamedInTheResourceReference_isAdmitted() throws IOException {
        var names = documentedSections();

        assertThat(names).contains("database.test", "http.payment-gateway.json", "scheduling.cleanup");
        assertThat(names).allSatisfy(NodeLayerNearMissTest::assertAdmitted);
    }

    @Test
    void typoInFirstSegmentOfDottedName_isRefused() {
        assertThat(refusal("clustr.ports")).contains("[clustr.ports]: did you mean [cluster.ports]");
        assertThat(refusal("endpoint.db")).contains("[endpoint.db]: did you mean [endpoints");
    }

    @Test
    void typoInSecondSegmentUnderNodeOwnedFirstSegment_isRefused() {
        assertThat(refusal("cluster.prots")).contains("[cluster.prots]: did you mean [cluster.ports]");
        assertThat(refusal("timeouts.swmi")).contains("[timeouts.swmi]: did you mean [timeouts.swim]");
    }

    @TestFactory
    Stream<DynamicTest> applicationSectionNearShortNodeName_isAdmitted() {
        return Stream.of("db", "db.orders", "sms", "sms.alerts", "sns", "noxy", "nodxy")
                     .map(name -> dynamicTest("[" + name + "]", () -> assertAdmitted(name)));
    }

    @Test
    void oneEditFromShortNodeName_isRefused() {
        assertThat(refusal("tsl")).contains("[tsl]: did you mean [tls]");
        assertThat(refusal("tl")).contains("[tl]: did you mean [tls]");
        assertThat(refusal("tlss")).contains("[tlss]: did you mean [tls]");
        assertThat(refusal("dth")).contains("[dth]: did you mean [dht]");
        assertThat(refusal("nod")).contains("[nod]: did you mean [node]");
    }

    @Test
    void twoEditsFromLongNodeName_isRefused() {
        assertThat(refusal("tmeout")).contains("[tmeout]: did you mean [timeouts]");
        assertThat(refusal("clxyd")).contains("[clxyd]: did you mean [cloud]");
    }

    private static List<String> documentedSections() throws IOException {
        return Files.readAllLines(RESOURCE_REFERENCE)
                    .stream()
                    .map(SECTION_HEADER::matcher)
                    .filter(matcher -> matcher.matches())
                    .map(matcher -> matcher.group(1))
                    .distinct()
                    .toList();
    }

    private static String document(String section) {
        return "[" + section + "]\nhost = \"h\"\n";
    }

    private static void assertAdmitted(String section) {
        var refused = ConfigLoader.loadFromString(document(section))
                                  .fold(Cause::message, _ -> "");

        assertThat(refused).as("[%s]", section).isEmpty();
    }

    private static String refusal(String section) {
        return ConfigLoader.loadFromString(document(section))
                           .fold(Cause::message, _ -> "admitted");
    }
}
