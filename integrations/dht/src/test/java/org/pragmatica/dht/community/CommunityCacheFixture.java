// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Assertions;

import static org.pragmatica.dht.community.CacheKey.cacheKey;
import static org.pragmatica.dht.community.CommunityCache.communityCache;


/// Shared test setup: a cache over a manually advanced clock, so no test sleeps or reads wall time.
final class CommunityCacheFixture {
    static final long NO_EXPIRY = 1_000_000L;

    final AtomicLong clock = new AtomicLong(1_000);
    final CommunityCache cache;

    private CommunityCacheFixture(long maxBytes) {
        cache = communityCache(maxBytes, clock::get).unwrap();
    }

    static CommunityCacheFixture fixture(long maxBytes) {
        return new CommunityCacheFixture(maxBytes);
    }

    static CacheKey key(String name) {
        return cacheKey(name.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] value(int size, int fill) {
        var bytes = new byte[size];

        Arrays.fill(bytes, (byte) fill);

        return bytes;
    }

    CommunityCacheFixture advance(long millis) {
        clock.addAndGet(millis);

        return this;
    }

    CommunityCacheFixture put(String name, int size, long ttlMillis) {
        cache.put(key(name), value(size, 1), ttlMillis).onFailure(cause -> Assertions.fail(cause.message()));

        return this;
    }

    boolean hit(String name) {
        return cache.get(key(name))
                    .isPresent();
    }
}
