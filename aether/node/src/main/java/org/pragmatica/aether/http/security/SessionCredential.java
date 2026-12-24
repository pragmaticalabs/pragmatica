// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http.security;

import java.util.function.BooleanSupplier;

import org.pragmatica.aether.http.handler.security.SecurityContext;


/// What a connection that outlives its request keeps of the credential it was opened with: the validated context, and
/// a check that the credential still holds. The presented key itself is never kept.
public record SessionCredential(SecurityContext context, BooleanSupplier validity) {
    public static SessionCredential sessionCredential(SecurityContext context, BooleanSupplier validity) {
        return new SessionCredential(context, validity);
    }

    /// A credential with no stored record (a config-file key): it holds for as long as the session is open.
    public static SessionCredential unrecorded(SecurityContext context) {
        return sessionCredential(context, () -> true);
    }

    public boolean stillHolds() {
        return validity.getAsBoolean();
    }
}
