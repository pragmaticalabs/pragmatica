// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.token;

import org.pragmatica.lang.Result;


/// Issues HS256 login tokens (#2895) the HS256 verifier of #2880 accepts. The runtime builds it from the SAME JWT
/// configuration the verifier reads (shared secret, issuer, audience), so a token is valid for the verifier configured
/// beside it by construction; a slice receives it as `@Jwt JwtSigner` and never sees the secret.
///
/// Guarantees per operation: [#sign] yields a compact JWS with header `{"alg":"HS256","typ":"JWT"}` and claims `sub`,
/// `iat` (the clock now), `exp` (now plus the lifetime), `iss` and `aud` when the configuration names them, plus the
/// caller's extra claims; the MAC is HMAC-SHA256 over the signed content with the shared secret, the primitive the
/// verifier checks with. A token is NOT revocable: it stays valid until `exp`, and the signer holds ONE secret (no
/// `kid`, no key rotation). The implementation, and its factory, live in the runtime's HTTP security module.
public interface JwtSigner {
    /// The compact JWS for `claims`, or the runtime's security failure when the claims cannot be serialized or the MAC
    /// cannot be computed.
    Result<String> sign(JwtClaims claims);
}
