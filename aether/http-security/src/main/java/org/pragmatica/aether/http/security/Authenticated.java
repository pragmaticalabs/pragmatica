// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// An authenticated request: the validated context and the ADMIN grant minted at the credential match, none otherwise.
/// The grant is reachable only through [#liveGrant()], which refuses once the grant's request scope has ended (#3907,
/// RULING C-3907-1): a route that holds an `Authenticated` past its request cannot read a grant around that check. The
/// raw grant is package-private to this package, where grants are minted and carried.
public final class Authenticated {
    private final SecurityContext context;
    private final Option<AdminGrant> grant;

    private Authenticated(SecurityContext context, Option<AdminGrant> grant) {
        this.context = context;
        this.grant = grant;
    }

    public static Authenticated authenticated(SecurityContext context, Option<AdminGrant> grant) {
        return new Authenticated(context, grant);
    }

    /// No grant: the outcome of every path that matched no ADMIN credential.
    public static Authenticated authenticated(SecurityContext context) {
        return authenticated(context, Option.none());
    }

    public SecurityContext context() {
        return context;
    }

    /// The same request, same grant, with another context: a carrier that narrows the context never reads the grant.
    public Authenticated withContext(SecurityContext other) {
        return authenticated(other, grant);
    }

    /// The grant, gated by liveness: none when no ADMIN credential matched, the grant while its request scope is bound
    /// on this thread, and [SecurityError#DEAD_GRANT] once that scope has ended (or on another thread). The only way
    /// to a grant from outside this package.
    ///
    /// The request scope is a `ScopedValue` and does not cross plain executors: a call from another thread is refused
    /// the same way. A handler that continues asynchronously resolves the grant here, on the request thread, before it
    /// hands off, and carries the result (RULING C-3907-2).
    public Result<Option<AdminGrant>> liveGrant() {
        return grant.filter(held -> !held.live())
                    .isPresent()
               ? SecurityError.DEAD_GRANT.result()
               : Result.success(grant);
    }

    /// The grant as minted, live or not. For the validators that mint it and the tests of that minting, in this
    /// package; routes live in other packages and read [#liveGrant()].
    Option<AdminGrant> mintedGrant() {
        return grant;
    }
}
