// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.util.stream.IntStream;

import org.pragmatica.dht.community.CommunityCacheError.InvalidCapacity;
import org.pragmatica.dht.community.CommunityCacheError.TooLarge;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.community.CommunityCache.communityCache;
import static org.pragmatica.dht.community.CommunityCacheFixture.NO_EXPIRY;
import static org.pragmatica.dht.community.CommunityCacheFixture.fixture;
import static org.pragmatica.dht.community.CommunityCacheFixture.key;
import static org.pragmatica.dht.community.CommunityCacheFixture.value;
import static org.assertj.core.api.Assertions.assertThat;


/// Invariant 2: used bytes never exceed the cap after a put returns, and eviction is least recently used, a get counting as
/// a use. A value larger than the cap is refused with [TooLarge], and the refusal also drops the key's older entry, so a
/// refused put never leaves the previous value to be served as if it were current.
class CommunityCacheLruTest {
    @Test
    void put_evictsLeastRecentlyUsed_whenOverCap() {
        var f = fixture(100).put("a", 60, NO_EXPIRY).put("b", 60, NO_EXPIRY);

        assertThat(f.hit("a")).isFalse();
        assertThat(f.hit("b")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(60);
    }

    @Test
    void put_keepsRecentlyRead_whenEvicting() {
        var f = fixture(100).put("a", 40, NO_EXPIRY).put("b", 40, NO_EXPIRY);

        assertThat(f.hit("a")).isTrue();
        f.put("c", 40, NO_EXPIRY);
        assertThat(f.hit("b")).isFalse();
        assertThat(f.hit("a")).isTrue();
        assertThat(f.hit("c")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(80);
    }

    @Test
    void put_evictsSeveral_whenOneLargeValueNeedsRoom() {
        var f = fixture(100).put("a", 30, NO_EXPIRY)
                       .put("b", 30, NO_EXPIRY)
                       .put("c", 30, NO_EXPIRY)
                       .put("d", 80, NO_EXPIRY);

        assertThat(f.cache.size()).isEqualTo(1);
        assertThat(f.cache.usedBytes()).isEqualTo(80);
        assertThat(f.hit("d")).isTrue();
    }

    @Test
    void put_acceptsValue_equalToCap() {
        var f = fixture(100).put("a", 100, NO_EXPIRY);

        assertThat(f.hit("a")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(100);
    }

    @Test
    void put_refusesValue_largerThanCap() {
        var f = fixture(100).put("keep", 50, NO_EXPIRY);

        f.cache.put(key("big"),
                    value(101, 1),
                    NO_EXPIRY)
               .onSuccess(_ -> Assertions.fail("a value above the cap must be refused"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(TooLarge.class));
        assertThat(f.hit("big")).isFalse();
        assertThat(f.hit("keep")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(50);
    }

    @Test
    void put_dropsStaleEntry_whenRefusedForSize() {
        var f = fixture(100).put("a", 50, NO_EXPIRY);

        f.cache.put(key("a"), value(101, 2), NO_EXPIRY);
        assertThat(f.hit("a")).isFalse();
        assertThat(f.cache.usedBytes()).isZero();
    }

    @Test
    void put_accountsSizeDelta_onRePutShrinking() {
        var f = fixture(100).put("a", 60, NO_EXPIRY).put("a", 30, NO_EXPIRY);

        assertThat(f.cache.usedBytes()).isEqualTo(30);
        assertThat(f.cache.size()).isEqualTo(1);
    }

    @Test
    void put_accountsSizeDelta_onRePutGrowing() {
        var f = fixture(100).put("a", 30, NO_EXPIRY).put("b", 10, NO_EXPIRY).put("a", 90, NO_EXPIRY);

        assertThat(f.cache.usedBytes()).isEqualTo(100);
        assertThat(f.hit("a")).isTrue();
        assertThat(f.hit("b")).isTrue();
    }

    @Test
    void put_evictsOthers_onRePutGrowingPastCap() {
        var f = fixture(100).put("a", 30, NO_EXPIRY)
                       .put("b", 10, NO_EXPIRY)
                       .put("c", 10, NO_EXPIRY)
                       .put("a", 95, NO_EXPIRY);

        assertThat(f.cache.usedBytes()).isEqualTo(95);
        assertThat(f.cache.size()).isEqualTo(1);
        assertThat(f.hit("a")).isTrue();
    }

    @Test
    void put_replacesBytes_onRePut() {
        var f = fixture(100);

        f.cache.put(key("a"), value(10, 1), NO_EXPIRY);
        f.cache.put(key("a"), value(10, 2), NO_EXPIRY);
        assertThat(f.cache.get(key("a")).map(b -> b[0]).or((byte) 0)).isEqualTo((byte) 2);
    }

    @Test
    void put_countsRePutAsUse_whenEvicting() {
        var f = fixture(100).put("a", 40, NO_EXPIRY)
                       .put("b", 40, NO_EXPIRY)
                       .put("a", 40, NO_EXPIRY)
                       .put("c", 40, NO_EXPIRY);

        assertThat(f.hit("b")).isFalse();
        assertThat(f.hit("a")).isTrue();
    }

    @Test
    void put_dropsExpiredBeforeEvictingLive() {
        var f = fixture(100).put("live", 30, NO_EXPIRY).put("short", 60, 10).advance(10).put("new", 60, NO_EXPIRY);

        assertThat(f.hit("live")).isTrue();
        assertThat(f.hit("short")).isFalse();
        assertThat(f.hit("new")).isTrue();
        assertThat(f.cache.usedBytes()).isEqualTo(90);
    }

    @Test
    void usedBytes_neverExceedsCap_afterManyPuts() {
        var f = fixture(100);

        IntStream.range(0, 200).forEach(i -> putAndCheckCap(f, i));
    }

    private static void putAndCheckCap(CommunityCacheFixture f, int i) {
        f.put("k" + (i % 17), 1 + (i * 7) % 60, NO_EXPIRY);
        assertThat(f.cache.usedBytes()).isLessThanOrEqualTo(100);
    }

    @Test
    void communityCache_refuses_nonPositiveCap() {
        communityCache(0,
                       () -> 0L).onSuccess(_ -> Assertions.fail("cap 0 must be refused"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(InvalidCapacity.class));
    }
}
