// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// Every configuration error names a key in its printed form: the secret segment masked, any other key as it is.
class PrintedConfigErrorKeyTest {
    private static final String SEGMENT = "planted-segment";
    private static final String KEY = "app-http.api-keys." + SEGMENT + ".roles";
    private static final String MASKED = "app-http.api-keys.<redacted>.roles";

    @Test
    void errorText_masksTheSegment() {
        assertThat(errorsNaming(KEY)).allSatisfy(error -> assertThat(error.message() + error.clientMessage() + error)
            .contains(MASKED)
            .doesNotContain(SEGMENT));
    }

    @Test
    void errorText_keepsAnOrdinaryKey() {
        assertThat(errorsNaming("database.pool.size")).allSatisfy(error -> assertThat(error.message()).contains("database.pool.size"));
    }

    @Test
    void unknownKeyOfTheSection_isNamedMasked() {
        assertThat(ConfigError.unknownKey("app-http.api-keys", List.of(SEGMENT), Map.of()).toString()).contains("<redacted>")
                                                                                                    .doesNotContain(SEGMENT);
        assertThat(ConfigError.unknownKey("server", List.of("prot"), Map.of("prot", "port")).message())
            .contains("prot (did you mean 'port'?)");
    }

    @Test
    void suggestionsForUnknownKeys_areHeldUnderThePrintedKey() {
        var one = ConfigError.unknownKey("app-http.api-keys", List.of(SEGMENT), Map.of(SEGMENT, "port"));

        assertThat(one.toString()).doesNotContain(SEGMENT);
        assertThat(one.message()).contains("<redacted> (did you mean 'port'?)");
    }

    /// Two masked keys print the same, so neither suggestion can be attributed to one of them.
    @Test
    void suggestionsForSeveralMaskedKeys_areLeftOut() {
        var several = ConfigError.unknownKey("app-http.api-keys",
                                             List.of(SEGMENT + "-1", SEGMENT + "-2"),
                                             Map.of(SEGMENT + "-1", "port", SEGMENT + "-2", "host"));

        assertThat(several.toString()).doesNotContain(SEGMENT);
        assertThat(several.message()).endsWith("<redacted>, <redacted>");
    }

    private static List<ConfigError> errorsNaming(String key) {
        return Stream.<ConfigError> of(ConfigError.sectionNotFound(key),
                                       ConfigError.missingField(key, "Owner.field"),
                                       ConfigError.typeMismatch(key, "integer", "abc"),
                                       ConfigError.parseFailed(key, "unreadable"),
                                       ConfigError.parseFailed(key, new IllegalStateException("unreadable")),
                                       ConfigError.secretResolutionFailed(key, "path", Causes.cause("unavailable")),
                                       ConfigError.unknownKey(key, List.of("extra"), Map.of()),
                                       ConfigError.unsupportedType(key, "Option<List>"))
                     .toList();
    }
}
