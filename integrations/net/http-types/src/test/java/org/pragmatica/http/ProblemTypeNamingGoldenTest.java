// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http;

import java.util.List;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1, condition 2), the naming half of the golden: how a declaring sealed chain becomes a URN.
/// EVERY row here is a GUESS marked as such (the ruling leaves the kebab-case conversion rules open): the CTO accepts or
/// changes each on purpose by editing this table. The rows are test-local types, so the table needs no other module.
///
/// SKELETON: the enabled test pins today's `about:blank`; the real golden is `@Disabled` beside it (enable it, delete the
/// tripwire, when the derivation lands). The ruled example is `urn:pragmatica:problem:user-error.not-found`.
class ProblemTypeNamingGoldenTest {
    private static final String P = "urn:pragmatica:problem:";

    sealed interface HTTPError extends Cause {
        record TimedOut(String message) implements HTTPError {}
    }

    sealed interface Http2Error extends Cause {
        record StreamReset(String message) implements Http2Error {}
    }

    sealed interface ParseError extends Cause {
        record JSONInvalid(String message) implements ParseError {}
    }

    sealed interface Outer extends Cause {
        sealed interface Mid extends Outer {
            record Leaf(String message) implements Mid {}
        }
    }

    enum Kind implements Cause {
        FIRST, SECOND;

        @Override
        public String message() {
            return name();
        }
    }

    private record Row(Cause cause, String urn) {}

    private static List<Row> table() {
        return List.of(
            // GUESS: an all-caps acronym is one word.
            new Row(new HTTPError.TimedOut("m"), P + "http-error.timed-out"),
            // GUESS: a digit stays with the word before it.
            new Row(new Http2Error.StreamReset("m"), P + "http2-error.stream-reset"),
            // GUESS: an acronym followed by a capitalised word splits before that word.
            new Row(new ParseError.JSONInvalid("m"), P + "parse-error.json-invalid"),
            // GUESS: only the root sealed type and the leaf name the URN; intermediate sealed types are not part of it.
            new Row(new Outer.Mid.Leaf("m"), P + "outer.leaf"),
            // GUESS: an enum constant is not part of the URN, its enum's simple name is the leaf (no root sealed type here).
            new Row(Kind.FIRST, P + "kind"));
    }

    /// TRIPWIRE (enabled): today every row answers about:blank. Red means the derivation landed: enable the golden.
    @Test
    void todaysTypes_areAllAboutBlank_tripwire() {
        for (var row : table()) {
            assertThat(ProblemDetail.fromCause(row.cause(), "/x", "req").type())
                .as(row.cause().getClass().getName())
                .isEqualTo("about:blank");
        }
    }

    @Disabled("#2791 part 2: enable when ProblemDetail derives `type`; delete the tripwire beside it")
    @Test
    void derivedTypes_matchTheNamingGolden() {
        for (var row : table()) {
            assertThat(ProblemDetail.fromCause(row.cause(), "/x", "req").type())
                .as(row.cause().getClass().getName())
                .isEqualTo(row.urn());
        }
    }
}
