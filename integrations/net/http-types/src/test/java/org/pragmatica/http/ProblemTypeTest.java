// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.http;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1), red-first: the problem `type` is a URN derived from the Cause's declaring sealed
/// chain by ONE function; a cause with no sealed declaration stays `about:blank`.
///
/// The tests naming a derived URN are RED at the base (every factory answers `about:blank`); the `about:blank` tests are
/// the green guards for ruling condition (3). The prefix is written out here as a literal: the real constant is the
/// fix's to name (condition 1), and this literal is the one place the test needs updating when it is.
class ProblemTypeTest {
    private static final String BLANK = "about:blank";
    private static final String NOT_FOUND_URN = "urn:pragmatica:problem:order-error.not-found";
    private static final String ALREADY_EXISTS_URN = "urn:pragmatica:problem:order-error.already-exists";

    sealed interface OrderError extends Cause, HttpStatusAware {
        record NotFound(String message) implements OrderError {
            @Override
            public HttpStatus httpStatus() {
                return HttpStatus.NOT_FOUND;
            }
        }

        record AlreadyExists(String message) implements OrderError {
            @Override
            public HttpStatus httpStatus() {
                return HttpStatus.CONFLICT;
            }
        }
    }

    /// RED at base: the Cause-taking factory answers about:blank for a typed cause.
    @Test
    void fromCause_ofTypedCause_carriesTheDerivedUrn() {
        assertThat(ProblemDetail.fromCause(new OrderError.NotFound("order 7"), "/x", "req").type()).isEqualTo(NOT_FOUND_URN);
    }

    /// RED at base: a second variant of the same sealed chain gets its own tail (the tail is the variant, not the chain).
    @Test
    void fromCause_ofAnotherVariant_carriesItsOwnTail() {
        assertThat(ProblemDetail.fromCause(new OrderError.AlreadyExists("order 7"), "/x", "req").type()).isEqualTo(ALREADY_EXISTS_URN);
    }

    /// RED at base: the type is read through the HttpError wrapper (`status.with(cause)` is how every mapper wraps a
    /// cause), from the origin, not from the wrapper's own anonymous declaration.
    @Test
    void fromHttpError_wrappingTypedCause_carriesTheOriginsUrn() {
        var error = HttpStatus.NOT_FOUND.with(new OrderError.NotFound("order 7"));

        assertThat(ProblemDetail.fromHttpError(error, "/x", "req").type()).isEqualTo(NOT_FOUND_URN);
    }

    /// Green guard, ruling condition (3): a cause with no sealed declaration stays about:blank.
    @Test
    void fromCause_ofUntypedCause_staysAboutBlank() {
        assertThat(ProblemDetail.fromCause(Causes.cause("plain"), "/x", "req").type()).isEqualTo(BLANK);
    }

    /// Green guard, ruling condition (3): an unexpected exception (a lifted throwable) stays about:blank.
    @Test
    void fromCause_ofLiftedThrowable_staysAboutBlank() {
        assertThat(ProblemDetail.fromCause(Causes.fromThrowable(new IllegalStateException("boom")), "/x", "req").type())
            .isEqualTo(BLANK);
    }

    /// Green guard, ruling condition (3): an HttpError over an untyped origin stays about:blank.
    @Test
    void fromHttpError_wrappingUntypedCause_staysAboutBlank() {
        assertThat(ProblemDetail.fromHttpError(HttpStatus.CONFLICT.with(Causes.cause("plain")), "/x", "req").type()).isEqualTo(BLANK);
    }

    /// Green guard: the status-only factory has no cause and stays about:blank (route miss, route-not-ready, admission).
    @Test
    void problemDetail_withoutCause_staysAboutBlank() {
        assertThat(ProblemDetail.problemDetail(HttpStatus.NOT_FOUND, "no route", "/x", "req").type()).isEqualTo(BLANK);
    }
}
