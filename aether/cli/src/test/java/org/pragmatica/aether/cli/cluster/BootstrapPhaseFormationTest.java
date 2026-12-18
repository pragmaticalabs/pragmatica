// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootstrapPhaseFormationTest {

    @Test
    void buildConfigJson_emitsTomlContentAndExpectedVersionZero_whenInvoked() {
        var raw = """
                  [cluster]
                  name = "demo"
                  version = "1.0.0"
                  """;
        var json = BootstrapPhaseFormation.buildConfigJson(raw);

        assertTrue(json.contains("\"tomlContent\":\""), "JSON must wrap TOML in tomlContent field, got: " + json);
        assertTrue(json.contains("\"expectedVersion\":0"), "JSON must declare expectedVersion=0 (initial-store), got: " + json);
        // Newlines must be escaped as \\n inside the JSON string
        assertTrue(json.contains("\\n"), "TOML newlines must be JSON-escaped, got: " + json);
        // Mutation guard: ensure we no longer emit the old shape with clusterName/version fields at top-level
        assertNotEquals(true, json.startsWith("{\"clusterName\""),
                        "Old schema {clusterName,version} must not be emitted, got: " + json);
    }

    @Test
    void buildConfigJson_escapesEmbeddedQuotesAndBackslashes_whenTomlHasSpecialChars() {
        var raw = "name = \"with \\\"quotes\\\" and \\\\ backslash\"";
        var json = BootstrapPhaseFormation.buildConfigJson(raw);

        // Backslash gets doubled, embedded \" gets escaped to \\\"
        assertTrue(json.contains("\\\\"), "Backslashes must be JSON-escaped, got: " + json);
        assertTrue(json.contains("\"expectedVersion\":0"), "expectedVersion=0 must remain, got: " + json);
    }

    @Test
    void buildConfigJson_handlesNullSafely_whenInputIsNull() {
        var json = BootstrapPhaseFormation.buildConfigJson(null);

        assertTrue(json.contains("\"tomlContent\":\"\""), "Null TOML must serialize as empty string, got: " + json);
        assertTrue(json.contains("\"expectedVersion\":0"), "expectedVersion=0 must remain, got: " + json);
    }

    // ---------------------------------------------------------------- TimeSpan PR0 (#4059), R-WIRE: the request body

    private static final String TS_PR0_LANE_B = "TS PR0 lane B: enable the @Disabled twin";

    /// R-WIRE's character set: quotes, backslashes, C0 control characters (U+000C among them), CRLF, a non-BMP code point,
    /// and U+2028.
    private static final List<String> WIRE_TEXTS = List.of("name = \"with \\\"quotes\\\"\"",
                                                           "path = 'C:\\dir\\file' # \\ backslash",
                                                           "form\ffeed",
                                                           "c0 \u0000\u0001\u0008\u000B\u001F end",
                                                           "line one\r\nline two\r\n",
                                                           "emoji = \"\uD83D\uDE00\" # U+1F600",
                                                           "separator\u2028and\u2029paragraph",
                                                           "tab\there");

    /// The texts the hand escaper leaves unescaped: raw C0 characters other than LF, CR and TAB.
    private static final List<String> UNESCAPED_C0_TEXTS = List.of("form\ffeed", "c0 \u0001 \u0008 \u001F end");

    private static Option<String> decodedTomlContent(String json) {
        return JsonMapper.defaultJsonMapper()
                         .readTree(json)
                         .map(node -> node.path("tomlContent").asText(""))
                         .option();
    }

    /// Tripwire: today the hand escaper emits raw C0 control characters, so the body is invalid JSON or decodes to a different
    /// text.
    @Test
    void configRequestBody_unescapedControlChars_doNotRoundTripToday_tripwire() {
        for (var text : UNESCAPED_C0_TEXTS) {
            assertThat(decodedTomlContent(BootstrapPhaseFormation.buildConfigJson(text))).as(TS_PR0_LANE_B + " (" + text.codePoints().boxed().toList() + ")")
                                                                                       .isNotEqualTo(Option.some(text));
        }
    }

    /// R-WIRE: the body is built with `JsonMapper`, so the decoded `tomlContent` equals the input exactly.
    @Disabled("TS PR0 lane B")
    @Test
    void configRequestBody_roundTripsExactly() {
        for (var text : WIRE_TEXTS) {
            assertThat(decodedTomlContent(BootstrapPhaseFormation.buildConfigJson(text))).as(text.codePoints().boxed().toList().toString())
                                                                                       .isEqualTo(Option.some(text));
        }
    }
}
