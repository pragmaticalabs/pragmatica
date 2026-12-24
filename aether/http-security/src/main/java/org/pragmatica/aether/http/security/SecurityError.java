// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.ProblemType;
import org.pragmatica.http.ProblemTypeAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;


public sealed interface SecurityError extends Cause, HttpStatusAware {
    /// Default 401 — most security failures are authentication-related. Authorization
    /// failures (AccessDenied, InsufficientRole) override to 403; server-side JWKS
    /// fetch failures override to 500.
    @Override
    default HttpStatus httpStatus() {
        return HttpStatus.UNAUTHORIZED;
    }

    /// RFC 6750 section 3.1 error code of the `WWW-Authenticate` challenge that accompanies a 401. A presented
    /// credential that cannot be accepted (malformed, bad signature, expired, wrong issuer/audience, unknown key,
    /// empty) is `invalid_token`; the code never says which check failed. A request that presented no credential
    /// carries no code (section 3: "the request lacks any authentication information"), a server-side failure is not
    /// the token's fault, and a 403 carries no challenge at all.
    default Option<String> challengeError() {
        return Option.some("invalid_token");
    }

    /// The challenge error code of any refusal [Cause]; nothing for a cause that is not a [SecurityError].
    static Option<String> challengeError(Cause cause) {
        return cause instanceof SecurityError error
               ? error.challengeError()
               : Option.none();
    }

    /// The `WWW-Authenticate` value for a 401: `<scheme> realm="<realm>"`, plus `error="<code>"` when a credential was
    /// presented and refused (see [#challengeError()]).
    static String challenge(String scheme, String realm, Cause cause) {
        return scheme + " realm=\"" + realm + "\"" + errorParameter(cause);
    }

    private static String errorParameter(Cause cause) {
        return challengeError(cause).map(code -> ", error=\"" + code + "\"")
                             .or("");
    }

    SecurityError MISSING_API_KEY = new MissingCredentials("X-API-Key header required");
    SecurityError INVALID_API_KEY = new InvalidCredentials("Invalid API key");
    /// #3248 (owner ruling): a missing JWT is `JWT token is missing`. It names no `Authorization` scheme -- the scheme is
    /// configurable (`auth_schemes`), so the text must not contradict it; the 401 `WWW-Authenticate` challenge carries
    /// the configured scheme.
    SecurityError MISSING_BEARER_TOKEN = new MissingCredentials("JWT token is missing");
    SecurityError MALFORMED_TOKEN = new InvalidCredentials("Malformed JWT token");
    /// The one cause a refused token is answered as when the client text must not say which check failed (signature,
    /// issuer, audience, key, not-yet-valid): the 401 `type` is derived from it, so the type hides the check as the text does.
    SecurityError INVALID_TOKEN = new InvalidCredentials("Invalid token");

    record MissingCredentials(String message) implements SecurityError {
        @Override
        public Option<String> challengeError() {
            return Option.none();
        }
    }

    /// `clientMessage` is the client-safe text of `message` (#2108): a message framed around another cause is built with
    /// [#framing], which derives it from that cause's `clientMessage()`, never its `message()`.
    record InvalidCredentials(String message, String clientMessage) implements SecurityError {
        public InvalidCredentials(String message) {
            this(message, message);
        }

        public static InvalidCredentials framing(Cause cause, Fn1<String, String> frame) {
            return new InvalidCredentials(frame.apply(cause.message()),
                                          frame.apply(cause.clientMessage()));
        }
    }

    record AccessDenied(String message) implements SecurityError {
        @Override
        public Option<String> challengeError() {
            return Option.none();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.FORBIDDEN;
        }
    }

    record TokenExpired(String message) implements SecurityError {}

    record TokenNotYetValid(String message) implements SecurityError {}

    record SignatureInvalid(String message) implements SecurityError {
        @Override
        public String clientMessage() {
            return "Invalid token signature";
        }
    }

    record IssuerMismatch(String message) implements SecurityError {}

    record AudienceMismatch(String message) implements SecurityError {}

    record KeyNotFound(String message) implements SecurityError {}

    /// #2926 (CTO ruling): a key-fetch failure is the SERVER failing, not the credential -- 503, never a challenge.
    record JwksFetchFailed(String message) implements SecurityError {
        @Override
        public String clientMessage() {
            return "Token verification keys are unavailable";
        }

        @Override
        public Option<String> challengeError() {
            return Option.none();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
    }

    SecurityError NO_VALIDATOR_CONFIGURED = new MissingCredentials("Route requires authentication but no security mode is configured");

    /// Reached only if [org.pragmatica.aether.http.handler.security.SecurityPolicy.Unspecified]
    /// (or the dead placeholder permitted type used to force switch exhaustiveness) somehow reaches
    /// a [SecurityValidator] directly, bypassing the resolution `AppHttpServer#isExplicitPolicy`
    /// performs before dispatch. Should never happen in production; denies rather than grants as
    /// defense in depth (#763/#772 review).
    SecurityError UNRESOLVED_POLICY = new MissingCredentials("Security policy was not resolved to a concrete value before reaching the validator");

    /// The route's policy names a credential type this node's `security_mode` does not serve --
    /// `BEARER_TOKEN` under `api-key` mode, or `API_KEY` under `jwt` mode. Reachable only through an
    /// operator security override, since neither value can be declared in `routes.toml`
    /// (`RouteSecurityLevel` parses only public/authenticated/role/unspecified) and
    /// `globalSecurityPolicy()` can only produce the policy matching the mode.
    ///
    /// These two arms previously returned SUCCESS with an anonymous, unauthenticated context and no
    /// credential inspected at all, so an operator override to the "wrong" credential type was a
    /// total authentication bypass rather than the lock-down it reads as (#866 review G1). Denying
    /// is the honest outcome: the node cannot enforce what was asked for, so it refuses rather than
    /// serving the route wide open.
    SecurityError UNENFORCEABLE_POLICY = new MissingCredentials("Route policy requires a credential type this node's security_mode does not serve");

    /// #3907 (RULING C-3907-1, C-3907-2): an ADMIN grant used after the request scope that minted it ended. The
    /// credential was not wrong, the holder outlived the request: a server-side fault, 500, never a challenge. The
    /// message names the grant and its scope for the server log; the client sees only the generic internal-error text.
    SecurityError DEAD_GRANT = new GrantExpired("The ADMIN grant was used after its request scope ended");

    record GrantExpired(String message) implements SecurityError, ProblemTypeAware {
        /// Generic by ruling C-3907-2: a dead grant is a server defect, and the grant and scope internals stay in the log.
        @Override
        public String clientMessage() {
            return HttpError.INTERNAL_ERROR_TEXT;
        }

        @Override
        public Option<String> challengeError() {
            return Option.none();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }

        /// RULING C-4031-1: a generic problem, no grant internals on the wire (server defect, C-3907-2), so no derived URN.
        @Override
        public String problemType() {
            return ProblemType.ABOUT_BLANK;
        }
    }

    record InsufficientRole(String message) implements SecurityError {
        @Override
        public Option<String> challengeError() {
            return Option.none();
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.FORBIDDEN;
        }
    }
}
