// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import java.io.Serializable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.security.JwtSignerSource;
import org.pragmatica.aether.http.security.JwtSigners;
import org.pragmatica.aether.resource.token.JwtClaims;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.aether.resource.jwt.JwtFixtures.SECRET;

/// #3800 E1 (RULING C-3800-1): the signer the application holds, and what the runtime carries to it, expose no key
/// material: no public method returns the secret, its config, or text/bytes (toString included); no serialization.
class JwtSignerSecretCustodyTest {
    private static final byte[] KEY = SECRET.getBytes(StandardCharsets.UTF_8);

    /// Public methods that could hand back key material: a String, byte[], JwtConfig or JwtSecret anywhere in the
    /// return type (the compact token inside Result<String> is not key material, so Result<String> is not flagged).
    private static List<String> keyReturningMethods(Class<?> type) {
        return Arrays.stream(type.getMethods())
                     .filter(method -> !Modifier.isStatic(method.getModifiers()))
                     .filter(method -> !method.getName().equals("toString"))
                     .filter(JwtSignerSecretCustodyTest::returnsKeyShapedType)
                     .map(Method::toGenericString)
                     .toList();
    }

    private static boolean returnsKeyShapedType(Method method) {
        var returned = method.getGenericReturnType().getTypeName();

        return method.getReturnType() == String.class || returned.contains("byte[]") || returned.contains("JwtConfig")
               || returned.contains("JwtSecret");
    }

    private static boolean rendersKey(Object value) {
        var text = String.valueOf(value);

        return List.of(SECRET,
                       Base64.getEncoder().encodeToString(KEY),
                       Base64.getUrlEncoder().withoutPadding().encodeToString(KEY),
                       HexFormat.of().formatHex(KEY),
                       Arrays.toString(KEY))
                   .stream()
                   .anyMatch(text::contains);
    }

    private static void assertCustody(Object holder) {
        assertThat(keyReturningMethods(holder.getClass())).as("public methods of %s returning key-shaped types", holder.getClass()).isEmpty();
        assertThat(rendersKey(holder)).as("toString of %s", holder.getClass()).isFalse();
        assertThat(holder).as("serialization would write what the holder captured").isNotInstanceOf(Serializable.class);
    }

    @Test
    void signerBuiltFromTheConfig_exposesNoKeyMaterial() {
        var signer = JwtSigners.jwtSigner(JwtFixtures.hs256(SECRET)).unwrap();

        assertCustody(signer);
        assertThat(keyReturningMethods(JwtSigner.class)).isEmpty();
    }

    @Test
    void sourceTheRuntimeStamps_exposesNoKeyMaterial() {
        var source = JwtSignerSource.jwtSignerSource(JwtFixtures.hs256(SECRET));

        assertCustody(source);
        assertThat(keyReturningMethods(JwtSignerSource.class)).isEmpty();
    }

    @Test
    void signerProvisionedForTheApplication_exposesNoKeyMaterial() {
        var signer = JwtFixtures.provision(JwtFixtures.stampedFrom(JwtFixtures.hs256(SECRET)))
                                .fold(cause -> fail("provision must succeed: " + cause.message()),
                                      provisioned -> provisioned);

        assertCustody(signer);
    }

    /// Positive control: the detector flags a signer that leaks, so the three tests above cannot pass vacuously.
    @Test
    void detector_flagsASignerThatRendersAndReturnsItsKey() {
        var leaky = new LeakySigner();

        assertThat(rendersKey(leaky)).isTrue();
        assertThat(keyReturningMethods(LeakySigner.class)).hasSize(2);
        assertThat(leaky).isInstanceOf(Serializable.class);
    }

    public static final class LeakySigner implements JwtSigner, Serializable {
        @Override
        public Result<String> sign(JwtClaims claims) {
            return Result.success("token");
        }

        public String secret() {
            return SECRET;
        }

        public byte[] key() {
            return KEY.clone();
        }

        @Override
        public String toString() {
            return "LeakySigner[" + SECRET + "]";
        }
    }
}
