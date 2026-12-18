// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.util.Arrays;
import java.util.HexFormat;


/// The key of one community-cache entry (DHT spec §dht-community, ruling C-DHT-10). An opaque byte string, in-process only:
/// it has no codec and no wire tag, because the cache frames are wave 2.
///
/// A cache key is deliberately not a block id: a block id names its content (D-I8), a cache key names nothing about its
/// value. No method of this type or of [CommunityCache] converts between the two, and this module does not see the storage
/// module's block id at all, so no path that verifies or dedups by block id can be handed a cache key.
///
/// The bytes are copied on construction and on access, and equality is by content, so a key never changes after
/// construction whatever the caller does to the array it passed in or to the array it read out, and two keys with the same
/// bytes address the same entry. The empty key is a valid key.
public record CacheKey(byte[] bytes) {
    public CacheKey {
        bytes = bytes.clone();
    }

    public static CacheKey cacheKey(byte[] bytes) {
        return new CacheKey(bytes);
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CacheKey key && Arrays.equals(bytes, key.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "CacheKey[" + HexFormat.of().formatHex(bytes) + "]";
    }
}
