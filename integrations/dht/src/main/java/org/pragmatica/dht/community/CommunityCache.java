// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.community;

import java.util.LinkedHashMap;
import java.util.TreeSet;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.Verify.Is;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// The `dht-community` cache store (DHT spec §dht-community, ruling C-DHT-10): a standalone byte-capped least-recently-used
/// store with a per-entry time to live, keyed by [CacheKey]. Zero disk, zero anchors. It is best effort: loss is a miss
/// (OD-04), the global ring and the core key-value store stay the source of truth, and a refused or evicted value costs a
/// later miss, never a wrong answer.
///
/// Three decisions the spec leaves open, all pinned by tests:
///
/// - **Expiry is AT the deadline.** An entry stored at `t` with `ttl` is live for `[t, t + ttl)`: a read at `t + ttl` is a
///   miss. A deadline that would overflow `long` saturates at `Long.MAX_VALUE` (never expires within the clock's range).
/// - **No timer, no wheel tick.** The clock is the injected `LongSupplier`; every public operation first drops the entries
///   whose deadline has passed (a deadline-ordered index, so the cost is the number dropped), then acts. An expired entry is
///   therefore never returned and never counts against the cap, and nothing runs in the background that could read wall
///   time. The clock is assumed not to run backwards: a backwards reading only delays expiry.
/// - **A refused put drops the key's older entry.** A value above the cap (or a non-positive ttl) is refused, and the entry
///   the key held before is removed too, so a caller that meant to replace a value never has the previous one served as
///   current. The value is copied on `put` and on `get`.
///
/// Thread safety: one lock guards the map, the deadline index and the byte count; no operation calls out while holding it
/// except the injected clock.
public final class CommunityCache {
    private record Expiry(long deadlineMillis, long sequence, CacheKey key) implements Comparable<Expiry> {
        static Expiry expiry(long deadlineMillis, long sequence, CacheKey key) {
            return new Expiry(deadlineMillis, sequence, key);
        }

        @Override
        public int compareTo(Expiry other) {
            var byDeadline = Long.compare(deadlineMillis, other.deadlineMillis);

            return byDeadline != 0
                   ? byDeadline
                   : Long.compare(sequence, other.sequence);
        }
    }

    private record Entry(byte[] bytes, Expiry expiry) {
        static Entry entry(byte[] bytes, Expiry expiry) {
            return new Entry(bytes, expiry);
        }
    }

    private final Object lock = new Object();
    // Access-ordered: `get` moves the entry to the end, so the first entry is the least recently used.
    private final LinkedHashMap<CacheKey, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final TreeSet<Expiry> expiries = new TreeSet<>();
    private final long maxBytes;
    private final LongSupplier clockMillis;
    private long usedBytes;
    private long sequence;

    private CommunityCache(long maxBytes, LongSupplier clockMillis) {
        this.maxBytes = maxBytes;
        this.clockMillis = clockMillis;
    }

    public static Result<CommunityCache> communityCache(long maxBytes, LongSupplier clockMillis) {
        return Verify.ensure(maxBytes, Is::positive, CommunityCacheError.InvalidCapacity.FACTORY).map(cap -> new CommunityCache(cap,
                                                                                                                                clockMillis));
    }

    /// The live value for `key`, or none when it was never stored, was evicted, invalidated or has expired. A hit counts as
    /// a use for eviction. The returned array is the caller's own copy.
    public Option<byte[]> get(CacheKey key) {
        return atNow(_ -> copyOf(key));
    }

    /// Stores a copy of `value` under `key` for `ttlMillis`, evicting least recently used entries until it fits. Refused
    /// with [CommunityCacheError.InvalidTtl] or [CommunityCacheError.TooLarge], in which case the key's older entry is
    /// dropped as well.
    public Result<Unit> put(CacheKey key, byte[] value, long ttlMillis) {
        return Verify.ensure(ttlMillis, Is::positive, CommunityCacheError.InvalidTtl.FACTORY)
                     .flatMap(_ -> fitsCap(value))
                     .map(_ -> store(key,
                                     value.clone(),
                                     ttlMillis))
                     .onFailure(_ -> invalidate(key));
    }

    /// Removes the entry for `key` and its bytes from the accounting; true when a live entry was removed.
    public boolean invalidate(CacheKey key) {
        return atNow(_ -> unlink(key).isPresent());
    }

    /// Bytes held by live entries; never above [#maxBytes] once a put has returned.
    public long usedBytes() {
        return atNow(_ -> usedBytes);
    }

    public long maxBytes() {
        return maxBytes;
    }

    /// Number of live entries.
    public int size() {
        return atNow(_ -> entries.size());
    }

    private Result<Long> fitsCap(byte[] value) {
        return Verify.ensure((long) value.length,
                             Is::lessThanOrEqualTo,
                             maxBytes,
                             size -> CommunityCacheError.TooLarge.tooLarge(size, maxBytes));
    }

    private Unit store(CacheKey key, byte[] value, long ttlMillis) {
        return atNow(now -> replace(key, value, deadline(now, ttlMillis)));
    }

    private Unit replace(CacheKey key, byte[] value, long deadlineMillis) {
        unlink(key);
        evictFor(value.length);

        return link(key, value, deadlineMillis);
    }

    private static long deadline(long now, long ttlMillis) {
        return ttlMillis > Long.MAX_VALUE - now
               ? Long.MAX_VALUE
               : now + ttlMillis;
    }

    /// The one place that reads the clock: drops everything expired at that reading, then runs `body` with it.
    private <T> T atNow(LongFunction<T> body) {
        synchronized (lock) {
            var now = clockMillis.getAsLong();

            purgeExpired(now);

            return body.apply(now);
        }
    }

    private Option<byte[]> copyOf(CacheKey key) {
        return option(entries.get(key)).map(CommunityCache::bytesCopy);
    }

    private static byte[] bytesCopy(Entry entry) {
        return entry.bytes()
                    .clone();
    }

    /// Unlinks expired entries one at a time until none is left; the generator performs the unlink, the sentinel element
    /// that ends the stream does nothing.
    private long purgeExpired(long now) {
        return Stream.generate(() -> unlinkNextExpired(now))
                     .takeWhile(Option::isPresent)
                     .count();
    }

    private Option<Entry> unlinkNextExpired(long now) {
        return nextExpired(now).flatMap(this::unlinkExpiry);
    }

    private Option<Entry> unlinkExpiry(Expiry expiry) {
        return unlink(expiry.key());
    }

    private Option<Expiry> nextExpired(long now) {
        return expiries.isEmpty()
               ? none()
               : some(expiries.first()).filter(expiry -> expiry.deadlineMillis() <= now);
    }

    /// Unlinks the least recently used entry while `size` more bytes would not fit. The `takeWhile` test runs before each
    /// unlink, after the previous one, so it stops as soon as the value fits; the eldest entry is looked up only after the
    /// test passed, when the map cannot be empty (`size` is at most the cap, so an empty map always fits it).
    private long evictFor(long size) {
        return Stream.generate(() -> size)
                     .takeWhile(this::exceedsCap)
                     .map(_ -> unlink(eldestKey()))
                     .count();
    }

    private boolean exceedsCap(long size) {
        return usedBytes + size > maxBytes;
    }

    private CacheKey eldestKey() {
        return entries.firstEntry()
                      .getKey();
    }

    private Unit link(CacheKey key, byte[] bytes, long deadlineMillis) {
        var expiry = Expiry.expiry(deadlineMillis, ++sequence, key);

        entries.put(key, Entry.entry(bytes, expiry));
        expiries.add(expiry);
        usedBytes += bytes.length;

        return unit();
    }

    private Option<Entry> unlink(CacheKey key) {
        return option(entries.remove(key)).onPresent(this::release);
    }

    private boolean release(Entry entry) {
        usedBytes -= entry.bytes().length;

        return expiries.remove(entry.expiry());
    }
}
