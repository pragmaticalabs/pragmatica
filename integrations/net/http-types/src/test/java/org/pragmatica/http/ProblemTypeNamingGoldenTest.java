// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1, condition 2), the naming half of the golden: how a declaring sealed chain becomes a URN.
/// EVERY row here is a GUESS pinned on purpose (the ruling leaves the kebab-case conversion and the root/leaf choice
/// open): the CTO accepts or changes each by editing this table, and a rename shows as a diff here. The rows are
/// test-local types, so the table needs no other module. The ruled example is `urn:pragmatica:problem:user-error.not-found`.
class ProblemTypeNamingGoldenTest {
    private static final String P = "urn:pragmatica:problem:";
    private static final String BLANK = "about:blank";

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

    sealed interface UserError extends Cause {
        record NotFound(String message) implements UserError {}
    }

    sealed interface Upload extends Cause {
        enum Malformed implements Upload {
            BAD_FRAME, BAD_HEADER;

            @Override
            public String message() {
                return name();
            }
        }
    }

    sealed interface Left extends Cause {}

    sealed interface Right extends Cause {}

    record Both(String message) implements Left, Right {}

    enum Kind implements Cause {
        FIRST, SECOND;

        @Override
        public String message() {
            return name();
        }
    }

    sealed interface Forwarding extends HttpError {
        record NotSent(String message) implements Forwarding {
            @Override
            public HttpStatus status() {
                return HttpStatus.BAD_GATEWAY;
            }
        }
    }

    private record Row(Cause cause, String urn) {}

    private static List<Row> table() {
        return List.of(
            // The ruled example.
            new Row(new UserError.NotFound("m"), P + "user-error.not-found"),
            // GUESS: an all-caps acronym is one word.
            new Row(new HTTPError.TimedOut("m"), P + "http-error.timed-out"),
            // GUESS: a digit stays with the word before it.
            new Row(new Http2Error.StreamReset("m"), P + "http2-error.stream-reset"),
            // GUESS: an acronym followed by a capitalised word splits before that word.
            new Row(new ParseError.JSONInvalid("m"), P + "parse-error.json-invalid"),
            // GUESS: only the root sealed type and the leaf name the URN; intermediate sealed types are not part of it.
            new Row(new Outer.Mid.Leaf("m"), P + "outer.leaf"),
            // GUESS: an enum constant is not part of the URN; its enum's simple name is the leaf, whichever constant it is.
            new Row(Upload.Malformed.BAD_FRAME, P + "upload.malformed"),
            new Row(Upload.Malformed.BAD_HEADER, P + "upload.malformed"),
            // GUESS: a cause that is itself an HttpError in a sealed chain derives from itself, not from its origin.
            new Row(new Forwarding.NotSent("m"), P + "forwarding.not-sent"),
            // GUESS: an enum that is not declared in a sealed chain has no root, so it stays about:blank.
            new Row(Kind.FIRST, BLANK),
            // GUESS: two unrelated sealed roots make the name ambiguous, so it stays about:blank.
            new Row(new Both("m"), BLANK));
    }

    @Test
    void derivedTypes_matchTheNamingGolden() {
        for (var row : table()) {
            assertThat(ProblemDetail.fromCause(row.cause(), "/x", "req").type())
                .as(row.cause().getClass().getName())
                .isEqualTo(row.urn());
        }
    }
}
