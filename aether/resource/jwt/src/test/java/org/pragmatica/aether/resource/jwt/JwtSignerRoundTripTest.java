// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.security.JwtSigners;
import org.pragmatica.aether.resource.token.JwtSigner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.aether.resource.jwt.JwtFixtures.OTHER_SECRET;
import static org.pragmatica.aether.resource.jwt.JwtFixtures.SECRET;

/// #3800 E3 at the library seam: a token the provisioned signer issues verifies with the runtime's own
/// HttpAuthenticator.jwtValidator over the same JwtConfig; a token signed with any other secret is refused.
class JwtSignerRoundTripTest {
    private static JwtSigner provisioned(String secret) {
        return JwtFixtures.provision(JwtFixtures.stampedFrom(JwtFixtures.hs256(secret)))
                          .fold(cause -> fail("provision must succeed: " + cause.message()), signer -> signer);
    }

    @Test
    void tokenFromTheProvisionedSigner_verifiesWithTheRuntimeAuthenticator() {
        var token = JwtFixtures.token(provisioned(SECRET));

        assertThat(JwtFixtures.accepts(JwtFixtures.hs256(SECRET), token)).isTrue();
    }

    @Test
    void tokenFromAnotherRuntimesSigner_isRefusedByTheRuntimeAuthenticator() {
        var token = JwtFixtures.token(provisioned(OTHER_SECRET));

        assertThat(JwtFixtures.accepts(JwtFixtures.hs256(SECRET), token)).isFalse();
    }

    /// Control independent of the factory: the verifier discriminates secrets, so the refusal above is meaningful.
    @Test
    void verifier_refusesATokenSignedDirectlyWithAnotherSecret_andAcceptsOneSignedWithItsOwn() {
        var other = JwtFixtures.token(JwtSigners.jwtSigner(JwtFixtures.hs256(OTHER_SECRET)).unwrap());
        var own = JwtFixtures.token(JwtSigners.jwtSigner(JwtFixtures.hs256(SECRET)).unwrap());

        assertThat(JwtFixtures.accepts(JwtFixtures.hs256(SECRET), other)).isFalse();
        assertThat(JwtFixtures.accepts(JwtFixtures.hs256(SECRET), own)).isTrue();
    }
}
