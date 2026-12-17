// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.json;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108: what a client reads of a refused JSON body is the request's own diagnostics (the expected type and field
/// path, a value object's refusal), never the text of the Jackson exception that carried them. The sentinel is in the
/// exception text or in a refusal's `message()`, which is for logs.
class JsonErrorClientTextTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    private record Refusal(String message, String clientMessage) implements Cause {}

    record Token(String value) {
        public static Result<Token> token(String value) {
            return new Refusal(SENTINEL + " " + value, "token refused: " + value).result();
        }
    }

    record Plain(String name, int count) {}

    record Holder(Token token) {}

    private static Cause failure(String json, Class<?> type) {
        return JsonMapper.valueObjectJsonMapper()
                         .readString(json, TypeToken.typeToken(type))
                         .fold(cause -> cause, _ -> new Refusal("not a failure", "not a failure"));
    }

    @Test
    void valueObjectRefusal_answersTheDomainCausesClientText_notTheExceptions() {
        var cause = failure("{\"value\":\"nope\"}", Token.class);

        assertThat(cause).isInstanceOf(JsonError.ValueObjectRefused.class);
        assertThat(cause.clientMessage()).isEqualTo("token refused: nope");
        assertThat(cause.message()).contains(SENTINEL);
    }

    @Test
    void valueObjectRefusal_nestedInARecord_isFoundThroughJacksonsWrapping() {
        assertThat(failure("{\"token\":\"nope\"}", Holder.class).clientMessage()).isEqualTo("token refused: nope");
    }

    @Test
    void typeMismatch_clientText_isTheExpectedTypeAndPath_notTheOffendingValue() {
        var cause = failure("{\"name\":\"x\",\"count\":\"" + SENTINEL + "\"}", Plain.class);

        assertThat(cause).isInstanceOf(JsonError.TypeMismatch.class);
        assertThat(cause.clientMessage()).startsWith("Type mismatch: expected int at ").contains("count");
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }

    @Test
    void typeMismatch_clientText_hasNoDanglingPath() {
        assertThat(JsonError.TypeMismatch.typeMismatch("Plain", "unknown", "").clientMessage())
            .isEqualTo("Type mismatch: expected Plain");
    }
}
