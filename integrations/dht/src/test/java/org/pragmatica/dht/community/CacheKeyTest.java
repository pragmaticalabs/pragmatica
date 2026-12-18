// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.community.CacheKey.cacheKey;
import static org.assertj.core.api.Assertions.assertThat;


/// Invariant 3: a cache key holds its bytes immutably and compares by content, and it converts to and from nothing but its
/// own bytes (ruling C-DHT-10: the type system is the enforcer, so a block id can never stand in for a cache key).
class CacheKeyTest {
    @Test
    void cacheKey_equalsByContent() {
        assertThat(cacheKey(new byte[]{1, 2, 3})).isEqualTo(cacheKey(new byte[]{1, 2, 3}))
                  .hasSameHashCodeAs(cacheKey(new byte[]{1, 2, 3}));
        assertThat(cacheKey(new byte[]{1, 2, 3})).isNotEqualTo(cacheKey(new byte[]{1, 2, 4}));
    }

    @Test
    void cacheKey_copiesInput_soLaterMutationDoesNotChangeKey() {
        var source = new byte[]{1, 2, 3};
        var key = cacheKey(source);
        var hash = key.hashCode();

        source[0] = 9;
        assertThat(key.bytes()).containsExactly(1, 2, 3);
        assertThat(key.hashCode()).isEqualTo(hash);
    }

    @Test
    void bytes_returnsCopy_soCallerCannotChangeKey() {
        var key = cacheKey(new byte[]{1, 2, 3});

        key.bytes() [0] = 9;
        assertThat(key.bytes()).containsExactly(1, 2, 3);
    }

    @Test
    void cacheKey_acceptsEmptyBytes() {
        assertThat(cacheKey(new byte[0])).isEqualTo(cacheKey(new byte[0]));
    }

    @Test
    void cacheKey_hasNoConversion_toOrFromAnotherKeyType() {
        var foreign = Arrays.stream(CacheKey.class.getDeclaredMethods())
                            .filter(m -> Modifier.isPublic(m.getModifiers()))
                            .filter(CacheKeyTest::mentionsForeignType)
                            .map(Method::getName)
                            .toList();

        assertThat(foreign).isEmpty();
    }

    private static boolean mentionsForeignType(Method method) {
        var allowed = List.of(byte[].class, CacheKey.class, Object.class, boolean.class, int.class, String.class);

        return ! allowed.contains(method.getReturnType()) || Arrays.stream(method.getParameterTypes()).anyMatch(type -> !allowed.contains(type));
    }
}
