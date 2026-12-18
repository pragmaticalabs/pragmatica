// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import org.pragmatica.dht.community.CommunityCacheError.InvalidTtl;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.community.CommunityCacheFixture.NO_EXPIRY;
import static org.pragmatica.dht.community.CommunityCacheFixture.fixture;
import static org.pragmatica.dht.community.CommunityCacheFixture.key;
import static org.pragmatica.dht.community.CommunityCacheFixture.value;
import static org.assertj.core.api.Assertions.assertThat;


/// Invariant 1: an expired entry is never returned. An entry is expired AT its deadline: ttl 10 ms means present for the
/// 10 ms from the put, so a read at put + 10 ms is a miss and a read at put + 9 ms is a hit.
class CommunityCacheTtlTest {
    @Test
    void get_miss_afterTtlElapsed() {
        var f = fixture(100).put("a", 10, 10).advance(11);

        assertThat(f.hit("a")).isFalse();
    }

    @Test
    void get_miss_exactlyAtDeadline() {
        var f = fixture(100).put("a", 10, 10).advance(10);

        assertThat(f.hit("a")).isFalse();
    }

    @Test
    void get_hit_oneMillisecondBeforeDeadline() {
        var f = fixture(100).put("a", 10, 10).advance(9);

        assertThat(f.hit("a")).isTrue();
    }

    @Test
    void get_hit_afterRePutRefreshesDeadline() {
        var f = fixture(100).put("a", 10, 10).advance(9).put("a", 10, 10).advance(9);

        assertThat(f.hit("a")).isTrue();
    }

    @Test
    void get_miss_whenRePutShortensDeadline() {
        var f = fixture(100).put("a", 10, NO_EXPIRY).put("a", 10, 5).advance(5);

        assertThat(f.hit("a")).isFalse();
    }

    @Test
    void get_hit_withMaximumTtlNeverOverflowsDeadline() {
        var f = fixture(100).put("a", 10, Long.MAX_VALUE).advance(NO_EXPIRY);

        assertThat(f.hit("a")).isTrue();
    }

    @Test
    void get_leavesOtherEntriesLive_whenOneExpires() {
        var f = fixture(100).put("short", 10, 10).put("long", 10, NO_EXPIRY).advance(10);

        assertThat(f.hit("short")).isFalse();
        assertThat(f.hit("long")).isTrue();
    }

    @Test
    void usedBytes_excludesExpiredEntries() {
        var f = fixture(100).put("a", 40, 10).put("b", 30, NO_EXPIRY).advance(10);

        assertThat(f.cache.usedBytes()).isEqualTo(30);
        assertThat(f.cache.size()).isEqualTo(1);
    }

    @Test
    void put_refuses_nonPositiveTtl() {
        var f = fixture(100);

        f.cache.put(key("a"),
                    value(10, 1),
                    0)
               .onSuccess(_ -> Assertions.fail("ttl 0 must be refused"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(InvalidTtl.class));
        assertThat(f.hit("a")).isFalse();
    }

    @Test
    void put_dropsStaleEntry_whenRefusedForTtl() {
        var f = fixture(100).put("a", 10, NO_EXPIRY);

        f.cache.put(key("a"), value(10, 2), -1);
        assertThat(f.hit("a")).isFalse();
    }
}
