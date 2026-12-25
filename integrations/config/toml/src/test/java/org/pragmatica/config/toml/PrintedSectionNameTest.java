// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The texts of this library that name a section print the secret segment of the name masked, and every other name as it is.
class PrintedSectionNameTest {
    private static final String SEGMENT = "planted-segment";
    private static final String MASKED = "app-http.api-keys.<redacted>";

    @Test
    void wrongTypedRead_namesTheSectionMasked_andTheKeyAsWritten() {
        var document = parsed("[app-http.api-keys." + SEGMENT + "]\nname = 5\n");

        document.getInt("app-http.api-keys." + SEGMENT, "name");
        document.getBoolean("app-http.api-keys." + SEGMENT, "name");

        assertThat(document.requireNoTypeMismatches().fold(Cause::message, _ -> "accepted")).contains(MASKED + ".name")
                                                                                             .doesNotContain(SEGMENT);
    }

    @Test
    void unreadSection_isNamedMasked() {
        assertThat(unreadText(parsed("[app-http.api-keys." + SEGMENT + "]\nname = \"a\"\n"))).contains("[" + MASKED + "]")
                                                                                              .doesNotContain(SEGMENT);
    }

    @Test
    void unreadKey_isNamedUnderTheMaskedSection() {
        var document = parsed("[app-http.api-keys." + SEGMENT + "]\nname = \"a\"\nnme = \"b\"\n");

        document.getString("app-http.api-keys." + SEGMENT, "name");

        assertThat(unreadText(document)).contains("[" + MASKED + "] nme").doesNotContain(SEGMENT);
    }

    @Test
    void duplicateSection_isNamedMasked() {
        var header = "[app-http.api-keys." + SEGMENT + "]\nname = \"a\"\n";

        assertThat(refusal(header + header)).contains(MASKED).doesNotContain(SEGMENT);
    }

    @Test
    void malformedHeader_isQuotedMasked() {
        assertThat(refusal("[app-http.api-keys." + SEGMENT + "\n")).contains("line 1").doesNotContain(SEGMENT);
    }

    @Test
    void ordinarySection_isNamedAsWritten() {
        assertThat(refusal("[cluster.ports]\na = 1\n[cluster.ports]\n")).contains("'cluster.ports'");
        assertThat(unreadText(parsed("[cluster.ports]\na = 1\n"))).contains("[cluster.ports]");
    }

    private static TomlDocument parsed(String text) {
        return TomlParser.parse(text).unwrap();
    }

    private static String refusal(String text) {
        return TomlParser.parse(text).fold(Cause::message, _ -> "accepted");
    }

    private static String unreadText(TomlDocument document) {
        return document.unreadNames()
                       .stream()
                       .map(TomlDocument.Unread::toString)
                       .collect(Collectors.joining("; "));
    }
}
