// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;


/// RED STUB for the tests-only commit: never expires, never evicts, never validates.
public final class CommunityCache {
    private final Map<CacheKey, byte[]> entries = new HashMap<>();
    private final long maxBytes;

    private CommunityCache(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    public static Result<CommunityCache> communityCache(long maxBytes, LongSupplier clockMillis) {
        return success(new CommunityCache(maxBytes));
    }

    public Option<byte[]> get(CacheKey key) {
        return option(entries.get(key)).map(byte[]::clone);
    }

    public Result<Unit> put(CacheKey key, byte[] value, long ttlMillis) {
        entries.put(key, value.clone());

        return success(unit());
    }

    public boolean invalidate(CacheKey key) {
        return false;
    }

    public long usedBytes() {
        return entries.values()
                      .stream()
                      .mapToLong(v -> v.length)
                      .sum();
    }

    public long maxBytes() {
        return maxBytes;
    }

    public int size() {
        return entries.size();
    }
}
