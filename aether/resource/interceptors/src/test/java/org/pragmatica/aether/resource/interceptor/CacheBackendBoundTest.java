// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.interceptor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.testing.ControlledTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Promise.promise;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #2024: a backend that never completes a call left the intercepted call pending for ever. Each backend
/// call is now bounded; these tests use a backend that stays silent on one operation at a time. The wait
/// below is deliberately longer than the bound, so it fails only when the call is not bounded.
class CacheBackendBoundTest {
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private static final Fn1<Object, ?> IDENTITY = Fn1.id();

    private enum Refused implements Cause {
        PUT;
        @Override
        public String message() {
            return "put refused";
        }
    }

    /// An in-memory backend whose operations can be told to stay silent or refuse.
    private static final class ScriptedBackend implements CacheBackend {
        private final Map<Object, Object> entries = new ConcurrentHashMap<>();
        private final Promise<Unit> pendingPut = promise();
        private final Promise<Unit> removedAfterLanding = promise();
        private volatile boolean landed;
        private boolean silentGet;
        private boolean silentPut;
        private boolean refusedPut;
        private boolean silentRemove;

        @Override
        public Promise<Option<Object>> get(Object key) {
            return silentGet
                   ? promise()
                   : Promise.success(option(entries.get(key)));
        }

        @Override
        public Promise<Unit> put(Object key, Object value) {
            if (silentPut) {
                return pendingPut;
            }

            if (refusedPut) {
                return Refused.PUT.promise();
            }

            entries.put(key, value);

            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> remove(Object key) {
            if (silentRemove) {
                return promise();
            }

            entries.remove(key);
            if (landed) {
                removedAfterLanding.succeed(Unit.unit());
            }

            return Promise.unitPromise();
        }

        /// The write given up on is applied after all, and then reported finished.
        void landPendingPut(Object key, Object value) {
            entries.put(key, value);
            landed = true;
            pendingPut.succeed(Unit.unit());
        }

        /// The write given up on is applied, and then reported failed.
        void landPendingPutReportedFailed(Object key, Object value) {
            entries.put(key, value);
            landed = true;
            pendingPut.fail(Refused.PUT);
        }
    }

    @Test
    void cacheAside_getNeverAnswers_runsTheMethodAndReturns() {
        var backend = new ScriptedBackend();

        backend.silentGet = true;
        var call = intercepted(backend, CacheStrategy.CACHE_ASIDE).apply("k");
        // The documented bound, written out: the constant itself must not move unnoticed.
        time.never(call::isResolved, timeSpan(4_999).millis());
        time.until(call::isResolved, timeSpan(1).millis());
        assertThat(answered(call)).isEqualTo("result-k");
    }

    @Test
    void writeThrough_putNeverAnswers_returnsTheMethodsValue() {
        var backend = new ScriptedBackend();

        backend.silentPut = true;
        assertThat(callOnce(backend, CacheStrategy.WRITE_THROUGH)).isEqualTo("result-k");
    }

    @Test
    void writeAround_removeNeverAnswers_returnsTheMethodsValue() {
        var backend = new ScriptedBackend();

        backend.silentRemove = true;
        assertThat(callOnce(backend, CacheStrategy.WRITE_AROUND)).isEqualTo("result-k");
    }

    @Test
    void writeThrough_putRefusedAndRemoveNeverAnswers_returnsTheMethodsValue() {
        var backend = new ScriptedBackend();

        backend.refusedPut = true;
        backend.silentRemove = true;
        assertThat(callOnce(backend, CacheStrategy.WRITE_THROUGH)).isEqualTo("result-k");
    }

    @Test
    void givenUpPut_appliedAfterALaterInvalidation_isRemovedAgain() {
        var backend = new ScriptedBackend();

        backend.silentPut = true;
        callOnce(backend, CacheStrategy.WRITE_THROUGH);
        callOnce(backend, CacheStrategy.WRITE_AROUND);
        backend.landPendingPut("k", "result-k");
        assertThat(backend.removedAfterLanding.await(timeSpan(5).seconds()).isSuccess()).as("the late write is removed")
                  .isTrue();
        assertThat(backend.entries).doesNotContainKey("k");
    }

    @Test
    void givenUpPut_appliedThenReportedFailed_isRemovedAgain() {
        var backend = new ScriptedBackend();

        backend.silentPut = true;
        callOnce(backend, CacheStrategy.WRITE_THROUGH);
        backend.landPendingPutReportedFailed("k", "result-k");
        assertThat(backend.removedAfterLanding.await(timeSpan(5).seconds()).isSuccess()).as("the late write is removed whatever the backend reports")
                  .isTrue();
        assertThat(backend.entries).doesNotContainKey("k");
    }

    @Test
    void unansweredCalls_warnOncePerIntervalForOneInterceptor() {
        var backend = new ScriptedBackend();

        backend.silentGet = true;
        var interceptor = new CacheMethodInterceptor(backend, CacheStrategy.CACHE_ASIDE, IDENTITY);
        var method = interceptor.intercept((String request) -> Promise.success("result-" + request));
        var beforeAny = interceptor.lastUnansweredWarnNanos().get();

        answered(method.apply("k"));
        var afterFirst = interceptor.lastUnansweredWarnNanos().get();

        answered(method.apply("other"));
        assertThat(afterFirst).isNotEqualTo(beforeAny);
        assertThat(interceptor.lastUnansweredWarnNanos().get()).isEqualTo(afterFirst);
    }

    private static String callOnce(CacheBackend backend, CacheStrategy strategy) {
        return answered(intercepted(backend, strategy).apply("k"));
    }

    private static Fn1<Promise<String>, String> intercepted(CacheBackend backend, CacheStrategy strategy) {
        return new CacheMethodInterceptor(backend, strategy, IDENTITY).intercept((String request) -> Promise.success("result-" + request));
    }

    private static String answered(Promise<String> call) {
        return call.await(timeSpan(12).seconds())
                   .fold(cause -> fail("the call must return within the bound, got " + cause.message()),
                         value -> value);
    }
}
