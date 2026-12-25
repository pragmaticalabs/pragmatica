/*
 *  Copyright (c) 2023-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.pragmatica.lang;

import java.util.Locale;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.utils.Causes;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class PromiseTest {
    private static final Cause FAULT_CAUSE = new CoreError.Fault("Test fault");
    private static final Result<Integer> FAULT = FAULT_CAUSE.result();

    @Test
    void promiseCanBeResolved() {
        var promise = Promise.<Integer>promise();
        var ref = new AtomicInteger();

        promise.resolve(Result.success(1));
        promise.onSuccess(ref::set);

        promise.await().onSuccess(v -> assertEquals(1, v));

        assertEquals(1, ref.get());
    }

    @Test
    void promiseCanSucceedAsynchronously() {
        Promise.<Integer>promise()
               .succeedAsync(() -> 1)
               .await()
               .onSuccess(v -> assertEquals(1, v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    void promiseCanFailAsynchronously() {
        Promise.<Integer>promise()
               .failAsync(() -> FAULT_CAUSE)
               .await()
               .onSuccessRun(Assertions::fail);
    }

    @Test
    void multipleAsyncResolutionsAreIgnored() throws InterruptedException {
        var attempts = 1000;
        var successCounter = new AtomicInteger(0);
        var failureCounter = new AtomicInteger(0);
        var latch = new CountDownLatch(1);
        var attemptsDone = new CountDownLatch(attempts);
        var promise = Promise.<Integer>promise().onSuccess(_ -> {
                                 successCounter.incrementAndGet();
                                 latch.countDown();
                             })
                             .onFailure(_ -> failureCounter.incrementAndGet());

        for (int i = 0; i < attempts; i++) {
            promise.async(p -> {
                p.succeed(123);
                attemptsDone.countDown();
            });
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Success handler was not invoked in time");
        assertTrue(attemptsDone.await(5, TimeUnit.SECONDS), "Not all resolution attempts completed in time");
        assertEquals(1, successCounter.get(), "Promise must be resolved only once");
        assertEquals(0, failureCounter.get(), "Promise must be resolved successfully");
    }

    @Test
    void resolvedPromiseCanBeCreated() {
        var promise = Promise.resolved(Result.success(1));

        assertTrue(promise.isResolved());
    }

    @Test
    void promiseCanBeCancelled() {
        var promise = Promise.<Integer>promise();

        promise.cancel().await()
               .onFailure(this::assertIsCancelled)
               .onSuccess(_ -> fail("Promise should be cancelled"));
    }

    /// #1605 contract guard, not a race fix: under the current implementation, actions attached BEFORE resolution
    /// run in attach order within one task (`PromiseImpl.processActions` → `runAll`), so the former trailing
    /// `onSuccessRun(latch::countDown)` never raced. The Promise contract does not promise that order for
    /// independent actions, so each action now releases the latch after its own effect.
    @Test
    void successActionsAreExecutedAfterResolutionWithSuccess() throws InterruptedException {
        var latch = new CountDownLatch(2);
        var ref1 = new AtomicInteger();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise()
                             .onSuccess(value -> {
                                 ref1.set(value);
                                 latch.countDown();
                             })
                             .onSuccessRun(() -> {
                                 ref2.set(true);
                                 latch.countDown();
                             });

        assertEquals(0, ref1.get());
        assertFalse(ref2.get());

        promise.resolve(Result.success(1));

        if (!latch.await(1, TimeUnit.SECONDS)) {
            fail("Promise is not resolved");
        }

        assertEquals(1, ref1.get());
        assertTrue(ref2.get());
    }

    @Test
    void successActionsAreNotExecutedAfterResolutionWithFailure() {
        var ref1 = new AtomicInteger();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise()
                             .onSuccess(ref1::set)
                             .onSuccessRun(() -> ref2.set(true));

        assertEquals(0, ref1.get());
        assertFalse(ref2.get());

        promise.resolve(FAULT).await();

        assertEquals(0, ref1.get());
        assertFalse(ref2.get());
    }

    @Test
    void failureActionsAreExecutedAfterResolutionWithFailure() {
        var integerPromise = Promise.<Integer>promise();
        var booleanPromise = Promise.<Boolean>promise();

        var promise = Promise.<Integer>promise()
                             .onFailure(integerPromise::fail)
                             .onFailureRun(() -> booleanPromise.succeed(true));

        promise.resolve(FAULT);

        Promise.all(integerPromise, booleanPromise)
               .id()
               .await();

        integerPromise.await()
                      .onFailure(this::assertIsFault)
                      .onSuccessRun(Assertions::fail);
        booleanPromise.await()
                      .onSuccess(Assertions::assertTrue)
                      .onFailureRun(Assertions::fail);
    }

    @Test
    void failureActionsAreNotExecutedAfterResolutionWithSuccess() {
        var ref1 = new AtomicReference<Cause>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise()
                             .onFailure(ref1::set)
                             .onFailureRun(() -> ref2.set(true));

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.resolve(Result.success(1)).await();

        assertNull(ref1.get());
        assertFalse(ref2.get());
    }

    @Test
    void resultActionsAreExecutedAfterResolutionWithSuccess() {
        var integerPromise = Promise.<Integer>promise();
        var booleanPromise = Promise.<Boolean>promise();

        var promise = Promise.<Integer>promise()
                             .onResult(integerPromise::resolve)
                             .onResultRun(() -> booleanPromise.succeed(true));

        promise.resolve(Result.success(1));

        Promise.all(integerPromise, booleanPromise)
               .id()
               .await()
               .onFailureRun(Assertions::fail);

        integerPromise.await()
                      .onSuccess(integer -> assertEquals(1, integer))
                      .onFailureRun(Assertions::fail);
        booleanPromise.await()
                      .onSuccess(Assertions::assertTrue)
                      .onFailureRun(Assertions::fail);
    }

    @Test
    void resultActionsAreExecutedAfterResolutionWithFailure() {
        var integerPromise = Promise.<Integer>promise();
        var booleanPromise = Promise.<Boolean>promise();
        var promise = Promise.<Integer>promise()
                             .onResult(integerPromise::resolve)
                             .onResultRun(() -> booleanPromise.succeed(true));

        promise.resolve(FAULT).await();

        Promise.all(integerPromise, booleanPromise)
               .id()
               .await()
               .onFailure(this::assertIsFault)
               .onSuccessRun(Assertions::fail);

        assertTrue(booleanPromise.isResolved());

        booleanPromise.await()
                      .onSuccess(Assertions::assertTrue)
                      .onFailureRun(Assertions::fail);
    }

    @Test
    void promiseCanBeRecovered() {
        Promise.<Integer>failure(Causes.cause("Test cause"))
               .recover(_ -> 1)
               .await()
               .onSuccess(v -> assertEquals(1, v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    void promiseResultCanBeMapped() {
        Promise.success(123)
               .mapResult(value -> Result.success(value + 1))
               .await()
               .onSuccess(v -> assertEquals(124, v))
               .onFailureRun(Assertions::fail);

        Promise.success(123)
               .mapResult(_ -> Result.failure(Causes.cause("Test cause")))
               .await()
               .onSuccessRun(Assertions::fail);
    }

    @Test
    void promiseCanBeUsedAfterTimeout() {
        var promise = Promise.promise(timeSpan(100).millis(), p -> p.succeed(1));

        assertFalse(promise.isResolved());

        promise.await()
               .onSuccess(v -> assertEquals(1, v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    void allPromisesCanBeFailedInBatch() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();

        assertFalse(promise1.isResolved());
        assertFalse(promise2.isResolved());
        assertFalse(promise3.isResolved());

        Promise.cancelAll(promise1, promise2, promise3);

        assertTrue(promise1.isResolved());
        assertTrue(promise2.isResolved());
        assertTrue(promise3.isResolved());

        assertTrue(promise1.await().isFailure());
        assertTrue(promise2.await().isFailure());
        assertTrue(promise3.await().isFailure());
    }

    @Test
    void awaitReturnsErrorAfterTimeoutThenPromiseRemainsInSameStateAndNoActionsAreExecuted() {
        var ref1 = new AtomicReference<Result<Integer>>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise()
                             .onResult(ref1::set)
                             .onResultRun(() -> ref2.set(true));

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.await(timeSpan(10).millis())
               .onFailure(this::assertIsTimeout)
               .onSuccess(_ -> fail("Timeout is expected"));

        assertNull(ref1.get());
        assertFalse(ref2.get());
    }

    @Test
    void resultActionsAreExecutedWhenPromiseIsResolvedToSuccess() throws InterruptedException {
        var latch = new CountDownLatch(3);
        var ref1 = new AtomicReference<Result<Integer>>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        var lastPromise = promise.onResult(newValue -> {
                                     ref1.set(newValue);
                                     latch.countDown();
                                 })
                                 .onResultRun(() -> {
                                     ref2.set(true);
                                     latch.countDown();
                                 })
                                 .withResult(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.succeedAsync(() -> 1);

        latch.await();

        assertEquals(Result.success(1), ref1.get());
        assertTrue(ref2.get());
        // #1605: `withResult`'s action counts down BEFORE its derived promise resolves, so `isResolved()` read
        // right after the latch opens can be false; await it instead.
        assertEquals(Result.success(1), lastPromise.await(timeSpan(1).seconds()));
    }

    /// #1188 — `withResult` is a DEPENDENT step: its action runs BEFORE the returned promise resolves. This
    /// is the guarantee (and the reason a latch released by the action cannot imply `isResolved()`); it is
    /// read deterministically from inside the action. Mutation that reddens it: implement `withResult` as
    /// the independent `onResult` (the returned promise is then the already-resolved source).
    @Test
    void withResult_runsTheActionBeforeTheReturnedPromiseResolves() {
        var source = Promise.<Integer>promise();
        var derived = new AtomicReference<Promise<Integer>>();
        var resolvedWhenActionRan = new AtomicReference<Boolean>();

        derived.set(source.withResult(_ -> resolvedWhenActionRan.set(derived.get().isResolved())));
        source.succeed(1);

        assertEquals(Result.success(1), derived.get().await(timeSpan(1).seconds()));
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
        while (resolvedWhenActionRan.get() == null && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertNotNull(resolvedWhenActionRan.get(), "control: the action ran");
        assertEquals(Boolean.FALSE, resolvedWhenActionRan.get(), "the action runs before the returned promise resolves");
    }

    /// #1188 — the consequence callers rely on: a step chained on `withResult`'s promise always observes the
    /// action's effect. Under the `onResult` mutation the action runs on another thread and the chained step
    /// reads the value before it is set.
    @Test
    void withResult_chainedStepAlwaysObservesTheActionsEffect() {
        for (int i = 0; i < 2_000; i++) {
            var source = Promise.<Integer>promise();
            var effect = new AtomicInteger();
            var observed = source.withResult(result -> result.onSuccess(effect::set))
                                 .map(_ -> effect.get());

            source.succeed(i + 1);
            assertEquals(Result.success(i + 1), observed.await(timeSpan(1).seconds()), "iteration " + i);
        }
    }

    @Test
    void resultActionsAreExecutedWhenPromiseIsResolvedToFailure() throws InterruptedException {
        var latch = new CountDownLatch(3);
        var ref1 = new AtomicReference<Result<Integer>>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        promise
                .onResult(newValue -> {
                    ref1.set(newValue);
                    latch.countDown();
                })
                .onResultRun(() -> {
                    ref2.set(true);
                    latch.countDown();
                })
                .withResult(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.resolve(Result.failure(Causes.cause("Test cause")));

        latch.await();

        assertEquals(Result.failure(Causes.cause("Test cause")), ref1.get());
        assertTrue(ref2.get());
    }

    @Test
    void successActionsAreExecutedWhenPromiseIsResolvedToSuccess() throws InterruptedException {
        var latch = new CountDownLatch(3);
        var ref1 = new AtomicReference<Integer>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        promise.onSuccess(newValue -> {
                   ref1.set(newValue);
                   latch.countDown();
               })
               .onSuccessRun(() -> {
                   ref2.set(true);
                   latch.countDown();
               })
               .withSuccess(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.succeedAsync(() -> 1);

        latch.await();

        assertEquals(1, ref1.get());
        assertTrue(ref2.get());
    }

    @Test
    void successActionsAreNotExecutedWhenPromiseIsResolvedToFailure() throws InterruptedException {
        var latch = new CountDownLatch(2);
        var ref1 = new AtomicReference<Integer>();
        var ref2 = new AtomicBoolean(false);
        var ref3 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        // The event handlers of one promise run one after another, in attach order, on another thread (#1605): the last one proves the
        // forbidden ones before it had their turn. The with* chain runs apart from them and has its own count.
        promise.onSuccess(ref1::set)
               .onSuccessRun(() -> ref2.set(true))
               .onResultRun(latch::countDown)
               .withSuccess(_ -> ref3.set(true))
               .withFailure(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());
        assertFalse(ref3.get());

        promise.failAsync(() -> Causes.cause("Some cause"));

        latch.await();

        assertNull(ref1.get());
        assertFalse(ref2.get());
        assertFalse(ref3.get());
    }

    @Test
    void failureActionsAreExecutedWhenPromiseIsResolvedToFailure() throws InterruptedException {
        var latch = new CountDownLatch(3);
        var ref1 = new AtomicReference<Cause>();
        var ref2 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        promise
                .onFailure(newValue -> {
                    ref1.set(newValue);
                    latch.countDown();
                })
                .onFailureRun(() -> {
                    ref2.set(true);
                    latch.countDown();
                })
                .withFailure(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());

        promise.resolve(Result.failure(Causes.cause("Test cause")));

        latch.await();

        assertEquals(Causes.cause("Test cause"), ref1.get());
        assertTrue(ref2.get());
    }

    @Test
    void failureActionsAreNotExecutedWhenPromiseIsResolvedToSuccess() throws InterruptedException {
        var latch = new CountDownLatch(2);
        var ref1 = new AtomicReference<Cause>();
        var ref2 = new AtomicBoolean(false);
        var ref3 = new AtomicBoolean(false);
        var promise = Promise.<Integer>promise();

        // The event handlers of one promise run one after another, in attach order, on another thread (#1605): the last one proves the
        // forbidden ones before it had their turn. The with* chain runs apart from them and has its own count.
        promise.onFailure(ref1::set)
               .onFailureRun(() -> ref2.set(true))
               .onResultRun(latch::countDown)
               .withFailure(_ -> ref3.set(true))
               .withSuccess(_ -> latch.countDown());

        assertNull(ref1.get());
        assertFalse(ref2.get());
        assertFalse(ref3.get());

        promise.succeedAsync(() -> 1);

        latch.await();

        assertNull(ref1.get());
        assertFalse(ref2.get());
        assertFalse(ref3.get());
    }

    @Test
    void alternativeCanBeChosenIfPromiseIsResolvedToFailure() {
        var promise = Promise.<Integer>promise();

        promise.failAsync(() -> Causes.cause("Test cause"))
               .orElse(Promise.success(1))
               .await()
               .onSuccess(v -> assertEquals(1, v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    void alternativeCanBeChosenIfPromiseIsResolvedToFailure2() {
        var promise = Promise.<Integer>promise();

        promise.failAsync(() -> Causes.cause("Test cause"))
               .orElse(() -> Promise.ok(1))
               .await()
               .onSuccess(v -> assertEquals(1, v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    void promiseCanBeMappedToUnit() {
        var promise = Promise.<Integer>promise();

        promise.succeedAsync(() -> 1)
               .mapToUnit()
               .await()
               .onSuccess(v -> assertEquals(Unit.unit(), v))
               .onFailureRun(Assertions::fail);
    }

    @Test
    @Tag("Slow")
    void asyncActionIsExecutedAfterTimeout() {
        var ref1 = new AtomicLong(System.nanoTime());
        var ref2 = new AtomicLong();
        var ref3 = new AtomicLong();

        var promise = Promise.<Integer>promise()
                             .async(timeSpan(10).millis(), p -> {
                                 ref2.set(System.nanoTime());
                                 p.resolve(Result.success(1))
                                  .onResultRun(() -> ref3.set(System.nanoTime()));
                             });

        promise.await();

        //For informational purposes
        System.out.printf("From start of promise creation to start of async execution: %.2fms\n",
                          (ref2.get() - ref1.get()) / 1e6);
        System.out.printf("From start of async execution to start of execution of attached action: %.2fms\n",
                          (ref3.get() - ref2.get()) / 1e6);
        System.out.printf("Total execution time: %2fms\n", (ref3.get() - ref1.get()) / 1e6);

        // Expect that timeout should be between requested and twice as requested
        assertTrue((ref2.get() - ref1.get()) >= timeSpan(10).millis().nanos());
        assertTrue((ref2.get() - ref1.get()) < timeSpan(20).millis().nanos());
    }

    @Test
    void multipleActionsAreExecutedAfterResolution() {
        var promise = Promise.<Integer>promise();

        var integerPromise = Promise.promise();
        var stringPromise = Promise.<String>promise();
        var longPromise = Promise.<Long>promise();
        var counterPromise = Promise.<Integer>promise();
        var replacementPromise = Promise.<Long>promise();

        promise
                .onSuccess(integerPromise::succeed)
                .map(Objects::toString)
                .onSuccess(stringPromise::succeed)
                .map(Long::parseLong)
                .onSuccess(longPromise::succeed)
                .onSuccessRun(() -> {
                    try {
                        Thread.sleep(50);
                        counterPromise.succeed(1);
                    } catch (InterruptedException e) {
                        //ignore
                    }
                })
                .map(() -> 123L)
                .onSuccess(replacementPromise::succeed);

        assertFalse(promise.isResolved());
        assertFalse(integerPromise.isResolved());
        assertFalse(stringPromise.isResolved());
        assertFalse(longPromise.isResolved());
        assertFalse(counterPromise.isResolved());

        promise.resolve(Result.success(1));

        Promise.all(integerPromise, stringPromise, longPromise, counterPromise, replacementPromise)
               .id()
               .await()
               .onFailureRun(Assertions::fail);

        integerPromise.await().onSuccess(v -> assertEquals(1, v)).onFailureRun(Assertions::fail);
        stringPromise.await().onSuccess(v -> assertEquals("1", v)).onFailureRun(Assertions::fail);
        longPromise.await().onSuccess(v -> assertEquals(1L, v)).onFailureRun(Assertions::fail);
        counterPromise.await().onSuccess(v -> assertEquals(1, v)).onFailureRun(Assertions::fail);
        replacementPromise.await().onSuccess(v -> assertEquals(123L, v)).onFailureRun(Assertions::fail);

        Promise.all(integerPromise, stringPromise, longPromise, counterPromise, replacementPromise)
               .map((_, _, _, _, _) -> unit())
               .flatMap(() -> Promise.failure(Causes.cause("Test cause")))
               .trace()
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(System.out::println)
               .onFailure(cause -> assertInstanceOf(Causes.CompositeCause.class, cause));
    }

    @Test
    void all1ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();

        var allPromise = Promise.all(promise1).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all2ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();

        var allPromise = Promise.all(promise1, promise2).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all3ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();

        var allPromise = Promise.all(promise1, promise2, promise3).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all4ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all5ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();
        var promise5 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4, promise5).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);
        promise5.succeed(5);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4, 5), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all6ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();
        var promise5 = Promise.<Integer>promise();
        var promise6 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4, promise5, promise6).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);
        promise5.succeed(5);
        promise6.succeed(6);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4, 5, 6), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all7ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();
        var promise5 = Promise.<Integer>promise();
        var promise6 = Promise.<Integer>promise();
        var promise7 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4, promise5, promise6, promise7).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);
        promise5.succeed(5);
        promise6.succeed(6);
        promise7.succeed(7);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4, 5, 6, 7), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all8ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();
        var promise5 = Promise.<Integer>promise();
        var promise6 = Promise.<Integer>promise();
        var promise7 = Promise.<Integer>promise();
        var promise8 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4, promise5,
                promise6, promise7, promise8).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);
        promise5.succeed(5);
        promise6.succeed(6);
        promise7.succeed(7);
        promise8.succeed(8);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4, 5, 6, 7, 8), tuple))
                  .onFailureRun(Assertions::fail);
    }

    @Test
    void all9ResolvedToSuccessIfAllParametersResolvedToSuccess() {
        var promise1 = Promise.<Integer>promise();
        var promise2 = Promise.<Integer>promise();
        var promise3 = Promise.<Integer>promise();
        var promise4 = Promise.<Integer>promise();
        var promise5 = Promise.<Integer>promise();
        var promise6 = Promise.<Integer>promise();
        var promise7 = Promise.<Integer>promise();
        var promise8 = Promise.<Integer>promise();
        var promise9 = Promise.<Integer>promise();

        var allPromise = Promise.all(
                promise1, promise2, promise3, promise4, promise5,
                promise6, promise7, promise8, promise9).id();

        assertFalse(allPromise.isResolved());

        promise1.succeed(1);
        promise2.succeed(2);
        promise3.succeed(3);
        promise4.succeed(4);
        promise5.succeed(5);
        promise6.succeed(6);
        promise7.succeed(7);
        promise8.succeed(8);
        promise9.succeed(9);

        allPromise.await()
                  .onSuccess(tuple -> assertEquals(Tuple.tuple(1, 2, 3, 4, 5, 6, 7, 8, 9), tuple))
                  .onFailureRun(Assertions::fail);
    }

    /// #1605: the value is set and the latch released by ONE action. Two independent actions (`onSuccess` +
    /// `onSuccessRun`) have no mutual order, so the latch could open before the value was set.
    @Test
    void promiseCanBeConfiguredAsynchronously() throws InterruptedException {
        var ref = new AtomicInteger(0);
        var latch = new CountDownLatch(1);

        var promise = Promise.<Integer>promise(p -> p.onSuccess(value -> {
            ref.set(value);
            latch.countDown();
        }));

        promise.succeed(1);
        latch.await();

        assertEquals(1, ref.get());
    }

    @Test
    void promiseCanBeFilteredWithCauseAndPredicate() {
        var testCause = Causes.cause("Test filter failure");

        // Test success case - predicate returns true
        Promise.success(42)
               .filter(testCause, value -> value > 30)
               .await()
               .onSuccess(v -> assertEquals(42, v))
               .onFailureRun(Assertions::fail);

        // Test failure case - predicate returns false
        Promise.success(20)
               .filter(testCause, value -> value > 30)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(testCause, cause));
    }

    @Test
    void promiseCanBeFilteredWithCauseAndAsyncPredicate() {
        var testCause = Causes.cause("Test async filter failure");

        // Test success case - async predicate returns true
        Promise.success(42)
               .filter(testCause, Promise.success(true))
               .await()
               .onSuccess(v -> assertEquals(42, v))
               .onFailureRun(Assertions::fail);

        // Test failure case - async predicate returns false
        Promise.success(42)
               .filter(testCause, Promise.success(false))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(testCause, cause));

        // Test failure case - async predicate fails
        Promise.success(42)
               .filter(testCause, Promise.failure(Causes.cause("Predicate error")))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals("Predicate error", cause.message()));
    }

    @Test
    void promiseCanBeFilteredWithCauseMapperAndPredicate() {
        // Test success case - predicate returns true
        Promise.success(42)
               .filter(value -> Causes.cause("Value " + value + " is too small"), value -> value > 30)
               .await()
               .onSuccess(v -> assertEquals(42, v))
               .onFailureRun(Assertions::fail);

        // Test failure case - predicate returns false with custom cause
        Promise.success(20)
               .filter(value -> Causes.cause("Value " + value + " is too small"), value -> value > 30)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals("Value 20 is too small", cause.message()));
    }

    @Test
    void promiseCanBeFilteredWithCauseMapperAndAsyncPredicate() {
        // Test success case - async predicate returns true
        Promise.success(42)
               .filter(value -> Causes.cause("Value " + value + " failed check"), Promise.success(true))
               .await()
               .onSuccess(v -> assertEquals(42, v))
               .onFailureRun(Assertions::fail);

        // Test failure case - async predicate returns false with custom cause
        Promise.success(20)
               .filter(value -> Causes.cause("Value " + value + " failed check"), Promise.success(false))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals("Value 20 failed check", cause.message()));

        // Test failure case - async predicate fails (should return predicate's failure, not mapper's)
        var predicateFailure = Causes.cause("Predicate execution failed");
        Promise.success(42)
               .filter(_ -> Causes.cause("Should not be used"), Promise.failure(predicateFailure))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(predicateFailure, cause));
    }

    @Test
    void filterDoesNotAffectFailedPromises() {
        var originalCause = Causes.cause("Original failure");
        var filterCause = Causes.cause("Filter failure");

        // Test filter with Cause and Predicate on failed promise
        Promise.<Integer>failure(originalCause)
               .filter(filterCause, value -> value > 30)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(originalCause, cause));

        // Test filter with Cause and async Predicate on failed promise
        Promise.<Integer>failure(originalCause)
               .filter(filterCause, Promise.success(true))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(originalCause, cause));

        // Test filter with CauseMapper and Predicate on failed promise
        Promise.<Integer>failure(originalCause)
               .filter(_ -> filterCause, value -> value > 30)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(originalCause, cause));

        // Test filter with CauseMapper and async Predicate on failed promise
        Promise.<Integer>failure(originalCause)
               .filter(_ -> filterCause, Promise.success(true))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(originalCause, cause));
    }

    @Test
    void filterCanBeChained() {
        var cause1 = Causes.cause("First filter failed");
        var cause2 = Causes.cause("Second filter failed");

        // Test successful chain
        Promise.success(50)
               .filter(cause1, value -> value > 30)
               .filter(cause2, value -> value < 60)
               .await()
               .onSuccess(v -> assertEquals(50, v))
               .onFailureRun(Assertions::fail);

        // Test chain that fails on first filter
        Promise.success(20)
               .filter(cause1, value -> value > 30)
               .filter(cause2, value -> value < 60)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(cause1, cause));

        // Test chain that fails on second filter
        Promise.success(70)
               .filter(cause1, value -> value > 30)
               .filter(cause2, value -> value < 60)
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(cause2, cause));
    }

    @Test
    void filterWithAsyncPredicateHandlesConcurrency() throws InterruptedException {
        var latch = new CountDownLatch(1);
        var testCause = Causes.cause("Async filter test");
        var predicatePromise = Promise.<Boolean>promise();

        // Start filtering with unresolved predicate
        var resultPromise = Promise.success(42)
                                   .filter(testCause, predicatePromise)
                                   .onResult(_ -> latch.countDown());

        // Promise should not be resolved yet
        assertFalse(resultPromise.isResolved());

        // Resolve predicate to true
        predicatePromise.succeed(true);

        // Wait for resolution and verify
        assertTrue(latch.await(1, TimeUnit.SECONDS));
        resultPromise.await()
                     .onSuccess(v -> assertEquals(42, v))
                     .onFailureRun(Assertions::fail);
    }

    void assertIsFault(Cause cause) {
        switch (cause) {
            case CoreError.Fault _ -> {
            }
            case Causes.CompositeCause compositeCause -> {
                if (compositeCause.isEmpty()) {
                    fail("Composite cause is empty");
                }
                compositeCause.stream().forEach(this::assertIsFault);
            }
            default -> fail("Unexpected cause");
        }
    }

    void assertIsTimeout(Cause cause) {
        //noinspection SwitchStatementWithTooFewBranches
        switch (cause) {
            case CoreError.Timeout _ -> {
            }
            default -> fail("Unexpected cause");
        }
    }

    @Test
    void flatMap2AllowsConvenientParameterMixing() {
        // Test successful flatMap2
        Promise.success(10)
               .flatMap2((value, multiplier) -> Promise.success(value * multiplier), 3)
               .await()
               .onSuccess(result -> assertEquals(30, result))
               .onFailureRun(() -> fail("Should succeed"));

        // Test flatMap2 with failure in original promise
        Promise.<Integer>failure(Causes.cause("Original failure"))
               .flatMap2((value, multiplier) -> Promise.success(value * multiplier), 3)
               .await()
               .onSuccessRun(() -> fail("Should fail"))
               .onFailure(cause -> assertEquals("Original failure", cause.message()));

        // Test flatMap2 with failure in mapper
        Promise.success(10)
               .flatMap2((value, multiplier) -> Promise.failure(Causes.cause("Mapper failure")), 3)
               .await()
               .onSuccessRun(() -> fail("Should fail"))
               .onFailure(cause -> assertEquals("Mapper failure", cause.message()));
    }

    @Test
    void liftAndLiftFnMethodsWrapThrowingFunctions() {
        // Test lift with custom exception mapper
        Promise.lift(Causes::fromThrowable, () -> {
                   throw new IllegalStateException("Test exception");
               })
               .await()
               .onFailure(cause -> assertTrue(cause.message().contains("IllegalStateException")))
               .onSuccessRun(() -> fail("Should fail"));

        // Test lift with success case
        Promise.lift(() -> "success")
               .await()
               .onSuccess(result -> assertEquals("success", result))
               .onFailureRun(() -> fail("Should succeed"));

        // Test liftFn1 with custom exception mapper
        var fn1 = Promise.liftFn1(Causes::fromThrowable, (String input) -> {
            if (input == null) throw new NullPointerException("Null input");
            return input.toUpperCase(Locale.ROOT);
        });

        fn1.apply("hello")
           .await()
           .onSuccess(result -> assertEquals("HELLO", result))
           .onFailureRun(() -> fail("Should succeed"));

        fn1.apply(null)
           .await()
           .onFailure(cause -> assertTrue(cause.message().contains("NullPointerException")))
           .onSuccessRun(() -> fail("Should fail"));

        // Test liftFn1 with default exception mapper
        var fn1Default = Promise.liftFn1((Integer input) -> input * 2);
        fn1Default.apply(5)
                  .await()
                  .onSuccess(result -> assertEquals(10, result))
                  .onFailureRun(() -> fail("Should succeed"));

        // Test liftFn2 
        var fn2 = Promise.liftFn2(Causes::fromThrowable, (Integer a, Integer b) -> a + b);
        fn2.apply(3, 4)
           .await()
           .onSuccess(result -> assertEquals(7, result))
           .onFailureRun(() -> fail("Should succeed"));

        // Test liftFn3
        var fn3 = Promise.liftFn3(Causes::fromThrowable, (Integer a, Integer b, Integer c) -> a + b + c);
        fn3.apply(1, 2, 3)
           .await()
           .onSuccess(result -> assertEquals(6, result))
           .onFailureRun(() -> fail("Should succeed"));

        // Test default exception mapper variants
        var fn2Default = Promise.liftFn2((Integer a, Integer b) -> a * b);
        fn2Default.apply(4, 5)
                  .await()
                  .onSuccess(result -> assertEquals(20, result))
                  .onFailureRun(() -> fail("Should succeed"));

        var fn3Default = Promise.liftFn3((Integer a, Integer b, Integer c) -> a + b * c);
        fn3Default.apply(2, 3, 4)
                  .await()
                  .onSuccess(result -> assertEquals(14, result))
                  .onFailureRun(() -> fail("Should succeed"));
    }

    @Test
    void liftDirectInvocationMethodsWrapThrowingFunctions() {
        // Test lift1 with custom exception mapper
        Promise.lift1(Causes::fromThrowable, (String input) -> {
                    if (input == null) throw new NullPointerException("Null input");
                    return input.length();
                }, "hello")
               .await()
               .onSuccess(result -> assertEquals(5, result))
               .onFailureRun(() -> fail("Should succeed"));

        Promise.lift1(Causes::fromThrowable, (String input) -> {
                    if (input == null) throw new NullPointerException("Null input");
                    return input.length();
                }, null)
               .await()
               .onFailure(cause -> assertTrue(cause.message().contains("NullPointerException")))
               .onSuccessRun(() -> fail("Should fail"));

        // Test lift1 with default exception mapper
        Promise.lift1((Integer input) -> input * input, 7)
               .await()
               .onSuccess(result -> assertEquals(49, result))
               .onFailureRun(() -> fail("Should succeed"));

        // Test lift2 with custom and default exception mappers
        Promise.lift2(Causes::fromThrowable, (Integer a, Integer b) -> a / b, 10, 2)
               .await()
               .onSuccess(result -> assertEquals(5, result))
               .onFailureRun(() -> fail("Should succeed"));

        Promise.lift2((String a, String b) -> a + ":" + b, "hello", "world")
               .await()
               .onSuccess(result -> assertEquals("hello:world", result))
               .onFailureRun(() -> fail("Should succeed"));

        // Test lift3 with custom and default exception mappers
        Promise.lift3(Causes::fromThrowable, (Integer a, Integer b, Integer c) -> a * b * c, 2, 3, 4)
               .await()
               .onSuccess(result -> assertEquals(24, result))
               .onFailureRun(() -> fail("Should succeed"));

        Promise.lift3((String a, String b, String c) -> a + b + c, "A", "B", "C")
               .await()
               .onSuccess(result -> assertEquals("ABC", result))
               .onFailureRun(() -> fail("Should succeed"));

        // Test exception handling in lift2 
        Promise.lift2((Integer a, Integer b) -> a / b, 10, 0)
               .await()
               .onFailure(cause -> assertTrue(cause.message().contains("ArithmeticException")))
               .onSuccessRun(() -> fail("Should fail"));
    }

    void assertIsCancelled(Cause cause) {
        //noinspection SwitchStatementWithTooFewBranches
        switch (cause) {
            case CoreError.Cancelled _ -> {
            }
            default -> fail("Unexpected cause");
        }
    }

    // ==================== Promise instance all() tests ====================

    @Test
    void instanceAllWithSingleFunctionReturnsSuccessWhenPromiseSucceeds() {
        var result = Promise.success("source")
                .all(v -> Promise.success(v.length()))
                .map(len -> len)
                .await();

        assertTrue(result.isSuccess());
        result.onSuccess(v -> assertEquals(6, v));
    }

    @Test
    void instanceAllWithSingleFunctionReturnsFailureWhenSourceFails() {
        var result = Promise.<String>failure(Causes.cause("source error"))
                .all(v -> Promise.success(v.length()))
                .map(len -> len)
                .await();

        assertTrue(result.isFailure());
    }

    @Test
    void instanceAllWithTwoFunctionsReturnsSuccessWhenAllSucceed() {
        var result = Promise.success("hello")
                .all(
                        v -> Promise.success(v.toUpperCase(Locale.ROOT)),
                        v -> Promise.success(v.length())
                )
                .map((upper, len) -> upper + "-" + len)
                .await();

        assertTrue(result.isSuccess());
        result.onSuccess(v -> assertEquals("HELLO-5", v));
    }

    @Test
    void instanceAllWithTwoFunctionsReturnsFailureWhenFirstFunctionFails() {
        var result = Promise.success("hello")
                .all(
                        v -> Promise.<String>failure(Causes.cause("fn1 error")),
                        v -> Promise.success(v.length())
                )
                .map((upper, len) -> upper + "-" + len)
                .await();

        assertTrue(result.isFailure());
    }

    @Test
    void instanceAllWithThreeFunctionsReturnsSuccessWhenAllSucceed() {
        var result = Promise.success(10)
                .all(
                        v -> Promise.success(v * 2),
                        v -> Promise.success(v + 5),
                        v -> Promise.success(v.toString())
                )
                .map((doubled, plusFive, str) -> doubled + "-" + plusFive + "-" + str)
                .await();

        assertTrue(result.isSuccess());
        result.onSuccess(v -> assertEquals("20-15-10", v));
    }

    @Test
    void instanceAllPreservesSourceValueForAllFunctions() {
        // Each function receives the same source value
        var result = Promise.success(100)
                .all(
                        v -> Promise.success(v + 1),   // 101
                        v -> Promise.success(v + 2),   // 102
                        v -> Promise.success(v + 3)    // 103
                )
                .map((v1, v2, v3) -> v1 + v2 + v3)
                .await();

        assertTrue(result.isSuccess());
        result.onSuccess(v -> assertEquals(306, v)); // 101 + 102 + 103 = 306
    }

    @Test
    void instanceAllWithNineFunctionsReturnsCorrectTuple() {
        var result = Promise.success(1)
                .all(
                        v -> Promise.success(v + 1),
                        v -> Promise.success(v + 2),
                        v -> Promise.success(v + 3),
                        v -> Promise.success(v + 4),
                        v -> Promise.success(v + 5),
                        v -> Promise.success(v + 6),
                        v -> Promise.success(v + 7),
                        v -> Promise.success(v + 8),
                        v -> Promise.success(v + 9)
                )
                .map((v1, v2, v3, v4, v5, v6, v7, v8, v9) -> v1 + v2 + v3 + v4 + v5 + v6 + v7 + v8 + v9)
                .await();

        assertTrue(result.isSuccess());
        // v1=2, v2=3, v3=4, v4=5, v5=6, v6=7, v7=8, v8=9, v9=10
        // Sum = 2+3+4+5+6+7+8+9+10 = 54
        result.onSuccess(v -> assertEquals(54, v));
    }

    @Test
    void instanceAllWithFailureInMiddleFunctionStopsChain() {
        var result = Promise.success("test")
                .all(
                        v -> Promise.success(1),
                        v -> Promise.success(2),
                        v -> Promise.<Integer>failure(Causes.cause("middle error")),
                        v -> Promise.success(4),
                        v -> Promise.success(5)
                )
                .map((v1, v2, v3, v4, v5) -> v1 + v2 + v3 + v4 + v5)
                .await();

        assertTrue(result.isFailure());
    }

    //------------------------------------------------------------------------------------------------------------------
    // mapWith / flatMapWith / ensureWith combinators
    //------------------------------------------------------------------------------------------------------------------
    record ValidRequest(String userId) {}

    record UserProfile<T>(T request, String profile) {}

    record UserArticles<T>(T request, List<String> articles) {}

    private Promise<String> fetchProfileAsync(String userId) {
        return Promise.<String>promise().succeedAsync(() -> "profile-of-" + userId);
    }

    private Promise<Boolean> checkEntitlementAsync(String userId) {
        return Promise.<Boolean>promise().succeedAsync(() -> Boolean.TRUE);
    }

    private Promise<List<String>> fetchArticlesAsync(String profile) {
        return Promise.<List<String>>promise()
                      .succeedAsync(() -> List.of("a-" + profile, "b-" + profile));
    }

    @Test
    void mapWithCombinesOriginalValueWithAsyncOperationResult() {
        Promise.success("user")
               .mapWith(v -> Promise.<Integer>promise().succeedAsync(v::length), (v, len) -> v + ":" + len)
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(value -> assertEquals("user:4", value));
    }

    @Test
    void mapWithShortCircuitsWhenAsyncOperationFailsAndFactoryNotInvoked() {
        var factoryCalled = new AtomicBoolean(false);

        Promise.<String>success("user")
               .mapWith(_ -> Promise.<Integer>promise().failAsync(() -> FAULT_CAUSE),
                        (v, len) -> {
                            factoryCalled.set(true);
                            return v + ":" + len;
                        })
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));

        assertFalse(factoryCalled.get(), "Factory must not be invoked when operation fails");
    }

    @Test
    void mapWithFieldFormProjectsForOperationButPassesOriginalToFactory() {
        Promise.success(new ValidRequest("u1"))
               .mapWith(ValidRequest::userId, this::fetchProfileAsync, UserProfile::new)
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(profile -> {
                   assertEquals(new ValidRequest("u1"), profile.request());
                   assertEquals("profile-of-u1", profile.profile());
               });
    }

    @Test
    void flatMapWithPropagatesFactorySuccess() {
        Promise.success("user")
               .flatMapWith(v -> Promise.<Integer>promise().succeedAsync(v::length),
                            (v, len) -> Promise.success(v + ":" + len))
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(value -> assertEquals("user:4", value));
    }

    @Test
    void flatMapWithPropagatesFactoryFailure() {
        Promise.success("user")
               .flatMapWith(v -> Promise.<Integer>promise().succeedAsync(v::length),
                            (_, _) -> Promise.<String>failure(FAULT_CAUSE))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));
    }

    @Test
    void flatMapWithShortCircuitsBeforeFactoryWhenOperationFails() {
        var factoryCalled = new AtomicBoolean(false);

        Promise.<String>success("user")
               .flatMapWith(_ -> Promise.<Integer>promise().failAsync(() -> FAULT_CAUSE),
                            (v, len) -> {
                                factoryCalled.set(true);
                                return Promise.success(v + ":" + len);
                            })
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));

        assertFalse(factoryCalled.get(), "Factory must not be invoked when operation fails");
    }

    @Test
    void flatMapWithFieldFormProjectsForOperationButPassesOriginalToFactory() {
        Promise.success(new ValidRequest("u1"))
               .flatMapWith(ValidRequest::userId, this::fetchProfileAsync, (request, profile) -> Promise.success(new UserProfile<>(request, profile)))
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(profile -> {
                   assertEquals(new ValidRequest("u1"), profile.request());
                   assertEquals("profile-of-u1", profile.profile());
               });
    }

    @Test
    void flatMapWithFieldFormPropagatesFactoryFailure() {
        Promise.success(new ValidRequest("u1"))
               .flatMapWith(ValidRequest::userId,
                            this::fetchProfileAsync,
                            (_, _) -> Promise.<UserProfile<ValidRequest>>failure(FAULT_CAUSE))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));
    }

    @Test
    void ensureWithContinuesWithOriginalValueDiscardingAsyncOperationResult() {
        var original = new ValidRequest("u1");

        Promise.success(original)
               .ensureWith(_ -> Promise.<String>promise().succeedAsync(() -> "a different type"))
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(value -> assertSame(original, value));
    }

    @Test
    void ensureWithPropagatesAsyncOperationFailure() {
        Promise.success(new ValidRequest("u1"))
               .ensureWith(_ -> Promise.<Boolean>promise().failAsync(() -> FAULT_CAUSE))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));
    }

    @Test
    void ensureWithFieldFormContinuesWithOriginalValueDiscardingAsyncOperationResult() {
        var original = new ValidRequest("u1");

        Promise.success(original)
               .ensureWith(ValidRequest::userId, _ -> Promise.<Long>promise().succeedAsync(() -> 123L))
               .await()
               .onFailureRun(Assertions::fail)
               .onSuccess(value -> assertSame(original, value));
    }

    @Test
    void ensureWithFieldFormPropagatesAsyncOperationFailure() {
        Promise.success(new ValidRequest("u1"))
               .ensureWith(ValidRequest::userId, _ -> Promise.<Boolean>promise().failAsync(() -> FAULT_CAUSE))
               .await()
               .onSuccessRun(Assertions::fail)
               .onFailure(cause -> assertEquals(FAULT_CAUSE, cause));
    }

    @Test
    void mapWithDoesNotInvokeOperationWhenSourceIsFailed() {
        var operationCalled = new AtomicBoolean(false);

        var result = Promise.<String>failure(FAULT_CAUSE)
                            .mapWith(v -> {
                                         operationCalled.set(true);
                                         return Promise.<Integer>promise().succeedAsync(v::length);
                                     },
                                     (v, len) -> v + ":" + len)
                            .await();

        assertTrue(result.isFailure());
        assertFalse(operationCalled.get(), "Operation must not be invoked when source is failed");
    }

    @Test
    void combinatorsAccreteContextWithMethodReferencesAndImplicitLambdas() {
        var result = Promise.success(new ValidRequest("u1"))
                            .mapWith(ValidRequest::userId, this::fetchProfileAsync, UserProfile::new)
                            .ensureWith(p -> checkEntitlementAsync(p.request().userId()))
                            .mapWith(UserProfile::profile, this::fetchArticlesAsync, UserArticles::new)
                            .await();

        result.onFailureRun(Assertions::fail)
              .onSuccess(articles -> {
                  assertEquals(new ValidRequest("u1"), articles.request().request());
                  assertEquals("profile-of-u1", articles.request().profile());
                  assertEquals(List.of("a-profile-of-u1", "b-profile-of-u1"), articles.articles());
              });
    }
}