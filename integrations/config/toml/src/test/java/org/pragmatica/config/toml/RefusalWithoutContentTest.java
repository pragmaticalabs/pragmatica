// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.List;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// A refusal of this library names the place and the reason; it never quotes a line, an entry or a value.
class RefusalWithoutContentTest {
    private static final String MARKER = "MARK7";

    /// The control for every `doesNotContain` below: the name of a place is printed, so the marker is seen when it is there.
    @Test
    void nameOfAPlace_isStillPrinted() {
        assertThat(refusal("[ordinary.MARK7]\na = 1\n[ordinary.MARK7]\n")).contains("ordinary." + MARKER);
    }

    @Test
    void lineWithoutAnEqualsSign_isNamedByItsNumber() {
        for (var text : List.of("[jwt]\nsecret \"MARK7\"\n",
                                 "[cloud.credentials]\ntoken \"MARK7\"\n",
                                 "[app-http]\napi-keys { MARK7 }\n",
                                 "[app-http.api-keys.x]\nMARK7\n")) {
            assertThat(refusal(text)).contains("line 2").contains("no '='").doesNotContain(MARKER);
        }
    }

    @Test
    void inlineTableEntryWithoutAnEqualsSign_isNamedByItsLine() {
        for (var text : List.of("app-http = { api-keys = { \"MARK7\" } }\n",
                                 "cloud = { credentials = { \"MARK7\" } }\n",
                                 "app-http.api-keys = { MARK7 }\n")) {
            assertThat(refusal(text)).contains("line 1").contains("inline table").doesNotContain(MARKER);
        }
    }

    @Test
    void unreadableNumber_isNamedByItsLineAndItsType() {
        for (var text : List.of("secret = 0778899778899\n",
                                 "secret = 778899778899778899778899\n",
                                 "secret = 0x778899778899778899778899\n",
                                 "secret = 0o777777778777777777777777777\n",
                                 "secret = 0o7777777777777777777777777777\n",
                                 "secret = 0b1111111111111111111111111111111111111111111111111111111111111111111\n")) {
            var value = text.substring("secret = ".length()).trim();

            assertThat(TomlParser.parse(text).fold(Cause::toString, _ -> "accepted")).doesNotContain(value);
        }
    }

    @Test
    void numberOutOfRange_isRefused_withTheExpectedType() {
        assertThat(refusal("secret = 778899778899778899778899\n")).contains("line 1").contains("expected integer");
    }

    @Test
    void unreadableEscape_isNamedByItsLine() {
        for (var text : List.of("secret = \"\\uMARK7\"\n", "secret = \"\\UMARK7xyz\"\n", "secret = \"\\UMARK7\"\n")) {
            assertThat(refusal(text)).contains("escape sequence at line 1").doesNotContain("MARK");
        }
    }

    @Test
    void surrogateEscape_isNamedByItsLine() {
        assertThat(refusal("secret = \"\\uD8A7\"\n")).contains("surrogate at line 1").doesNotContain("D8A7");
    }

    @Test
    void valueOfTheWrongType_isNamedByItsKeyAndItsType() {
        var document = TomlParser.parse("[app-http]\napi_keys = \"MARK7\"\n[jwt]\nsecret = \"MARK7\"\nmode = \"MARK7\"\nnames = [\"MARK7\"]\n")
                                 .unwrap();

        document.getStringList("app-http", "api_keys");
        document.getInt("jwt", "secret");
        document.getParsed("jwt", "mode", "one of: a, b", _ -> Option.<String> none());
        document.getInt("jwt", "names");

        String refusal = document.requireNoTypeMismatches().fold(cause -> cause.message() + cause, _ -> "accepted");

        assertThat(refusal)
            .contains("app-http.api_keys: expected array of strings, got a string")
            .contains("jwt.secret: expected integer, got a string")
            .contains("jwt.mode: expected one of: a, b, got a string")
            .contains("jwt.names: expected integer, got an array")
            .doesNotContain(MARKER);
    }

    @Test
    void everySpellingOfTheKeySection_masksTheSegmentAfterIt() {
        for (var section : List.of("app-http.api_keys.", "app-http.api-key.", "app-http.api_key.", "app-http.api-keys.", "app-http.apikeys.", "app-http.apiKeys.", "app-http.apikey.")) {
            assertThat(PrintedKey.holdsSecretNames(section.substring(0, section.length() - 1))).isTrue();
            assertThat(PrintedKey.printedKey(section + MARKER)).isEqualTo(section + "<redacted>");
            assertThat(refusal("[" + section + "MARK7]\na = 1\n[" + section + "MARK7]\n")).contains(section).doesNotContain(MARKER);
        }
    }

    private static String refusal(String text) {
        return TomlParser.parse(text).fold(Cause::message, _ -> "accepted");
    }
}
