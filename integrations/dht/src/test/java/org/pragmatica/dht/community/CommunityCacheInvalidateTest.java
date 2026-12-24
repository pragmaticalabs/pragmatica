// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.community.CommunityCacheFixture.NO_EXPIRY;
import static org.pragmatica.dht.community.CommunityCacheFixture.fixture;
import static org.pragmatica.dht.community.CommunityCacheFixture.key;
import static org.pragmatica.dht.community.CommunityCacheFixture.value;
import static org.assertj.core.api.Assertions.assertThat;


/// Invariant 4: invalidate removes the entry and its bytes from the accounting. Plus the copy discipline of the stored
/// value: the cache holds its own bytes, whatever the caller does to the arrays it put or read.
class CommunityCacheInvalidateTest {
    @Test
    void invalidate_removesEntryAndBytes() {
        var f = fixture(100).put("a", 40, NO_EXPIRY).put("b", 30, NO_EXPIRY);

        assertThat(f.cache.invalidate(key("a"))).isTrue();
        assertThat(f.hit("a")).isFalse();
        assertThat(f.hit("b")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(30);
        assertThat(f.cache.size()).isEqualTo(1);
    }

    @Test
    void invalidate_reportsAbsence_whenKeyUnknown() {
        var f = fixture(100).put("a", 40, NO_EXPIRY);

        assertThat(f.cache.invalidate(key("zzz"))).isFalse();
        assertThat(f.cache.usedBytes()).isEqualTo(40);
    }

    @Test
    void invalidate_freesRoom_forLaterPut() {
        var f = fixture(100).put("a", 60, NO_EXPIRY).put("b", 40, NO_EXPIRY);

        f.cache.invalidate(key("a"));
        f.put("c", 60, NO_EXPIRY);
        assertThat(f.hit("b")).isTrue();
        assertThat(f.hit("c")).isTrue();
    }

    @Test
    void invalidate_isNoOp_afterEntryExpired() {
        var f = fixture(100).put("a", 40, 10).advance(10);

        assertThat(f.cache.invalidate(key("a"))).isFalse();
        assertThat(f.cache.usedBytes()).isZero();
    }

    @Test
    void get_returnsCopy_soCallerCannotChangeStoredBytes() {
        var f = fixture(100);

        f.cache.put(key("a"), value(4, 7), NO_EXPIRY);
        f.cache.get(key("a")).onPresent(bytes -> bytes[0] = 99);
        assertThat(f.cache.get(key("a")).map(b -> b[0]).or((byte) 0)).isEqualTo((byte) 7);
    }

    @Test
    void put_storesCopy_soCallerCannotChangeStoredBytes() {
        var f = fixture(100);
        var source = value(4, 7);

        f.cache.put(key("a"), source, NO_EXPIRY);
        source[0] = 99;
        assertThat(f.cache.get(key("a")).map(b -> b[0]).or((byte) 0)).isEqualTo((byte) 7);
    }
}
