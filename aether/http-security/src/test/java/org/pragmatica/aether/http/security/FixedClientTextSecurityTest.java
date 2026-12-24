// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2108 (C-2108-1): a security cause built from a caught throwable keeps that throwable's text in `message()` (for the
/// log) and answers its client a FIXED text that names the failure class. The throwable's message is a sentinel; each
/// cause is built through the production construction of its site, and its client text must not carry the sentinel.
class FixedClientTextSecurityTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final Throwable FAILURE = new RuntimeException(SENTINEL);

    @Test
    void jwtTokenParserDecodeFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwtTokenParser.decodeFailed(FAILURE));
    }

    @Test
    void jwtSigningPayloadFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwtSigning.payloadFailed(FAILURE));
    }

    @Test
    void jwtSigningSigningFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwtSigning.signingFailed(FAILURE));
    }

    @Test
    void jwtSignatureVerifierVerificationFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwtSignatureVerifier.verificationFailed(FAILURE));
    }

    @Test
    void jwksKeyStoreFetchFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwksKeyStore.fetchFailed(FAILURE));
    }

    @Test
    void jwksKeyStoreKeyBuildFailed_clientMessageNeverCarriesTheThrowableText() {
        assertHidesSentinel(JwksKeyStore.keyBuildFailed(FAILURE));
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
