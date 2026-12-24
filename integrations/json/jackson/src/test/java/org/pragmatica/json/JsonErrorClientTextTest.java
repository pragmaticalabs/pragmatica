// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.json;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Patch;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;

import java.util.List;
import java.util.Map;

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

    record Tags(List<Patch<String>> tags) {}

    record Outcome(Result<String> outcome) {}

    record Dictionary(Map<String, Patch<String>> entries) {}

    private static Cause failure(String json, Class<?> type) {
        return JsonMapper.valueObjectJsonMapper()
                         .readString(json, TypeToken.typeToken(type))
                         .fold(cause -> cause, _ -> new Refusal("not a failure", "not a failure"));
    }

    @Test
    void valueObjectRefusal_answersTheDomainCausesClientText_notTheExceptions() {
        var cause = failure("{\"value\":\"nope\"}", Token.class);

        assertThat(cause).isInstanceOf(JsonError.Refused.class);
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

    // Every refusal our deserializers author rides as a typed cause and answers its own client text; the diagnostic
    // stays in message(). The rows below fix that for each site, and the last rows pin the Jackson-native shapes.

    @Test
    void patchPosition_refusal_answersTheFixedReason_notATypeMismatch() {
        var cause = failure("{\"tags\":[\"a\",null]}", Tags.class);

        assertThat(cause).isInstanceOf(JsonError.Refused.class);
        assertThat(cause.clientMessage()).isEqualTo(PatchDeserializer.POSITION);
        assertThat(cause.message()).contains(PatchDeserializer.POSITION);
    }

    @Test
    void patchPosition_refusal_inAMapValue_answersTheFixedReason() {
        var cause = failure("{\"entries\":{\"k\":\"v\"}}", Dictionary.class);

        assertThat(cause.clientMessage()).startsWith(PatchDeserializer.POSITION);
        assertThat(cause.clientMessage()).doesNotStartWith("Type mismatch");
    }

    @Test
    void missingMember_answersTheSchemaText_notATypeMismatch() {
        var cause = failure("{}", Token.class);

        assertThat(cause).isInstanceOf(JsonError.Refused.class);
        assertThat(cause.clientMessage()).isEqualTo("Missing member 'value' of value object Token");
        assertThat(cause.message()).contains("Missing member 'value' of value object Token");
    }

    @Test
    void nullMember_answersTheSchemaText_notATypeMismatch() {
        var cause = failure("{\"value\":null}", Token.class);

        assertThat(cause).isInstanceOf(JsonError.Refused.class);
        assertThat(cause.clientMessage()).isEqualTo("Null member 'value' of value object Token");
        assertThat(cause.message()).contains("Null member 'value' of value object Token");
    }

    // A value object nested in a record is bare (decided by its position), so its object form is not a member
    // refusal of ours: Jackson's own String reader mismatches it, and the fixed TypeMismatch shape answers.
    @Test
    void valueObjectObjectForm_nestedInARecord_isAJacksonNativeMismatch() {
        var cause = failure("{\"token\":{}}", Holder.class);

        assertThat(cause).isInstanceOf(JsonError.TypeMismatch.class);
        assertThat(cause.clientMessage()).startsWith("Type mismatch: expected String at ");
    }

    @Test
    void resultThatIsNotAnObject_answersTheFixedRefusalText() {
        var cause = failure("{\"outcome\":\"" + SENTINEL + "\"}", Outcome.class);

        assertThat(cause).isInstanceOf(JsonError.Refused.class);
        assertThat(cause.clientMessage()).isEqualTo("Expected START_OBJECT token");
    }

    @Test
    void jacksonNativeMismatch_stillAnswersTheFixedTypeMismatchShape() {
        var cause = failure("[1,2]", Plain.class);

        assertThat(cause).isInstanceOf(JsonError.TypeMismatch.class);
        assertThat(cause.clientMessage()).startsWith("Type mismatch: expected ");
    }

    @Test
    void refusalText_neverCarriesTheCallersValue() {
        var cause = failure("{\"tags\":[\"" + SENTINEL + "\"]}", Tags.class);

        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
