// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.interceptor;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.slice.MethodInterceptor;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Fail-open by construction (#279): the cache is an accelerator, not a dependency. A backend that
/// cannot answer a `get` reads as a MISS and the method runs; a backend that cannot take a `put`
/// does not fail a call whose business work already succeeded. The failure is logged at DEBUG —
/// a per-call WARN during a DHT outage would be an unbounded log on the hottest path (#718's
/// lesson); the outage itself is visible on the backend's own side.
///
/// ### A backend that does not answer
/// The intercepted call waits at most [#BACKEND_CALL_BOUND] for each backend call: an unanswered
/// `get` reads as a miss, an unanswered `put` or `remove` is given up. The bound is per backend
/// call, so a backend that answers nothing delays `CACHE_ASIDE` by three bounds (`get`, `put`, the
/// `remove` after a failed put), the write strategies by at most two, and `WRITE_BACK`, which does
/// not wait, by none. Each case is logged at WARN at most once per 30 s per interceptor; every one
/// is logged at DEBUG.
///
/// Giving up does not cancel the backend's work, so a given-up write can still be applied LATER,
/// after a newer invalidation, and bring back a stale entry. For a `put` the interceptor removes
/// the key again once the backend reports that put finished. Stale reads remain possible: between
/// the late write and that removal; until the entry expires, when the backend never reports, or
/// reports before the write is applied; and in `TIERED` mode, where a given-up `get` that answers
/// late still copies the shared value into the local tier.
///
/// A given-up `remove` has no compensation: the call succeeds and the old value stays served until
/// the backend applies it, or until the entry expires if it never does. This covers the
/// `WRITE_AROUND` invalidation and the `remove` after a failed or given-up `put`. In `TIERED` mode
/// the local tier is cleared and the shared one is not: a read before the shared `remove` applies
/// copies the old value back, and that copy is served until it expires (`ttl_seconds` from the
/// copy), even after the shared entry is gone.
/// The removal after a late `put` is one attempt: if it fails or is not answered, the stale value
/// stays until the entry expires.
///
/// `cacheName` names the shared backend in those log lines; [CacheInterceptorFactory] supplies it,
/// and an interceptor built directly over a backend carries none.
@SuppressWarnings("unchecked")
public record CacheMethodInterceptor(CacheBackend cache,
                                     CacheStrategy strategy,
                                     Fn1<Object, ?> keyExtractor,
                                     Option<String> cacheName,
                                     AtomicLong lastUnansweredWarnNanos) implements MethodInterceptor {
    private static final Logger log = LoggerFactory.getLogger(CacheMethodInterceptor.class);
    /// Longer than the 3 s a DHT write can spend waiting for replica evidence, and much shorter than
    /// the DHT's 30 s operation timeout: a cache call slower than this is not accelerating anything.
    static final TimeSpan BACKEND_CALL_BOUND = timeSpan(5).seconds();
    private static final TimeSpan UNANSWERED_WARN_INTERVAL = timeSpan(30).seconds();

    public CacheMethodInterceptor(CacheBackend cache, CacheStrategy strategy, Fn1<Object, ?> keyExtractor) {
        this(cache, strategy, keyExtractor, Option.none());
    }

    public CacheMethodInterceptor(CacheBackend cache,
                                  CacheStrategy strategy,
                                  Fn1<Object, ?> keyExtractor,
                                  Option<String> cacheName) {
        this(cache,
             strategy,
             keyExtractor,
             cacheName,
             new AtomicLong(Time.nanos() - UNANSWERED_WARN_INTERVAL.nanos()));
    }

    /// Equality is the configuration. When this interceptor last warned is log state, not part of it.
    @Override
    public boolean equals(Object other) {
        return other instanceof CacheMethodInterceptor that
               && Objects.equals(cache, that.cache)
               && strategy == that.strategy
               && Objects.equals(keyExtractor, that.keyExtractor)
               && Objects.equals(cacheName, that.cacheName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(cache, strategy, keyExtractor, cacheName);
    }

    @Override
    public <R, T> Fn1<Promise<R>, T> intercept(Fn1<Promise<R>, T> method) {
        return switch (strategy) {
            case CACHE_ASIDE, READ_THROUGH -> cacheAside(method);
            case WRITE_THROUGH -> writeThrough(method);
            case WRITE_BACK -> writeBack(method);
            case WRITE_AROUND -> writeAround(method);
        };
    }

    private <R, T> Fn1<Promise<R>, T> cacheAside(Fn1<Promise<R>, T> method) {
        return request -> {
            var key = extractKey(request);

            return lookup(key).flatMap(opt -> opt.map(cached -> Promise.<R> success((R) cached))
                                                 .or(() -> method.apply(request)
                                                                 .flatMap(value -> store(key, value).map(_ -> value))));
        };
    }

    private <R, T> Fn1<Promise<R>, T> writeThrough(Fn1<Promise<R>, T> method) {
        return request -> {
            var key = extractKey(request);

            return method.apply(request)
                         .flatMap(result -> store(key, result).map(_ -> result));
        };
    }

    private <R, T> Fn1<Promise<R>, T> writeBack(Fn1<Promise<R>, T> method) {
        return request -> {
            var key = extractKey(request);

            return method.apply(request)
                         .onSuccess(value -> store(key, value));
        };
    }

    private <R, T> Fn1<Promise<R>, T> writeAround(Fn1<Promise<R>, T> method) {
        return request -> {
            var key = extractKey(request);

            return method.apply(request)
                         .flatMap(value -> invalidate(key).map(_ -> value));
        };
    }

    /// A backend failure on read is a miss.
    private Promise<Option<Object>> lookup(Object key) {
        return bounded("get", cache.get(key), Unit::unit).recover(cause -> missBecause("get", key, cause));
    }

    /// A backend failure on write is absorbed; the method's result stands. Whatever the cache held
    /// for the key before is now stale against a write that DID happen, so a best-effort `remove`
    /// follows the failed put — also absorbed, since a full outage fails that too (review of
    /// #1084, N-1). Every strategy's put goes through here, so every dropped put is logged the
    /// same way (N-2).
    private Promise<Unit> store(Object key, Object value) {
        var put = cache.put(key, value);

        return bounded("put", put, () -> removeWhenFinished(key, put)).fold(result -> result.fold(cause -> invalidateAfterFailedPut(key,
                                                                                                                                    cause),
                                                                                                  Promise::success));
    }

    private Promise<Unit> invalidateAfterFailedPut(Object key, Cause cause) {
        skippedBecause("put", key, cause);

        return invalidate(key);
    }

    private Promise<Unit> invalidate(Object key) {
        return bounded("remove", cache.remove(key), Unit::unit).recover(cause -> skippedBecause("remove", key, cause));
    }

    /// Waits for `call` no longer than [#BACKEND_CALL_BOUND]. The gate resolves once, by the answer or by
    /// the bound, so exactly one of "answered in time" and "given up" happens. The backend's own promise
    /// is left unresolved, which is what lets `onGivenUp` still see it finish.
    private <V> Promise<V> bounded(String operation, Promise<V> call, Fn0<Unit> onGivenUp) {
        if (call.isResolved()) {
            return call;
        }

        var gate = Promise.<Unit> promise();

        call.onResultRun(() -> gate.succeed(Unit.unit()));

        return gate.timeout(BACKEND_CALL_BOUND)
                   .fold(inTime -> inTime.fold(cause -> givenUp(operation, cause, onGivenUp),
                                               _ -> call));
    }

    private <V> Promise<V> givenUp(String operation, Cause cause, Fn0<Unit> onGivenUp) {
        onGivenUp.apply();
        warnUnanswered(operation);

        return cause.promise();
    }

    /// BER: a put given up on may still be applied, over a newer invalidation, so the key is removed again
    /// when the backend reports it finished, whatever it reports. Guarantee: once that removal succeeds
    /// the late write is gone; nothing is done while the backend stays silent (the entry's expiry is then
    /// the limit). Removing a newer value too only costs a miss.
    private Unit removeWhenFinished(Object key, Promise<Unit> put) {
        put.onResultRun(() -> removeLateWrite(key));

        return Unit.unit();
    }

    @Contract
    private void removeLateWrite(Object key) {
        cache.remove(key).onFailure(cause -> skippedBecause("remove", key, cause));
    }

    private Unit warnUnanswered(String operation) {
        var now = Time.nanos();
        var previous = lastUnansweredWarnNanos.get();

        if (now - previous >= UNANSWERED_WARN_INTERVAL.nanos() && lastUnansweredWarnNanos.compareAndSet(previous, now)) {
            log.warn("Cache {} {} got no answer within {} ms, the call goes on without it (warned at most once per {} s)",
                     cacheName.or("<unnamed>"),
                     operation,
                     BACKEND_CALL_BOUND.millis(),
                     UNANSWERED_WARN_INTERVAL.millis() / 1000);
        }

        return Unit.unit();
    }

    private Option<Object> missBecause(String operation, Object key, Cause cause) {
        log.debug("Cache {} {} failed for key {}, treating as a miss: {}",
                  cacheName.or("<unnamed>"),
                  operation,
                  key,
                  cause.message());

        return Option.none();
    }

    private Unit skippedBecause(String operation, Object key, Cause cause) {
        log.debug("Cache {} {} failed for key {}, entry not cached: {}",
                  cacheName.or("<unnamed>"),
                  operation,
                  key,
                  cause.message());

        return Unit.unit();
    }

    @SuppressWarnings("unchecked")
    private <T> Object extractKey(T request) {
        return ((Fn1<Object, T>)(Fn1<?, ?>) keyExtractor).apply(request);
    }
}
