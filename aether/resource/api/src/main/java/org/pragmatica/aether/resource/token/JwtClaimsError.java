// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.token;

import java.util.List;
import java.util.Set;

import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.ProblemType;
import org.pragmatica.http.ProblemTypeAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// Why [JwtClaims#jwtClaims] refused its inputs. Lives beside [JwtClaims] in the slice-facing API, so it cannot be a
/// `SecurityError` (that type belongs to the runtime's HTTP security module, which this API must not depend on). Every
/// variant carries a FIXED `clientMessage()` naming its failure class (ruling C-2108-1); `message()` may add the
/// offending claim names for the log.
public sealed interface JwtClaimsError extends Cause, HttpStatusAware, ProblemTypeAware {
    /// The problem `type` the `SecurityError.InvalidCredentials` these refusals used to be derived (ruling C-4040-2). Written
    /// from [ProblemType#PREFIX] so the GA rename of the namespace carries over; a golden test pins it equal to
    /// `ProblemType.derivedFor(SecurityError.InvalidCredentials.class)`, which this module cannot name.
    String PROBLEM_TYPE = ProblemType.PREFIX + "security-error.invalid-credentials";

    /// 401, what the `SecurityError.InvalidCredentials` these refusals used to be answered (ruling C-4040-2): a slice route
    /// that returns the refusal keeps its status.
    @Override
    default HttpStatus httpStatus() {
        return HttpStatus.UNAUTHORIZED;
    }

    @Override
    default String problemType() {
        return PROBLEM_TYPE;
    }

    JwtClaimsError BLANK_SUBJECT = new BlankSubject();
    JwtClaimsError LIFETIME_OUT_OF_RANGE = new LifetimeOutOfRange();

    /// The subject is blank.
    record BlankSubject() implements JwtClaimsError {
        @Override
        public String message() {
            return "JWT subject is blank";
        }
    }

    /// The lifetime is not positive or exceeds [JwtClaims#MAX_LIFETIME].
    record LifetimeOutOfRange() implements JwtClaimsError {
        @Override
        public String message() {
            return "JWT lifetime must be positive and at most " + JwtClaims.MAX_LIFETIME;
        }
    }

    /// An extra claim collides with a registered claim the signer owns.
    record ReservedClaims(Set<String> registered, Set<String> offered) implements JwtClaimsError {
        @Override
        public String message() {
            return "JWT extra claims may not set registered claims " + registered + ", got " + offered;
        }

        @Override
        public String clientMessage() {
            return "JWT extra claims may not set registered claims";
        }
    }

    /// More than one check failed; `causes` is the composite of the individual [JwtClaimsError]s.
    record Several(Cause causes) implements JwtClaimsError {
        @Override
        public String message() {
            return causes.message();
        }

        @Override
        public String clientMessage() {
            return causes.clientMessage();
        }
    }

    static JwtClaimsError reservedClaims(Set<String> registered, Set<String> offered) {
        return new ReservedClaims(registered, offered);
    }

    /// `Result.all` collects every failure into one composite cause, even a single one; the caller gets one
    /// [JwtClaimsError]: the lone member when exactly one check failed, [Several] otherwise.
    static JwtClaimsError asClaimsError(Cause cause) {
        return some(cause.stream().toList()).filter(members -> members.size() == 1)
                   .flatMap(members -> claimsError(members.getFirst()))
                   .or(new Several(cause));
    }

    private static Option<JwtClaimsError> claimsError(Cause cause) {
        return cause instanceof JwtClaimsError error
               ? some(error)
               : none();
    }
}
