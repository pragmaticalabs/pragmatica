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
/// The tests naming a derived URN were RED at the base (every factory answered `about:blank`); the `about:blank` tests are
/// the guards for ruling condition (3). The prefix is written out here as a literal, pinned apart from
/// [ProblemType#PREFIX].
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

        enum Mode implements OrderError {
            FAST;

            @Override
            public String message() {
                return name();
            }

            @Override
            public HttpStatus httpStatus() {
                return HttpStatus.BAD_REQUEST;
            }
        }
    }

    /// the Cause-taking factory answers about:blank for a typed cause.
    @Test
    void fromCause_ofTypedCause_carriesTheDerivedUrn() {
        assertThat(ProblemDetail.fromCause(new OrderError.NotFound("order 7"), "/x", "req").type()).isEqualTo(NOT_FOUND_URN);
    }

    /// a second variant of the same sealed chain gets its own tail (the tail is the variant, not the chain).
    @Test
    void fromCause_ofAnotherVariant_carriesItsOwnTail() {
        assertThat(ProblemDetail.fromCause(new OrderError.AlreadyExists("order 7"), "/x", "req").type()).isEqualTo(ALREADY_EXISTS_URN);
    }

    /// the type is read through the HttpError wrapper (`status.with(cause)` is how every mapper wraps a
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

    record Declared(String message, String problemType) implements ProblemTypeAware {}

    /// Condition (4): a cause declaring its own absolute URI wins over the derivation.
    @Test
    void problemTypeAware_declaredAbsoluteUri_winsOverDerivation() {
        var cause = new Declared("m", "https://example.org/problems/declared");

        assertThat(ProblemDetail.fromCause(cause, "/x", "req").type()).isEqualTo("https://example.org/problems/declared");
    }

    /// A declaration that is not an absolute URI never reaches the wire.
    @Test
    void problemTypeAware_relativeOrMalformedDeclaration_isAboutBlank() {
        assertThat(ProblemType.of(new Declared("m", "relative/path"))).isEqualTo(BLANK);
        assertThat(ProblemType.of(new Declared("m", "not a uri"))).isEqualTo(BLANK);
        assertThat(ProblemType.of(new Declared("m", null))).isEqualTo(BLANK);
    }

    /// The override also wins when the declaring cause sits behind the HttpError wrapper.
    @Test
    void problemTypeAware_behindHttpError_isSeenThrough() {
        var error = HttpStatus.CONFLICT.with(new Declared("m", "urn:example:declared"));

        assertThat(ProblemDetail.fromHttpError(error, "/x", "req").type()).isEqualTo("urn:example:declared");
    }

    /// The cause-taking factory for emitters that choose their own status and text derives the same type.
    @Test
    void problemDetail_withCauseAndStatus_derivesTheSameType() {
        var problem = ProblemDetail.problemDetail(new OrderError.NotFound("order 7"), HttpStatus.NOT_FOUND, "text", "/x", "req");

        assertThat(problem.type()).isEqualTo(NOT_FOUND_URN);
        assertThat(problem.status()).isEqualTo(404);
        assertThat(problem.detail().or("")).isEqualTo("text");
    }

    private static final String INVOICE_DERIVED_URN = "urn:pragmatica:problem:invoice-error.disputed";

    sealed interface InvoiceError extends Cause {
        record Disputed(String message, String problemType) implements InvoiceError, ProblemTypeAware {}
    }

    /// Precedence (#4031 review, item 4): a cause that is BOTH inside a sealed Cause chain (so derivable) AND declares an
    /// absolute URI answers the declaration. The derivation is asserted for the same class first, so the test cannot pass
    /// for want of anything to override.
    @Test
    void sealedChainCause_declaringAbsoluteUri_declarationWinsOverDerivedUrn() {
        var cause = new InvoiceError.Disputed("m", "https://example.org/problems/disputed");

        assertThat(ProblemType.derivedFor(InvoiceError.Disputed.class)).isEqualTo(INVOICE_DERIVED_URN);
        assertThat(ProblemType.of(cause)).isEqualTo("https://example.org/problems/disputed");
        assertThat(ProblemDetail.fromCause(cause, "/x", "req").type()).isEqualTo("https://example.org/problems/disputed");
    }

    /// The same derivable cause with a declaration that is not an absolute URI: the malformed override never reaches the
    /// wire (see [ProblemTypeAware]) and does not hand the decision back to the derivation: the type is about:blank.
    /// A declaration replaces the derivation as a whole, it is not a preference ahead of it.
    @Test
    void sealedChainCause_declaringMalformedUri_isAboutBlankNotDerived() {
        assertThat(ProblemType.derivedFor(InvoiceError.Disputed.class)).isEqualTo(INVOICE_DERIVED_URN);
        assertThat(ProblemType.of(new InvoiceError.Disputed("m", "relative/path"))).isEqualTo(BLANK);
        assertThat(ProblemType.of(new InvoiceError.Disputed("m", " "))).isEqualTo(BLANK);
        assertThat(ProblemType.of(new InvoiceError.Disputed("m", null))).isEqualTo(BLANK);
    }

    /// The class-based entry point agrees with the instance path for an undeclared cause, and an enum constant answers
    /// its enum's name as the leaf.
    @Test
    void derivedFor_agreesWithTheInstancePath() {
        assertThat(ProblemType.derivedFor(OrderError.NotFound.class)).isEqualTo(NOT_FOUND_URN);
        assertThat(ProblemType.derivedFor(OrderError.NotFound.class)).isEqualTo(ProblemType.of(new OrderError.NotFound("m")));
        assertThat(ProblemType.derivedFor(OrderError.Mode.class)).isEqualTo("urn:pragmatica:problem:order-error.mode");
        assertThat(ProblemType.of(OrderError.Mode.FAST)).isEqualTo("urn:pragmatica:problem:order-error.mode");
    }
}
