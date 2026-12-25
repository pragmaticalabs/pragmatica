/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.lang.Functions.*;
import org.pragmatica.lang.Tuple.*;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.HeldAwait;
import org.pragmatica.lang.utils.TaskCount;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.ActionableThreshold.threshold;
import static org.pragmatica.lang.ResultCollector.resultCollector;


/// This is a simple implementation of Promise monad. Promise is one of the three `Core Monads` (along with [Option] and [Result])
/// which are used to represent special variable states. Promise is a representation of the `eventually available value`.
///
/// This implementation serves three purposes:
///
///   - - Asynchronous version of [Result] monad - `Promise` can be resolved to successful and failed states
///   - - A basic building block of asynchronous processing.
///   - - Resolution event "broker", which implements "exactly once" delivery semantics.
///
/// The last two purposes are closely related - they both react on resolution event.
/// But the semantics and requirements to the event handling behavior are quite different.
///
/// Promise-based asynchronous processing mental model built around representing processing
/// as the sequence of transformations which are applied to the same value. Each transformation is applied to input values exactly once, executed
/// with exactly one thread, in the order in which transformations are applied in the code. This mental model is straightforward to write and reason about
/// and has very low "asynchronous" mental overhead. Since each promise in the chain "depends" on the previous one, actions (transformations)
/// attached to the promise are called "dependent actions".
///
/// Resolution event broker has no such limitations. It starts actions as asynchronous tasks but does not wait for their completion.
/// Such actions are called "independent actions". They are harder to reason about because their execution may take an arbitrary
/// amount of time.
///
/// ## Combinator map
///
/// | Purpose | Combinators |
/// |---------|-------------|
/// | Construct | `success(value)`, `cause.promise()` (preferred over failure factories), `resolved(result)`, `promise(consumer)` (manual resolution), `lift(errorMapper, supplier)` (exception boundary) |
/// | Transform (dependent) | `map(fn)`, `flatMap(fn)` (+ `Supplier` forms), `mapToUnit()` |
/// | Context-preserving stages | `mapWith(op, factory)` / `flatMapWith(op, factory)` / `ensureWith(op)` + field-scoped getter forms — `ensureWith` AWAITS the operation and gates the chain on its success, unlike `onSuccess`. See `core/docs/knowledge-gathering-pipelines.md` |
/// | Aggregate | static `all(p1..pN)` (waits for every input, collects all failures), `allOrCancel(...)` (fail-fast: first failure, cancels the rest), `allOf(list)`, `allOfOrCancel(list)`, `any(...)` (first success; when every input fails, a composite of all their causes); instance `all(fn1..fnN)` / `allOrCancel(...)` → `MapperN` (multi-projection) |
/// | Side effects (independent) | `onSuccess`/`onFailure`/`onResult` families — started on resolution, NOT awaited, cannot gate the chain |
/// | Time | `timeout(timeSpan)` and the async scheduling entry points |
/// | Terminal | `await()` — blocking; allowed in tests, requires `@TerminalOperation` elsewhere |
///
/// Tuple-valued promises additionally provide arity overloads of `map`/`flatMap` (`Fn2`..`Fn15`).
///
/// Rule of thumb: `Promise<Result<T>>` is forbidden — `Promise` IS the asynchronous [Result];
/// a `Result`-returning operation lifts into a chain via `result.async()`.
///
/// **Total-mapper contract.** Functions passed to transformation methods (`map`, `flatMap`,
/// `fold`, `filter`, `replaceResult` and their arity/`With` variants) must be total: they must
/// return normally for every input. Partial operations (`getFirst()`, `orElseThrow()`,
/// `Optional.get()`, …) must be lifted to a typed `Cause` before entering a chain. Enforced
/// statically by the jbct-lint mapper-safety rules.
///
/// **What happens when a continuation breaks that contract (#1311).** A `Throwable` escaping any
/// continuation — a mapper, a `fold`, an `onResult`/`onSuccess`/`onFailure` handler, or the consumer
/// given to `async`/`Promise.promise(consumer)` — is not lost: the dependent promise (for `async`,
/// the promise the consumer was given) fails with a [CoreError.Exception] whose message names the
/// continuation and the first non-JDK, non-`org.pragmatica.lang` frame of the escape and whose
/// `cause()` is the Throwable; the escape is logged at ERROR by the `org.pragmatica.lang.Promise`
/// logger with its stack trace; and a [VirtualMachineError] is rethrown after both, so an exhausted
/// stack or heap is never hidden behind a failed `Result`. The behaviour is the same whether the
/// source resolved before or after the continuation was attached. Every other completion claimed in
/// the same resolution batch — sibling dependents, handlers queued behind the thrower, threads parked
/// in `await()` — still runs before the error is rethrown. Where the rethrow goes depends on the
/// thread: the caller of `succeed()`/`map()`, the virtual thread's uncaught-exception handler for
/// event handlers and `async` consumers, or — absorbed — the `ScheduledFuture` of the timeout
/// scheduler for a promise resolved by `.timeout()`/`async(delay, …)`.
/// `Promise.lift*` map ordinary exceptions through their mapper as before; a `VirtualMachineError` is
/// rethrown by [Result#lift] and takes the same route as any other escape. This is containment of a
/// bug, not an error channel: a mapper that relies on it is still wrong.
/* Implementation notes: this version of the implementation is heavily inspired by the implementation of
the CompletableFuture. There are several differences, though:
- Method naming consistent with widely used Optional and Streams.
- More orthogonal API. No duplicates with "Async" suffix, for example. Instead, provided "async" method, which accepts promise consumer lambda.
- No methods that do a complex combination of futures. Instead, provided type-safe "all" and "any" predicates for up to 9 promises.
This makes synchronization points in code more explicit, easier to write and reason about.
- No exceptions, no nulls. This makes implementation exceptionally simple compared to the CompletableFuture.
- Interface-heavy implementation, with only a minimal number of methods to implement.
  Only two base methods are used to implement all dependent and independent action methods. All remaining transformations
  and event handling methods are implemented in terms of these two methods.
 */
@SuppressWarnings("unused")
public sealed interface Promise<T> permits PromiseImpl {
    /// **[Pure Transform]**
    /// Underlying method for all dependent actions. It applies provided action to the result of the promise and returns new promise.
    ///
    /// @param action Function to be applied to the result of the promise.
    ///
    /// @return New promise instance.
    <U> Promise<U> fold(Fn1<Promise<U>, Result<T>> action);

    /// **[Side Effect]**
    /// Underlying method for all independent actions. It asynchronously runs consumer with the promise result once it is available.
    ///
    /// @param action Consumer to be executed with the result of the promise.
    ///
    /// @return Current promise instance.
    Promise<T> onResult(Consumer<Result<T>> action);

    /// **[Pure Transform]**
    /// Transform the success value of the promise once the promise is resolved.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param transformation Function to be applied to the success value of the promise.
    ///
    /// @return New promise instance.
    default <U> Promise<U> map(Fn1<U, ? super T> transformation) {
        return replaceResult(result -> result.map(transformation));
    }

    /// **[Pure Transform]**
    /// Replace the value of the promise with the provided value once the promise is resolved into a success result.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param supplier New value supplier.
    ///
    /// @return New promise instance.
    default <U> Promise<U> map(Supplier<U> supplier) {
        return map(_ -> supplier.get());
    }

    /// **[Pure Transform]**
    /// Transform the success value of the promise once the promise is resolved. The transformation function returns a new promise.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param transformation Function to be applied to the success value of the promise.
    ///
    /// @return New promise instance.
    default <U> Promise<U> flatMap(Fn1<Promise<U>, ? super T> transformation) {
        return fold(result -> result.fold(Promise::<U> failure, transformation));
    }

    /// **[Pure Transform]**
    /// Version of the [#flatMap(Fn1)] which allows convenient "mixing in" additional parameter without the need to revert
    /// to traditional lambda.
    default <U, I> Promise<U> flatMap2(Fn2<Promise<U>, ? super T, ? super I> mapper, I parameter2) {
        return flatMap(value -> mapper.apply(value, parameter2));
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to the value, then combine the ORIGINAL value with the operation's result via a pure factory.
    /// Operation failure short-circuits; the factory always receives the full original value.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param operation Effectful operation applied to the value
    /// @param factory   Pure combiner receiving the original value and the operation's result
    /// @param <U>       Type of the combined value
    /// @param <B>       Type of the operation's result
    ///
    /// @return New promise instance.
    default <U, B> Promise<U> mapWith(Fn1<Promise<B>, ? super T> operation, Fn2<U, ? super T, ? super B> factory) {
        return flatMap(t -> operation.apply(t)
                                     .map(b -> factory.apply(t, b)));
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to the value, then combine the ORIGINAL value with the operation's result via a factory.
    /// Operation failure short-circuits; the factory always receives the full original value and itself may fail, in which case its failure propagates.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param operation Effectful operation applied to the value
    /// @param factory   Combiner receiving the original value and the operation's result, itself returning a [Promise]
    /// @param <U>       Type of the combined value
    /// @param <B>       Type of the operation's result
    ///
    /// @return New promise instance.
    default <U, B> Promise<U> flatMapWith(Fn1<Promise<B>, ? super T> operation,
                                          Fn2<Promise<U>, ? super T, ? super B> factory) {
        return flatMap(t -> operation.apply(t)
                                     .flatMap(b -> factory.apply(t, b)));
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to the value; on success CONTINUE WITH THE ORIGINAL VALUE UNCHANGED — the operation's result is discarded; on
    /// failure (failed promise) the failure propagates. The chain waits for the operation (gating side effect, unlike [#onSuccess(Consumer)]).
    /// Use for TRANSIENT gates whose outcome no later step reads (rate-limit check, fire-and-forget audit, notification). The moment a later step
    /// needs the outcome, the operation should return evidence and be accreted via [#mapWith(Fn1, Fn1, Fn2)] instead — a load-bearing check that returns only a
    /// boolean is the parse-don't-validate anti-pattern. See `core/docs/knowledge-gathering-pipelines.md`.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param operation Effectful operation applied to the value
    /// @param <B>       Type of the operation's (discarded) result
    ///
    /// @return New promise instance.
    default <B> Promise<T> ensureWith(Fn1<Promise<B>, ? super T> operation) {
        return flatMap(t -> operation.apply(t)
                                     .map(_ -> t));
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to a projection of the value, then combine the ORIGINAL value with the operation's result via a pure factory.
    /// Operation failure short-circuits; the factory always receives the full original value.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param getter    Projection extracting the input for the operation
    /// @param operation Effectful operation applied to the projection
    /// @param factory   Pure combiner receiving the original value and the operation's result
    /// @param <U>       Type of the combined value
    /// @param <A>       Type of the projection
    /// @param <B>       Type of the operation's result
    ///
    /// @return New promise instance.
    default <U, A, B> Promise<U> mapWith(Fn1<A, ? super T> getter,
                                         Fn1<Promise<B>, ? super A> operation,
                                         Fn2<U, ? super T, ? super B> factory) {
        return mapWith(t -> operation.apply(getter.apply(t)),
                       factory);
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to a projection of the value, then combine the ORIGINAL value with the operation's result via a factory.
    /// Operation failure short-circuits; the factory always receives the full original value and itself may fail, in which case its failure propagates.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param getter    Projection extracting the input for the operation
    /// @param operation Effectful operation applied to the projection
    /// @param factory   Combiner receiving the original value and the operation's result, itself returning a [Promise]
    /// @param <U>       Type of the combined value
    /// @param <A>       Type of the projection
    /// @param <B>       Type of the operation's result
    ///
    /// @return New promise instance.
    default <U, A, B> Promise<U> flatMapWith(Fn1<A, ? super T> getter,
                                             Fn1<Promise<B>, ? super A> operation,
                                             Fn2<Promise<U>, ? super T, ? super B> factory) {
        return flatMapWith(t -> operation.apply(getter.apply(t)),
                           factory);
    }

    /// **[Pure Transform]**
    /// Apply an effectful operation to a projection of the value; on success CONTINUE WITH THE ORIGINAL VALUE UNCHANGED — the operation's result is
    /// discarded; on failure (failed promise) the failure propagates. The chain waits for the operation (gating side effect, unlike [#onSuccess(Consumer)]).
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param getter    Projection extracting the input for the operation
    /// @param operation Effectful operation applied to the projection
    /// @param <A>       Type of the projection
    /// @param <B>       Type of the operation's (discarded) result
    ///
    /// @return New promise instance.
    default <A, B> Promise<T> ensureWith(Fn1<A, ? super T> getter, Fn1<Promise<B>, ? super A> operation) {
        return ensureWith(t -> operation.apply(getter.apply(t)));
    }

    /// **[Pure Transform]**
    /// Replace the success value of the promise once the promise is resolved with the promise obtained from the provided supplier.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param supplier Supplier of the new promise.
    ///
    /// @return New promise instance.
    default <U> Promise<U> flatMap(Supplier<Promise<U>> supplier) {
        return flatMap(_ -> supplier.get());
    }

    /// **[Pure Transform]**
    /// Transform the failure value of the promise once the promise is resolved.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param transformation Function to be applied to the failure value of the promise.
    ///
    /// @return New promise instance.
    default Promise<T> mapError(Fn1<? extends Cause, ? super Cause> transformation) {
        return replaceResult(result -> result.mapError(transformation));
    }

    /// **[Pure Transform]**
    /// Add tracing information to the failure value of the promise once the promise is resolved.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @return New promise instance.
    default Promise<T> trace() {
        var text = Thread.currentThread().getStackTrace() [2].toString();

        return mapError(cause -> Causes.CompositeCause.toComposite(text, cause));
    }

    /// **[Resolution]**
    /// Recover from failure by transforming failure cause into new value.
    ///
    /// @param mapper Function to transform failure cause
    ///
    /// @return current instance (in case of success) or transformed instance (in case of failure)
    default Promise<T> recover(Fn1<T, ? super Cause> mapper) {
        return replaceResult(result -> result.recover(mapper));
    }

    /// **[Pure Transform]**
    /// Transform the result of the promise once the promise is resolved.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param transformation Function to be applied to the result of the promise.
    ///
    /// @return New promise instance.
    default <U> Promise<U> mapResult(Fn1<Result<U>, ? super T> transformation) {
        return replaceResult(result -> result.flatMap(transformation));
    }

    /// **[Pure Transform]**
    /// Replace the result of the promise with the transformed result once the promise is resolved.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @param transformation Function to be applied to the result of the promise.
    ///
    /// @return New promise instance.
    default <U> Promise<U> replaceResult(Fn1<Result<U>, Result<T>> transformation) {
        return fold(result -> Promise.resolved(transformation.apply(result)));
    }

    /// **[Side Effect]**
    /// Run the provided action once the promise is resolved, regardless of success or failure.
    ///
    /// @param action Action to execute when promise resolves
    ///
    /// @return current promise instance
    default Promise<T> onResultRun(Runnable action) {
        return onResult(_ -> action.run());
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved, as a DEPENDENT step: the action is executed in the order in
    /// which transformations are written, BEFORE the returned promise resolves, so every transformation chained
    /// on the returned promise observes the action's effects.
    ///
    /// The converse does not hold (#1188): an effect the action makes visible to another thread (a latch
    /// count-down, a flag) can be observed while the returned promise is still unresolved. To act after this
    /// step completes, chain on the returned promise or await it — never on a signal raised by the action.
    ///
    /// @param consumer Action to be executed once the promise is resolved.
    ///
    /// @return New promise instance, resolved with the same result after the action has run.
    default Promise<T> withResult(Consumer<Result<T>> consumer) {
        return replaceResult(result -> {
            consumer.accept(result);

            return result;
        });
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with success. The action is executed asynchronously.
    ///
    /// @param action Action to be executed once the promise is resolved with success.
    ///
    /// @return Current promise instance.
    default Promise<T> onSuccess(Consumer<T> action) {
        return onResult(result -> result.onSuccess(action));
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with success. The action runs inline on the attaching thread when the
    /// promise is already resolved, otherwise on the promise's event-handler task.
    ///
    /// @param action Action to be executed once the promise is resolved with success.
    ///
    /// @return Current promise instance.
    default Promise<T> onSuccessRun(Runnable action) {
        return onResult(result -> result.onSuccessRun(action));
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with success. The action is executed in the order in which transformations are written in the code.
    ///
    /// @param consumer Action to be executed once the promise is resolved with success.
    ///
    /// @return New promise instance.
    default Promise<T> withSuccess(Consumer<T> consumer) {
        return replaceResult(result -> result.onSuccess(consumer));
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with success. The action is executed asynchronously.
    ///
    /// @param action Action to be executed once the promise is resolved with success.
    ///
    /// @return Current promise instance.
    default Promise<T> onFailure(Consumer<Cause> action) {
        return onResult(result -> result.onFailure(action));
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with failure. The action runs inline on the attaching thread when the
    /// promise is already resolved, otherwise on the promise's event-handler task.
    ///
    /// @param action Action to be executed
    default Promise<T> onFailureRun(Runnable action) {
        return onResult(result -> result.onFailureRun(action));
    }

    /// **[Pure Transform]**
    /// Filter instance against provided predicate. If the predicate returns `true`, then the instance remains unchanged. If the predicate returns
    /// `false`, then a failure instance is created using given [Cause].
    ///
    /// @param cause     failure to use in case if predicate returns `false`
    /// @param predicate predicate to invoke
    ///
    /// @return current instance if predicate returns `true` or failure instance if predicate returns `false`
    default Promise<T> filter(Cause cause, Predicate<T> predicate) {
        return fold(result -> result.filter(cause, predicate)
                                    .async());
    }

    /// **[Pure Transform]**
    /// Asynchronous version of the filtering
    default Promise<T> filter(Cause cause, Promise<Boolean> predicate) {
        return filter(_ -> cause, predicate);
    }

    /// **[Pure Transform]**
    /// Filter instance against provided predicate. If the predicate returns `true`, then the instance remains unchanged. If the predicate returns
    /// `false`, then a failure instance is created using [Cause] created by the provided function.
    ///
    /// @param causeMapper function which transforms the tested value into an instance of [Cause] if predicate returns `false`
    /// @param predicate   predicate to invoke
    ///
    /// @return current instance if predicate returns `true` or failure instance if predicate returns `false`
    default Promise<T> filter(Fn1<? extends Cause, ? super T> causeMapper, Predicate<T> predicate) {
        return fold(result -> result.filter(causeMapper, predicate)
                                    .async());
    }

    /// **[Pure Transform]**
    default Promise<T> filter(Fn1<? extends Cause, ? super T> causeMapper, Promise<Boolean> predicate) {
        return fold(result -> result.fold(Promise::failure,
                                          value -> predicate.flatMap(decision -> decision
                                                                                 ? Promise.this
                                                                                 : causeMapper.apply(value)
                                                                                              .promise())));
    }

    /// **[Side Effect]**
    /// Run an action once the promise is resolved with failure. The action is executed in the order in which transformations are written in the code.
    ///
    /// @param consumer Action to be executed once the promise is resolved with failure.
    ///
    /// @return New promise instance.
    default Promise<T> withFailure(Consumer<Cause> consumer) {
        return replaceResult(result -> result.onFailure(consumer));
    }

    /// **[Resolution]**
    /// Replace current instance with provided promise if current instance is resolved with failure.
    ///
    /// @param promise Promise to replace the current instance with.
    ///
    /// @return New promise instance.
    default Promise<T> orElse(Promise<T> promise) {
        return fold(result -> result.fold(_ -> promise, _ -> this));
    }

    /// **[Resolution]**
    /// Replace the current instance with the promise obtained from provided supplier if current instance is resolved with failure.
    ///
    /// @param supplier Supplier of the promise to replace the current instance with.
    ///
    /// @return New promise instance.
    default Promise<T> orElse(Supplier<Promise<T>> supplier) {
        return fold(result -> result.fold(_ -> supplier.get(), _ -> this));
    }

    /// **[Resolution]**
    /// Check if the promise is resolved.
    ///
    /// @return `true` if the promise is resolved, `false` otherwise.
    boolean isResolved();

    /// **[Resolution]**
    /// Resolve the promise with the provided result.
    ///
    /// @param value Value to resolve the promise with.
    ///
    /// @return Current promise instance.
    Promise<T> resolve(Result<T> value);

    /// **[Resolution]**
    /// Resolve the promise to success with the provided value.
    ///
    /// @param value Value to resolve the promise with.
    ///
    /// @return Current promise instance.
    @SuppressWarnings("UnusedReturnValue")
    default Promise<T> succeed(T value) {
        return resolve(Result.success(value));
    }

    /// **[Resolution]**
    /// Resolve the promise to failure with the provided cause.
    ///
    /// @param cause Cause to resolve the promise with.
    ///
    /// @return Current promise instance.
    default Promise<T> fail(Cause cause) {
        return resolve(Result.failure(cause));
    }

    /// **[Resolution]**
    /// Asynchronously resolve the promise to success with the provided value.
    ///
    /// @param supplier Supplier of the value to resolve the promise with.
    ///
    /// @return Current promise instance.
    default Promise<T> succeedAsync(Supplier<? extends T> supplier) {
        return async(promise -> promise.succeed(supplier.get()));
    }

    /// **[Resolution]**
    /// Asynchronously resolve the promise to failure with the provided cause.
    ///
    /// @param supplier Supplier of the cause to resolve the promise with.
    ///
    /// @return Current promise instance.
    default Promise<T> failAsync(Supplier<? extends Cause> supplier) {
        return async(promise -> promise.fail(supplier.get()));
    }

    /// **[Resolution]**
    /// Set timeout for the promise. If promise will remain unresolved after timeout, it will
    /// be forcefully resolved with the [CoreError.Timeout] failure.
    ///
    /// **WARNING!!!**
    /// Timeouts should be inserted as close to actual operations as possible.
    /// Otherwise, they don't cancel the operation itself, but subsequent transformations.
    /// This may result in incorrect handling of subsequent operations as they will
    /// be executed only when the original operation is completed.
    /// For example:
    ///
    /// Incorrect:
    /// ```java
    ///     return lowLevelCall()
    ///             .map(this::transformationStep1)     // <-- This transformation will wait for lowLevelCall() to resolve
    ///             .flatMap(this::transformationStep3) // <-- This transformation will see timeout error and will be skipped
    ///             .timeout(timeSpan(10).seconds());
    /// ```
    /// If after timeout `lowLevelCall()` succeeds, the `transformationStep1()` will be executed. If it has side effects,
    /// this may result in a subtle, hard to nail down bug. To avoid this, place `timeout()` call as early
    /// as possible in the transformation chain.
    ///
    /// Correct:
    /// ```java
    ///     return lowLevelCall()
    ///             .timeout(timeSpan(10).seconds())    // <-- The promise returned by lowLevelCall() will be cancelled by timeout
    ///             .map(this::transformationStep1)     // <-- This transformation will see Timeout error and will be skipped
    ///             .flatMap(this::transformationStep3);// <-- This transformation will see Timeout error and will be skipped
    /// ```
    ///
    /// The scheduled failure task is cancelled as soon as the promise resolves by any other means (success,
    /// application failure, or the timeout itself firing), so early completion does not leave a dead task
    /// queued in the scheduler for the remainder of the timeout window. #749/#750 follow-up: this method
    /// deliberately does not delegate to the general-purpose [#async(TimeSpan,Consumer)] -- that overload is
    /// also used to arm a delayed action on an ALREADY-resolved promise (e.g. cache-entry TTL eviction), where
    /// cancel-on-resolution would fire immediately and defeat the delay outright.
    ///
    /// **#838 review round 1: behavior change.** This method returns a *derived* promise (via [#withResult])
    /// rather than `this` — needed so the cancellation above observes resolution without itself being the
    /// resolution. The scheduled failure resolves the ORIGINAL promise (`this`); the derived promise returned
    /// here is resolved from that, inline, on the same thread that resolved the original -- including when
    /// that thread is [AsyncExecutor#timeoutScheduler]'s own platform thread on the timeout-fired path. Any
    /// caller relying on `promise.timeout(t) == promise` (identity, not value) will observe a different
    /// object than before; a repo-wide sweep found no call site doing this, but it is a genuine change in
    /// what this method returns, not merely an implementation detail.
    ///
    /// A call site that discards the returned derived promise (e.g. `promise.timeout(t);` used as a bare
    /// statement, as `HttpForwarder` does) still keeps its timeout today, because the scheduled failure
    /// targets `this` -- the ORIGINAL promise -- not the value returned here. Retargeting that failure to
    /// the derived promise in a future change would silently disarm every such call site with no
    /// compile-time signal; grep for `.timeout(` used as a statement before making that change.
    default Promise<T> timeout(TimeSpan timeout) {
        var future = AsyncExecutor.INSTANCE.runAsync(timeout,
                                                     () -> fail(new CoreError.Timeout("Promise timed out after " + timeout.millis()
                                                                                     + "ms")));

        return withResult(_ -> future.cancel(false));
    }

    /// **[Resolution]**
    /// Cancel the promise.
    ///
    /// @return Current promise instance.
    default Promise<T> cancel() {
        return fail(PROMISE_CANCELLED);
    }

    /// **[Unsafe Extraction]**
    /// Await the resolution of the promise. If the calling thread is interrupted before the promise
    /// resolves, the wait ends with a [CoreError.Interrupted] failure, the interrupt flag is left
    /// set, and the promise itself stays unresolved (#914).
    ///
    /// @return Result of the promise resolution.
    Result<T> await();

    /// **[Unsafe Extraction]**
    /// Await the resolution of the promise with the provided timeout. Interruption ends the wait
    /// early with a [CoreError.Interrupted] failure, flag preserved; expiry ends it with
    /// [CoreError.Timeout]. In both cases the promise stays unresolved.
    ///
    /// @param timeout Timeout to wait for the resolution.
    ///
    /// @return Result of the promise resolution.
    Result<T> await(TimeSpan timeout);

    /// **[Factory]**
    /// This method is necessary to make [Result] and [Promise] API consistent. It returns this instance and does NOT
    /// change the thread on which later steps run; use [#continueOn(Executor)] or [#continueOn()] for a thread hop.
    ///
    /// @return current instance
    default Promise<T> async() {
        return this;
    }

    /// **[Side Effect]**
    /// Run the provided consumer asynchronously and pass the current instance as a parameter.
    ///
    /// @param consumer Consumer to execute asynchronously.
    ///
    /// @return Current promise instance.
    default Promise<T> async(Consumer<Promise<T>> consumer) {
        AsyncExecutor.INSTANCE.runAsync(() -> PromiseImpl.runContained(this, consumer));

        return this;
    }

    /// **[Side Effect]**
    /// Executes the given supplier asynchronously and returns a promise that resolves when the supplier's result is obtained.
    ///
    /// @param supplier a supplier function that provides a result of type Result<T> to be resolved asynchronously
    ///
    /// @return a Promise of type T that resolves with the result of the supplier execution
    default Promise<T> async(Supplier<Result<T>> supplier) {
        return async(promise -> promise.resolve(supplier.get()));
    }

    /// **[Side Effect]**
    /// Run the provided consumer asynchronously and pass the current instance as a parameter. The consumer is executed after the specified timeout.
    ///
    /// @param delay  Time to wait before executing the consumer.
    /// @param action Consumer to execute asynchronously.
    ///
    /// @return Current promise instance.
    default Promise<T> async(TimeSpan delay, Consumer<Promise<T>> action) {
        AsyncExecutor.INSTANCE.runAsync(delay, () -> PromiseImpl.runContained(this, action));

        return this;
    }

    /// **[Pure Transform]**
    /// Continue on the given executor. Returns a new promise that is resolved, with this promise's result unchanged
    /// (success value or failure cause alike), ONLY by a task submitted to `executor` once this promise settles. The hop
    /// is always taken: whether this promise is still pending or already resolved when `continueOn` is called, the
    /// returned promise is never resolved with this promise's result on the caller's thread or on the thread that resolved
    /// this promise (a rejected submission is the one exception, below).
    ///
    /// Guarantee, per step:
    /// - Dependent steps (`map`, `flatMap`, `fold`, `withResult`, ...) chained on the RETURNED promise before it
    ///   resolves start on a thread of `executor`. A step attached after the returned promise has already resolved
    ///   runs on the attaching thread, as for any resolved promise. Event handlers (`onResult`, `onSuccess`,
    ///   `onFailure`, ...) on the returned promise keep their own dispatch: they run on the built-in virtual-thread
    ///   pool, not on `executor`.
    /// - Two `continueOn` branches taken from the same promise are independent tasks with no mutual order.
    /// - Continuations attached elsewhere to this promise are unaffected; they run where they would run without the
    ///   hop.
    /// - If `executor` rejects the task ([RejectedExecutionException]) or `Executor.execute` throws anything else
    ///   non-fatal, the returned promise FAILS with a [CoreError.Exception] carrying the thrown exception. (A
    ///   [VirtualMachineError] also fails it, then is rethrown.) The result is never delivered inline as a fallback,
    ///   and the returned promise never stays unresolved. That failure is delivered on the thread that attempted the
    ///   submission, so failure-path steps chained on the returned promise run there.
    ///
    /// The captured [ContextPropagation] snapshot is restored around the resolution, as for [#async(Consumer)]: the
    /// resolver's context when this promise is pending (the capture happens in its event-handler task), the caller's
    /// when it is already resolved.
    ///
    /// Contrast with [#async()], which returns this instance and does NOT hop.
    ///
    /// @param executor Executor that resolves the returned promise.
    ///
    /// @return New promise instance, resolved by a task on `executor` with this promise's result.
    default Promise<T> continueOn(Executor executor) {
        return PromiseImpl.continueOn(this, executor);
    }

    /// **[Pure Transform]**
    /// Continue on the built-in virtual-thread pool, the pool that runs [#async(Consumer)] and
    /// [Promise#promise(Consumer)]. Same guarantee as [#continueOn(Executor)]: dependent steps chained on the
    /// returned promise before it resolves start on a fresh virtual thread of that pool, whether this promise was
    /// pending or already resolved when `continueOn` was called.
    ///
    /// Contrast with [#async()], which returns this instance and does NOT hop.
    ///
    /// @return New promise instance, resolved on a virtual thread with this promise's result.
    default Promise<T> continueOn() {
        return continueOn(AsyncExecutor.INSTANCE.executor());
    }

    /// **[Pure Transform]**
    /// Transform the promise into a promise resolved to [Unit]. This is useful when the promise is used in an "event broker" and the actual value does
    /// not matter.
    ///
    /// This method is a dependent action and executed in the order in which transformations are written in the code.
    ///
    /// @return New promise instance.
    default Promise<Unit> mapToUnit() {
        return map(Unit::toUnit);
    }

    //------------------------------------------------------------------------------------------------------------------
    // Instance all() methods - for-comprehension style composition
    //------------------------------------------------------------------------------------------------------------------
    /// **[Pure Transform]**
    /// Chain a dependent operation with access to this Promise's value.
    /// Enables for-comprehension style composition without nested flatMaps.
    ///
    /// @param fn1 Function that takes the current value and returns a Promise
    /// @param <T1> Type of the result from fn1
    ///
    /// @return Mapper1 for further transformation
    default <T1> Mapper1<T1> all(Fn1<Promise<T1>, T> fn1) {
        return () -> flatMap(v -> fn1.apply(v)
                                     .map(Tuple::tuple));
    }

    /// **[Pure Transform]**
    /// Chain two dependent operations with access to this Promise's value.
    ///
    /// @param fn1 First function that takes the current value and returns a Promise
    /// @param fn2 Second function that takes the current value and returns a Promise
    /// @param <T1> Type of the result from fn1
    /// @param <T2> Type of the result from fn2
    ///
    /// @return Mapper2 for further transformation
    default <T1, T2> Mapper2<T1, T2> all(Fn1<Promise<T1>, T> fn1, Fn1<Promise<T2>, T> fn2) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain three dependent operations with access to this Promise's value.
    ///
    /// @param fn1 First function that takes the current value and returns a Promise
    /// @param fn2 Second function that takes the current value and returns a Promise
    /// @param fn3 Third function that takes the current value and returns a Promise
    /// @param <T1> Type of the result from fn1
    /// @param <T2> Type of the result from fn2
    /// @param <T3> Type of the result from fn3
    ///
    /// @return Mapper3 for further transformation
    default <T1, T2, T3> Mapper3<T1, T2, T3> all(Fn1<Promise<T1>, T> fn1,
                                                 Fn1<Promise<T2>, T> fn2,
                                                 Fn1<Promise<T3>, T> fn3) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain four dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4> Mapper4<T1, T2, T3, T4> all(Fn1<Promise<T1>, T> fn1,
                                                         Fn1<Promise<T2>, T> fn2,
                                                         Fn1<Promise<T3>, T> fn3,
                                                         Fn1<Promise<T4>, T> fn4) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain five dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5> Mapper5<T1, T2, T3, T4, T5> all(Fn1<Promise<T1>, T> fn1,
                                                                 Fn1<Promise<T2>, T> fn2,
                                                                 Fn1<Promise<T3>, T> fn3,
                                                                 Fn1<Promise<T4>, T> fn4,
                                                                 Fn1<Promise<T5>, T> fn5) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain six dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6> Mapper6<T1, T2, T3, T4, T5, T6> all(Fn1<Promise<T1>, T> fn1,
                                                                         Fn1<Promise<T2>, T> fn2,
                                                                         Fn1<Promise<T3>, T> fn3,
                                                                         Fn1<Promise<T4>, T> fn4,
                                                                         Fn1<Promise<T5>, T> fn5,
                                                                         Fn1<Promise<T6>, T> fn6) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain seven dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7> Mapper7<T1, T2, T3, T4, T5, T6, T7> all(Fn1<Promise<T1>, T> fn1,
                                                                                 Fn1<Promise<T2>, T> fn2,
                                                                                 Fn1<Promise<T3>, T> fn3,
                                                                                 Fn1<Promise<T4>, T> fn4,
                                                                                 Fn1<Promise<T5>, T> fn5,
                                                                                 Fn1<Promise<T6>, T> fn6,
                                                                                 Fn1<Promise<T7>, T> fn7) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain eight dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8> Mapper8<T1, T2, T3, T4, T5, T6, T7, T8> all(Fn1<Promise<T1>, T> fn1,
                                                                                         Fn1<Promise<T2>, T> fn2,
                                                                                         Fn1<Promise<T3>, T> fn3,
                                                                                         Fn1<Promise<T4>, T> fn4,
                                                                                         Fn1<Promise<T5>, T> fn5,
                                                                                         Fn1<Promise<T6>, T> fn6,
                                                                                         Fn1<Promise<T7>, T> fn7,
                                                                                         Fn1<Promise<T8>, T> fn8) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain nine dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9> Mapper9<T1, T2, T3, T4, T5, T6, T7, T8, T9> all(Fn1<Promise<T1>, T> fn1,
                                                                                                 Fn1<Promise<T2>, T> fn2,
                                                                                                 Fn1<Promise<T3>, T> fn3,
                                                                                                 Fn1<Promise<T4>, T> fn4,
                                                                                                 Fn1<Promise<T5>, T> fn5,
                                                                                                 Fn1<Promise<T6>, T> fn6,
                                                                                                 Fn1<Promise<T7>, T> fn7,
                                                                                                 Fn1<Promise<T8>, T> fn8,
                                                                                                 Fn1<Promise<T9>, T> fn9) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain ten dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> Mapper10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> all(Fn1<Promise<T1>, T> fn1,
                                                                                                            Fn1<Promise<T2>, T> fn2,
                                                                                                            Fn1<Promise<T3>, T> fn3,
                                                                                                            Fn1<Promise<T4>, T> fn4,
                                                                                                            Fn1<Promise<T5>, T> fn5,
                                                                                                            Fn1<Promise<T6>, T> fn6,
                                                                                                            Fn1<Promise<T7>, T> fn7,
                                                                                                            Fn1<Promise<T8>, T> fn8,
                                                                                                            Fn1<Promise<T9>, T> fn9,
                                                                                                            Fn1<Promise<T10>, T> fn10) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain eleven dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> Mapper11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> all(Fn1<Promise<T1>, T> fn1,
                                                                                                                      Fn1<Promise<T2>, T> fn2,
                                                                                                                      Fn1<Promise<T3>, T> fn3,
                                                                                                                      Fn1<Promise<T4>, T> fn4,
                                                                                                                      Fn1<Promise<T5>, T> fn5,
                                                                                                                      Fn1<Promise<T6>, T> fn6,
                                                                                                                      Fn1<Promise<T7>, T> fn7,
                                                                                                                      Fn1<Promise<T8>, T> fn8,
                                                                                                                      Fn1<Promise<T9>, T> fn9,
                                                                                                                      Fn1<Promise<T10>, T> fn10,
                                                                                                                      Fn1<Promise<T11>, T> fn11) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v),
                                              fn11.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain twelve dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> Mapper12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> all(Fn1<Promise<T1>, T> fn1,
                                                                                                                                Fn1<Promise<T2>, T> fn2,
                                                                                                                                Fn1<Promise<T3>, T> fn3,
                                                                                                                                Fn1<Promise<T4>, T> fn4,
                                                                                                                                Fn1<Promise<T5>, T> fn5,
                                                                                                                                Fn1<Promise<T6>, T> fn6,
                                                                                                                                Fn1<Promise<T7>, T> fn7,
                                                                                                                                Fn1<Promise<T8>, T> fn8,
                                                                                                                                Fn1<Promise<T9>, T> fn9,
                                                                                                                                Fn1<Promise<T10>, T> fn10,
                                                                                                                                Fn1<Promise<T11>, T> fn11,
                                                                                                                                Fn1<Promise<T12>, T> fn12) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v),
                                              fn11.apply(v),
                                              fn12.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain thirteen dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> Mapper13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> all(Fn1<Promise<T1>, T> fn1,
                                                                                                                                          Fn1<Promise<T2>, T> fn2,
                                                                                                                                          Fn1<Promise<T3>, T> fn3,
                                                                                                                                          Fn1<Promise<T4>, T> fn4,
                                                                                                                                          Fn1<Promise<T5>, T> fn5,
                                                                                                                                          Fn1<Promise<T6>, T> fn6,
                                                                                                                                          Fn1<Promise<T7>, T> fn7,
                                                                                                                                          Fn1<Promise<T8>, T> fn8,
                                                                                                                                          Fn1<Promise<T9>, T> fn9,
                                                                                                                                          Fn1<Promise<T10>, T> fn10,
                                                                                                                                          Fn1<Promise<T11>, T> fn11,
                                                                                                                                          Fn1<Promise<T12>, T> fn12,
                                                                                                                                          Fn1<Promise<T13>, T> fn13) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v),
                                              fn11.apply(v),
                                              fn12.apply(v),
                                              fn13.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain fourteen dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> Mapper14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> all(Fn1<Promise<T1>, T> fn1,
                                                                                                                                                    Fn1<Promise<T2>, T> fn2,
                                                                                                                                                    Fn1<Promise<T3>, T> fn3,
                                                                                                                                                    Fn1<Promise<T4>, T> fn4,
                                                                                                                                                    Fn1<Promise<T5>, T> fn5,
                                                                                                                                                    Fn1<Promise<T6>, T> fn6,
                                                                                                                                                    Fn1<Promise<T7>, T> fn7,
                                                                                                                                                    Fn1<Promise<T8>, T> fn8,
                                                                                                                                                    Fn1<Promise<T9>, T> fn9,
                                                                                                                                                    Fn1<Promise<T10>, T> fn10,
                                                                                                                                                    Fn1<Promise<T11>, T> fn11,
                                                                                                                                                    Fn1<Promise<T12>, T> fn12,
                                                                                                                                                    Fn1<Promise<T13>, T> fn13,
                                                                                                                                                    Fn1<Promise<T14>, T> fn14) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v),
                                              fn11.apply(v),
                                              fn12.apply(v),
                                              fn13.apply(v),
                                              fn14.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Chain fifteen dependent operations with access to this Promise's value.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> Mapper15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> all(Fn1<Promise<T1>, T> fn1,
                                                                                                                                                              Fn1<Promise<T2>, T> fn2,
                                                                                                                                                              Fn1<Promise<T3>, T> fn3,
                                                                                                                                                              Fn1<Promise<T4>, T> fn4,
                                                                                                                                                              Fn1<Promise<T5>, T> fn5,
                                                                                                                                                              Fn1<Promise<T6>, T> fn6,
                                                                                                                                                              Fn1<Promise<T7>, T> fn7,
                                                                                                                                                              Fn1<Promise<T8>, T> fn8,
                                                                                                                                                              Fn1<Promise<T9>, T> fn9,
                                                                                                                                                              Fn1<Promise<T10>, T> fn10,
                                                                                                                                                              Fn1<Promise<T11>, T> fn11,
                                                                                                                                                              Fn1<Promise<T12>, T> fn12,
                                                                                                                                                              Fn1<Promise<T13>, T> fn13,
                                                                                                                                                              Fn1<Promise<T14>, T> fn14,
                                                                                                                                                              Fn1<Promise<T15>, T> fn15) {
        return () -> flatMap(v -> Promise.all(fn1.apply(v),
                                              fn2.apply(v),
                                              fn3.apply(v),
                                              fn4.apply(v),
                                              fn5.apply(v),
                                              fn6.apply(v),
                                              fn7.apply(v),
                                              fn8.apply(v),
                                              fn9.apply(v),
                                              fn10.apply(v),
                                              fn11.apply(v),
                                              fn12.apply(v),
                                              fn13.apply(v),
                                              fn14.apply(v),
                                              fn15.apply(v))
                                         .id());
    }

    //------------------------------------------------------------------------------------------------------------------
    // Instance allOrCancel() methods - for-comprehension style composition with cancellation
    //------------------------------------------------------------------------------------------------------------------
    /// **[Pure Transform]**
    /// Like instance [#all(Fn1)], but cancels remaining promises on first failure.
    /// Single promise variant - no cancellation needed, behaves identically to [#all(Fn1)].
    ///
    /// @param fn1 Function that takes the current value and returns a Promise
    /// @param <T1> Type of the result from fn1
    ///
    /// @return Mapper1 for further transformation
    default <T1> Mapper1<T1> allOrCancel(Fn1<Promise<T1>, T> fn1) {
        return () -> flatMap(v -> fn1.apply(v)
                                     .map(Tuple::tuple));
    }

    /// **[Pure Transform]**
    /// Like instance [#all(Fn1, Fn1)], but cancels remaining promises on first failure.
    /// All functions are executed in parallel; if any fails, remaining are cancelled.
    default <T1, T2> Mapper2<T1, T2> allOrCancel(Fn1<Promise<T1>, T> fn1, Fn1<Promise<T2>, T> fn2) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance [#all(Fn1, Fn1, Fn1)], but cancels remaining promises on first failure.
    default <T1, T2, T3> Mapper3<T1, T2, T3> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                         Fn1<Promise<T2>, T> fn2,
                                                         Fn1<Promise<T3>, T> fn3) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4> Mapper4<T1, T2, T3, T4> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                 Fn1<Promise<T2>, T> fn2,
                                                                 Fn1<Promise<T3>, T> fn3,
                                                                 Fn1<Promise<T4>, T> fn4) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5> Mapper5<T1, T2, T3, T4, T5> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                         Fn1<Promise<T2>, T> fn2,
                                                                         Fn1<Promise<T3>, T> fn3,
                                                                         Fn1<Promise<T4>, T> fn4,
                                                                         Fn1<Promise<T5>, T> fn5) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6> Mapper6<T1, T2, T3, T4, T5, T6> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                 Fn1<Promise<T2>, T> fn2,
                                                                                 Fn1<Promise<T3>, T> fn3,
                                                                                 Fn1<Promise<T4>, T> fn4,
                                                                                 Fn1<Promise<T5>, T> fn5,
                                                                                 Fn1<Promise<T6>, T> fn6) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7> Mapper7<T1, T2, T3, T4, T5, T6, T7> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                         Fn1<Promise<T2>, T> fn2,
                                                                                         Fn1<Promise<T3>, T> fn3,
                                                                                         Fn1<Promise<T4>, T> fn4,
                                                                                         Fn1<Promise<T5>, T> fn5,
                                                                                         Fn1<Promise<T6>, T> fn6,
                                                                                         Fn1<Promise<T7>, T> fn7) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8> Mapper8<T1, T2, T3, T4, T5, T6, T7, T8> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                 Fn1<Promise<T2>, T> fn2,
                                                                                                 Fn1<Promise<T3>, T> fn3,
                                                                                                 Fn1<Promise<T4>, T> fn4,
                                                                                                 Fn1<Promise<T5>, T> fn5,
                                                                                                 Fn1<Promise<T6>, T> fn6,
                                                                                                 Fn1<Promise<T7>, T> fn7,
                                                                                                 Fn1<Promise<T8>, T> fn8) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9> Mapper9<T1, T2, T3, T4, T5, T6, T7, T8, T9> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                         Fn1<Promise<T2>, T> fn2,
                                                                                                         Fn1<Promise<T3>, T> fn3,
                                                                                                         Fn1<Promise<T4>, T> fn4,
                                                                                                         Fn1<Promise<T5>, T> fn5,
                                                                                                         Fn1<Promise<T6>, T> fn6,
                                                                                                         Fn1<Promise<T7>, T> fn7,
                                                                                                         Fn1<Promise<T8>, T> fn8,
                                                                                                         Fn1<Promise<T9>, T> fn9) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> Mapper10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                    Fn1<Promise<T2>, T> fn2,
                                                                                                                    Fn1<Promise<T3>, T> fn3,
                                                                                                                    Fn1<Promise<T4>, T> fn4,
                                                                                                                    Fn1<Promise<T5>, T> fn5,
                                                                                                                    Fn1<Promise<T6>, T> fn6,
                                                                                                                    Fn1<Promise<T7>, T> fn7,
                                                                                                                    Fn1<Promise<T8>, T> fn8,
                                                                                                                    Fn1<Promise<T9>, T> fn9,
                                                                                                                    Fn1<Promise<T10>, T> fn10) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> Mapper11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                              Fn1<Promise<T2>, T> fn2,
                                                                                                                              Fn1<Promise<T3>, T> fn3,
                                                                                                                              Fn1<Promise<T4>, T> fn4,
                                                                                                                              Fn1<Promise<T5>, T> fn5,
                                                                                                                              Fn1<Promise<T6>, T> fn6,
                                                                                                                              Fn1<Promise<T7>, T> fn7,
                                                                                                                              Fn1<Promise<T8>, T> fn8,
                                                                                                                              Fn1<Promise<T9>, T> fn9,
                                                                                                                              Fn1<Promise<T10>, T> fn10,
                                                                                                                              Fn1<Promise<T11>, T> fn11) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v),
                                                      fn11.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> Mapper12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                                        Fn1<Promise<T2>, T> fn2,
                                                                                                                                        Fn1<Promise<T3>, T> fn3,
                                                                                                                                        Fn1<Promise<T4>, T> fn4,
                                                                                                                                        Fn1<Promise<T5>, T> fn5,
                                                                                                                                        Fn1<Promise<T6>, T> fn6,
                                                                                                                                        Fn1<Promise<T7>, T> fn7,
                                                                                                                                        Fn1<Promise<T8>, T> fn8,
                                                                                                                                        Fn1<Promise<T9>, T> fn9,
                                                                                                                                        Fn1<Promise<T10>, T> fn10,
                                                                                                                                        Fn1<Promise<T11>, T> fn11,
                                                                                                                                        Fn1<Promise<T12>, T> fn12) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v),
                                                      fn11.apply(v),
                                                      fn12.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> Mapper13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                                                  Fn1<Promise<T2>, T> fn2,
                                                                                                                                                  Fn1<Promise<T3>, T> fn3,
                                                                                                                                                  Fn1<Promise<T4>, T> fn4,
                                                                                                                                                  Fn1<Promise<T5>, T> fn5,
                                                                                                                                                  Fn1<Promise<T6>, T> fn6,
                                                                                                                                                  Fn1<Promise<T7>, T> fn7,
                                                                                                                                                  Fn1<Promise<T8>, T> fn8,
                                                                                                                                                  Fn1<Promise<T9>, T> fn9,
                                                                                                                                                  Fn1<Promise<T10>, T> fn10,
                                                                                                                                                  Fn1<Promise<T11>, T> fn11,
                                                                                                                                                  Fn1<Promise<T12>, T> fn12,
                                                                                                                                                  Fn1<Promise<T13>, T> fn13) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v),
                                                      fn11.apply(v),
                                                      fn12.apply(v),
                                                      fn13.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> Mapper14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                                                            Fn1<Promise<T2>, T> fn2,
                                                                                                                                                            Fn1<Promise<T3>, T> fn3,
                                                                                                                                                            Fn1<Promise<T4>, T> fn4,
                                                                                                                                                            Fn1<Promise<T5>, T> fn5,
                                                                                                                                                            Fn1<Promise<T6>, T> fn6,
                                                                                                                                                            Fn1<Promise<T7>, T> fn7,
                                                                                                                                                            Fn1<Promise<T8>, T> fn8,
                                                                                                                                                            Fn1<Promise<T9>, T> fn9,
                                                                                                                                                            Fn1<Promise<T10>, T> fn10,
                                                                                                                                                            Fn1<Promise<T11>, T> fn11,
                                                                                                                                                            Fn1<Promise<T12>, T> fn12,
                                                                                                                                                            Fn1<Promise<T13>, T> fn13,
                                                                                                                                                            Fn1<Promise<T14>, T> fn14) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v),
                                                      fn11.apply(v),
                                                      fn12.apply(v),
                                                      fn13.apply(v),
                                                      fn14.apply(v))
                                         .id());
    }

    /// **[Pure Transform]**
    /// Like instance all(), but cancels remaining promises on first failure.
    default <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> Mapper15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> allOrCancel(Fn1<Promise<T1>, T> fn1,
                                                                                                                                                                      Fn1<Promise<T2>, T> fn2,
                                                                                                                                                                      Fn1<Promise<T3>, T> fn3,
                                                                                                                                                                      Fn1<Promise<T4>, T> fn4,
                                                                                                                                                                      Fn1<Promise<T5>, T> fn5,
                                                                                                                                                                      Fn1<Promise<T6>, T> fn6,
                                                                                                                                                                      Fn1<Promise<T7>, T> fn7,
                                                                                                                                                                      Fn1<Promise<T8>, T> fn8,
                                                                                                                                                                      Fn1<Promise<T9>, T> fn9,
                                                                                                                                                                      Fn1<Promise<T10>, T> fn10,
                                                                                                                                                                      Fn1<Promise<T11>, T> fn11,
                                                                                                                                                                      Fn1<Promise<T12>, T> fn12,
                                                                                                                                                                      Fn1<Promise<T13>, T> fn13,
                                                                                                                                                                      Fn1<Promise<T14>, T> fn14,
                                                                                                                                                                      Fn1<Promise<T15>, T> fn15) {
        return () -> flatMap(v -> Promise.allOrCancel(fn1.apply(v),
                                                      fn2.apply(v),
                                                      fn3.apply(v),
                                                      fn4.apply(v),
                                                      fn5.apply(v),
                                                      fn6.apply(v),
                                                      fn7.apply(v),
                                                      fn8.apply(v),
                                                      fn9.apply(v),
                                                      fn10.apply(v),
                                                      fn11.apply(v),
                                                      fn12.apply(v),
                                                      fn13.apply(v),
                                                      fn14.apply(v),
                                                      fn15.apply(v))
                                         .id());
    }

    /// **[Factory]**
    /// Create a new unresolved promise instance.
    ///
    /// @return New promise instance.
    static <T> Promise<T> promise() {
        return new PromiseImpl<>(null);
    }

    /// **[Factory]**
    /// Create a new resolved promise instance resolved with the provided value.
    ///
    /// @param value Value to resolve the promise with.
    ///
    /// @return New resolved promise instance.
    static <T> Promise<T> resolved(Result<T> value) {
        return new PromiseImpl<>(value);
    }

    /// **[Factory]**
    /// Create a new resolved promise instance resolved into success with the provided value.
    ///
    /// @param value Value to resolve the promise with.
    ///
    /// @return New resolved promise instance.
    static <T> Promise<T> success(T value) {
        return new PromiseImpl<>(Result.success(value));
    }

    /// **[Factory]**
    /// Create a new resolved promise instance resolved into success with the provided value.
    ///
    /// @param value Value to resolve the promise with.
    ///
    /// @return New resolved promise instance.
    static <T> Promise<T> ok(T value) {
        return success(value);
    }

    /// **[Factory]**
    /// Create a new resolved promise instance resolved into failure with the provided cause.
    ///
    /// @param cause Cause to resolve the promise with.
    ///
    /// @return New resolved promise instance.
    static <T> Promise<T> failure(Cause cause) {
        return new PromiseImpl<>(Result.failure(cause));
    }

    /// **[Factory]**
    /// Create a new resolved promise instance resolved into failure with the provided cause.
    ///
    /// @param cause Cause to resolve the promise with.
    ///
    /// @return New resolved promise instance.
    static <T> Promise<T> err(Cause cause) {
        return failure(cause);
    }

    /// **[Factory]**
    /// Create a new unresolved promise instance and run the provided consumer asynchronously with the newly created instance.
    ///
    /// @param consumer Consumer to execute asynchronously with the created instance.
    ///
    /// @return Created instance.
    static <T> Promise<T> promise(Consumer<Promise<T>> consumer) {
        return Promise.<T> promise().async(consumer);
    }

    /// **[Factory]**
    /// Creates a promise that resolves with the result provided by the given supplier.
    ///
    /// @param supplier a supplier that provides a result to resolve the promise
    ///
    /// @return a promise that asynchronously resolves with the result provided by the supplier
    static <T> Promise<T> promise(Supplier<Result<T>> supplier) {
        return promise(promise -> promise.resolve(supplier.get()));
    }

    /// **[Factory]**
    /// Create a new unresolved promise instance and run the provided consumer asynchronously with the newly created instance after the specified timeout.
    ///
    /// @param delay    delay before execution starts
    /// @param consumer Consumer to execute asynchronously with the created instance.
    ///
    /// @return Created instance.
    static <T> Promise<T> promise(TimeSpan delay, Consumer<Promise<T>> consumer) {
        return Promise.<T> promise().async(delay, consumer);
    }

    /// **[Factory]**
    /// Create a new unresolved promise instance and run the provided supplier asynchronously.
    /// Result returned by the supplier is then used to resolve the promise.
    ///
    /// @param delay    delay before execution starts
    /// @param supplier Supplier to execute asynchronously
    ///
    /// @return Created instance.
    static <T> Promise<T> promise(TimeSpan delay, Supplier<Result<T>> supplier) {
        return promise(delay,
                       promise -> promise.resolve(supplier.get()));
    }

    /// **[Query]**
    /// Whether the calling thread is one of the promise timeout scheduler's own threads. Identified by the scheduler's
    /// thread factory, never by the thread's name: a thread merely named like one, and every virtual thread, answer
    /// `false`. A timeout fires its promise inline on such a thread (#749/#750), so a continuation that blocks on that thread
    /// stalls every other pending timeout; a caller about to block asks this first.
    ///
    /// @return `true` on a timeout scheduler thread, `false` anywhere else
    static boolean onTimeoutScheduler() {
        return AsyncExecutor.onTimeoutScheduler();
    }

    /// **[Factory]**
    /// Asynchronously run the provided lambda and eventually resolve returned [Promise] with the value returned by lambda if the call succeeds or with
    /// the failure if call throws exception.
    ///
    /// @param exceptionMapper the function which will transform exception into instance of [Cause]
    /// @param supplier        the call to wrap
    ///
    /// @return the [Promise] instance, which eventually will be resolved with the output of the provided lambda
    static <U> Promise<U> lift(Fn1<? extends Cause, ? super Throwable> exceptionMapper, ThrowingFn0<U> supplier) {
        return Promise.promise(() -> Result.lift(exceptionMapper, supplier));
    }

    /// **[Factory]**
    /// Wrap the call to the provided function into success [Result] if the call succeeds of into failure [Result] if call throws exception.
    ///
    /// @param exceptionMapper the function which will transform exception into instance of [Cause]
    /// @param function        the function to wrap
    ///
    /// @return the [Promise] instance, which eventually will be resolved with the output of the provided lambda
    static <U, T1> Fn1<Promise<U>, T1> liftFn1(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                               ThrowingFn1<U, T1> function) {
        return value -> Promise.promise(() -> Result.lift(exceptionMapper, () -> function.apply(value)));
    }

    /// **[Factory]**
    /// Convenience method for creating a binary function that wraps a throwing function and returns a Promise.
    /// This is a function factory that creates reusable binary functions for promise-based operations.
    ///
    /// @param exceptionMapper Function to convert exceptions to Cause instances
    /// @param function        The throwing binary function to wrap
    /// @param <U>             The return type of the function
    /// @param <T1>            The type of the first parameter
    /// @param <T2>            The type of the second parameter
    ///
    /// @return A binary function that takes two parameters and returns a Promise
    static <U, T1, T2> Fn2<Promise<U>, T1, T2> liftFn2(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                                       ThrowingFn2<U, T1, T2> function) {
        return (value1, value2) -> Promise.promise(() -> Result.lift(exceptionMapper,
                                                                     () -> function.apply(value1, value2)));
    }

    /// **[Factory]**
    /// Convenience method for creating a ternary function that wraps a throwing function and returns a Promise.
    /// This is a function factory that creates reusable ternary functions for promise-based operations.
    ///
    /// @param exceptionMapper Function to convert exceptions to Cause instances
    /// @param function        The throwing ternary function to wrap
    /// @param <U>             The return type of the function
    /// @param <T1>            The type of the first parameter
    /// @param <T2>            The type of the second parameter
    /// @param <T3>            The type of the third parameter
    ///
    /// @return A ternary function that takes three parameters and returns a Promise
    static <U, T1, T2, T3> Fn3<Promise<U>, T1, T2, T3> liftFn3(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                                               ThrowingFn3<U, T1, T2, T3> function) {
        return (value1, value2, value3) -> Promise.promise(() -> Result.lift(exceptionMapper,
                                                                             () -> function.apply(value1, value2, value3)));
    }

    /// **[Factory]**
    /// Same as [#liftFn1(Fn1, ThrowingFn1)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing unary function to wrap
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the parameter
    ///
    /// @return A unary function that takes one parameter and returns a Promise
    static <U, T1> Fn1<Promise<U>, T1> liftFn1(ThrowingFn1<U, T1> function) {
        return liftFn1(Causes::fromThrowable, function);
    }

    /// **[Factory]**
    /// Same as [#liftFn2(Fn1, ThrowingFn2)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing binary function to wrap
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the first parameter
    /// @param <T2>     The type of the second parameter
    ///
    /// @return A binary function that takes two parameters and returns a Promise
    static <U, T1, T2> Fn2<Promise<U>, T1, T2> liftFn2(ThrowingFn2<U, T1, T2> function) {
        return liftFn2(Causes::fromThrowable, function);
    }

    /// **[Factory]**
    /// Same as [#liftFn3(Fn1, ThrowingFn3)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing ternary function to wrap
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the first parameter
    /// @param <T2>     The type of the second parameter
    /// @param <T3>     The type of the third parameter
    ///
    /// @return A ternary function that takes three parameters and returns a Promise
    static <U, T1, T2, T3> Fn3<Promise<U>, T1, T2, T3> liftFn3(ThrowingFn3<U, T1, T2, T3> function) {
        return liftFn3(Causes::fromThrowable, function);
    }

    /// **[Factory]**
    /// Convenience method for directly invoking a throwing unary function and wrapping the result in a Promise.
    /// This method provides immediate invocation rather than returning a function factory.
    ///
    /// @param exceptionMapper Function to convert exceptions to Cause instances
    /// @param function        The throwing unary function to invoke
    /// @param value1          The parameter value to pass to the function
    /// @param <U>             The return type of the function
    /// @param <T1>            The type of the parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1> Promise<U> lift1(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                    ThrowingFn1<U, T1> function,
                                    T1 value1) {
        return Promise.promise(() -> Result.lift(exceptionMapper, () -> function.apply(value1)));
    }

    /// **[Factory]**
    /// Same as [#lift1(Fn1, ThrowingFn1, Object)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing unary function to invoke
    /// @param value1   The parameter value to pass to the function
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1> Promise<U> lift1(ThrowingFn1<U, T1> function, T1 value1) {
        return lift1(Causes::fromThrowable, function, value1);
    }

    /// **[Factory]**
    /// Convenience method for directly invoking a throwing binary function and wrapping the result in a Promise.
    /// This method provides immediate invocation rather than returning a function factory.
    ///
    /// @param exceptionMapper Function to convert exceptions to Cause instances
    /// @param function        The throwing binary function to invoke
    /// @param value1          The first parameter value to pass to the function
    /// @param value2          The second parameter value to pass to the function
    /// @param <U>             The return type of the function
    /// @param <T1>            The type of the first parameter
    /// @param <T2>            The type of the second parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1, T2> Promise<U> lift2(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                        ThrowingFn2<U, T1, T2> function,
                                        T1 value1,
                                        T2 value2) {
        return Promise.promise(() -> Result.lift(exceptionMapper, () -> function.apply(value1, value2)));
    }

    /// **[Factory]**
    /// Same as [#lift2(Fn1, ThrowingFn2, Object, Object)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing binary function to invoke
    /// @param value1   The first parameter value to pass to the function
    /// @param value2   The second parameter value to pass to the function
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the first parameter
    /// @param <T2>     The type of the second parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1, T2> Promise<U> lift2(ThrowingFn2<U, T1, T2> function, T1 value1, T2 value2) {
        return lift2(Causes::fromThrowable, function, value1, value2);
    }

    /// **[Factory]**
    /// Convenience method for directly invoking a throwing ternary function and wrapping the result in a Promise.
    /// This method provides immediate invocation rather than returning a function factory.
    ///
    /// @param exceptionMapper Function to convert exceptions to Cause instances
    /// @param function        The throwing ternary function to invoke
    /// @param value1          The first parameter value to pass to the function
    /// @param value2          The second parameter value to pass to the function
    /// @param value3          The third parameter value to pass to the function
    /// @param <U>             The return type of the function
    /// @param <T1>            The type of the first parameter
    /// @param <T2>            The type of the second parameter
    /// @param <T3>            The type of the third parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1, T2, T3> Promise<U> lift3(Fn1<? extends Cause, ? super Throwable> exceptionMapper,
                                            ThrowingFn3<U, T1, T2, T3> function,
                                            T1 value1,
                                            T2 value2,
                                            T3 value3) {
        return Promise.promise(() -> Result.lift(exceptionMapper, () -> function.apply(value1, value2, value3)));
    }

    /// **[Factory]**
    /// Same as [#lift3(Fn1, ThrowingFn3, Object, Object, Object)] with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param function The throwing ternary function to invoke
    /// @param value1   The first parameter value to pass to the function
    /// @param value2   The second parameter value to pass to the function
    /// @param value3   The third parameter value to pass to the function
    /// @param <U>      The return type of the function
    /// @param <T1>     The type of the first parameter
    /// @param <T2>     The type of the second parameter
    /// @param <T3>     The type of the third parameter
    ///
    /// @return A Promise that will be resolved with the function result or failure
    static <U, T1, T2, T3> Promise<U> lift3(ThrowingFn3<U, T1, T2, T3> function, T1 value1, T2 value2, T3 value3) {
        return lift3(Causes::fromThrowable, function, value1, value2, value3);
    }

    /// **[Factory]**
    /// Asynchronously run the provided lambda and eventually resolve returned [Promise] with the [Unit] if the call succeeds or with the failure
    /// if call throws exception.
    ///
    /// @param exceptionMapper the function which will transform exception into instance of [Cause]
    /// @param runnable        the call to wrap
    ///
    /// @return the [Promise] instance which eventually will be resolved with the [Unit] or with the failure with the provided cause.
    static Promise<Unit> lift(Fn1<? extends Cause, ? super Throwable> exceptionMapper, ThrowingRunnable runnable) {
        return Promise.promise(() -> Result.lift(exceptionMapper, runnable));
    }

    /// **[Factory]**
    /// Asynchronously run the provided lambda and eventually resolve returned [Promise] with the [Unit] if the call succeeds or with the failure
    /// if call throws exception.
    ///
    /// @param cause    the cause, which will be used to create a failure result
    /// @param supplier the call to wrap
    ///
    /// @return the [Promise] instance, which eventually will be resolved with the output of the provided lambda
    static <U> Promise<U> lift(Cause cause, ThrowingFn0<U> supplier) {
        return Promise.promise(() -> Result.lift(cause, supplier));
    }

    /// **[Factory]**
    /// Similar to [#lift(Fn1,ThrowingFn0)] but with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param supplier the call to wrap
    ///
    /// @return the [Promise] instance, which eventually will be resolved with the output of the provided lambda
    static <U> Promise<U> lift(ThrowingFn0<U> supplier) {
        return Promise.promise(() -> Result.lift(supplier));
    }

    /// **[Factory]**
    /// Asynchronously run the provided lambda and eventually resolve returned [Promise] with the [Unit] if the call succeeds or with the failure
    /// if call throws exception.
    ///
    /// @param cause    the cause, which will be used to create a failure result
    /// @param runnable the call to wrap
    ///
    /// @return the [Promise] instance which eventually will be resolved with the [Unit] or with the failure with the provided cause.
    static Promise<Unit> lift(Cause cause, ThrowingRunnable runnable) {
        return Promise.promise(() -> Result.lift(cause, runnable));
    }

    /// **[Factory]**
    /// Similar to [#lift(Fn1,ThrowingRunnable)] but with [Causes#fromThrowable(Throwable)] used for exception mapping.
    ///
    /// @param runnable the call to wrap
    ///
    /// @return Unit result which is success if no exceptions were thrown or failure otherwise
    static Promise<Unit> lift(ThrowingRunnable runnable) {
        return Promise.promise(() -> Result.lift(runnable));
    }

    /// **[Factory]**
    /// Asynchronously run the provided lambda and eventually resolve returned [Promise] with the [Unit] if the call succeeds or with the failure
    ///
    /// @param action the action to run
    ///
    /// @return the [Promise] instance which eventually will be resolved with the [Unit] or with the failure with the provided cause.
    static Promise<Unit> async(Runnable action) {
        return Promise.lift(CoreError::exception, action::run);
    }

    /// **[Resolution]**
    /// Fail all provided promises with the provided cause.
    ///
    /// @param cause    Cause to fail the promises with.
    /// @param promises Promises to fail.
    @SafeVarargs
    @Contract
    static <T> void failAll(Cause cause, Promise<T>... promises) {
        failAll(cause, List.of(promises));
    }

    /// **[Resolution]**
    /// Fail all provided promises with the provided cause.
    ///
    /// @param cause    Cause to fail the promises with.
    /// @param promises Promises to fail.
    @Contract
    static <T> void failAll(Cause cause, List<Promise<T>> promises) {
        promises.forEach(promise -> promise.fail(cause));
    }

    /// **[Factory]**
    /// Instance of the [Promise] resolved into success with [Unit].
    ///
    /// @return The singleton instance of the [Promise] resolved into success with [Unit].
    static Promise<Unit> unitPromise() {
        return UNIT;
    }

    /// **[Factory]**
    /// Return promise which will be resolved once any of the promises provided as parameters are resolved with success. If none of the promises
    /// are resolved with success, then the created instance will be resolved with the provided `failureResult`.
    ///
    /// With no inputs the created instance is resolved at once with `failureResult`.
    ///
    /// @param failureResult Result in case if no instances were resolved with success
    /// @param promises      Input promises
    ///
    /// @return Created instance
    @SafeVarargs
    static <T> Promise<T> any(Result<T> failureResult, Promise<T>... promises) {
        return any(failureResult, List.of(promises));
    }

    /// **[Factory]**
    /// Return promise which will be resolved once any of the promises provided as parameters are resolved with success. If none of the promises
    /// are resolved with success, then the created instance will be resolved with the provided `failureResult`.
    ///
    /// With no inputs the created instance is resolved at once with `failureResult`.
    ///
    /// @param failureResult Result in case if no instances were resolved with success
    /// @param promises      Input promises
    ///
    /// @return Created instance
    static <T> Promise<T> any(Result<T> failureResult, List<Promise<T>> promises) {
        return promises.isEmpty()
               ? Promise.resolved(failureResult)
               : anyWithFailure(failureResult, promises);
    }

    private static <T> Promise<T> anyWithFailure(Result<T> failureResult, List<Promise<T>> promises) {
        return Promise.promise(anySuccess -> threshold(promises.size(), () -> anySuccess.resolve(failureResult)).apply(at -> promises.forEach(promise -> promise.withResult(result -> result.onSuccess(anySuccess::succeed)
                                                                                                                                                                                            .onSuccessRun(() -> cancelAll(promises))
                                                                                                                                                                                            .onResultRun(at::registerEvent)))));
    }

    /// **[Factory]**
    /// Return promise which will be resolved once any of the promises provided as parameters are resolved with success. If none of the promises
    /// are resolved with success, then the created instance will be resolved with a [Causes.CompositeCause] holding the cause of every input,
    /// in input order (not completion order), once the last input has failed.
    ///
    /// With no inputs the returned promise is resolved at once with [CoreError#emptyAny()].
    ///
    /// @param promises Input promises
    ///
    /// @return Created instance
    @SafeVarargs
    static <T> Promise<T> any(Promise<T>... promises) {
        return anyOrComposite(List.of(promises));
    }

    /// **[Factory]**
    /// Return promise which will be resolved once any of the promises provided as parameters are resolved with success. If none of the promises
    /// are resolved with success, then the created instance will be resolved with a [Causes.CompositeCause] holding the cause of every input,
    /// in input order (not completion order), once the last input has failed.
    ///
    /// With no inputs the returned promise is resolved at once with [CoreError#emptyAny()].
    ///
    /// @param promises Input promises
    ///
    /// @return Created instance
    static <T> Promise<T> any(List<Promise<T>> promises) {
        return anyOrComposite(promises);
    }

    private static <T> Promise<T> anyOrComposite(List<Promise<T>> promises) {
        var inputs = List.copyOf(promises);

        return inputs.isEmpty()
               ? CoreError.emptyAny().promise()
               : Promise.promise(anySuccess -> watchAny(anySuccess, inputs));
    }

    @Contract
    private static <T> void watchAny(Promise<T> anySuccess, List<Promise<T>> inputs) {
        var collector = resultCollector(inputs.size(), results -> anySuccess.resolve(allFailed(results)));

        IntStream.range(0,
                        inputs.size())
                 .forEach(index -> inputs.get(index)
                                         .withResult(result -> result.onSuccess(anySuccess::succeed)
                                                                     .onSuccessRun(() -> cancelAll(inputs))
                                                                     .onResultRun(() -> collector.registerEvent(index,
                                                                                                                result))));
    }

    // Reached only after every input has resolved; a success has already resolved the output by then
    // (it is delivered before its event is registered), making this resolution a no-op in that case.
    private static <T> Result<T> allFailed(Object[] results) {
        return Causes.composite(Stream.of(results).map(result -> (Result<?>) result).toArray(Result<?>[]::new)).result();
    }

    /// **[Side Effect]**
    /// Install the process-wide [FatalEscapeHandler], which then receives every [Error] escaping a continuation
    /// of any promise in this JVM. Meant for a host's entry point (`main`, a test extension), never for a
    /// component that can exist more than once per JVM. The escapes recorded before the first install in the
    /// process (the first 16) are replayed to the handler before this returns.
    ///
    /// @param handler the handler to install
    ///
    /// @return the registration whose [FatalEscapeHandler.Registration#uninstall()] frees the slot, or
    ///         [FatalEscapeError#ALREADY_INSTALLED] when another handler holds it
    static Result<FatalEscapeHandler.Registration> installFatalEscapeHandler(FatalEscapeHandler handler) {
        return FatalEscapes.install(handler);
    }

    /// The number of [Error]s that escaped a continuation and reached no handler: those that escaped while no
    /// handler was installed after the first install, and those beyond the replay buffer before it. Each one
    /// was still logged at ERROR where it escaped.
    ///
    /// @return the count since JVM start
    static long unownedFatalEscapes() {
        return FatalEscapes.unowned();
    }

    /// **[Resolution]**
    /// Cancel all provided promises.
    ///
    /// @param promises Input promises.
    @SafeVarargs
    @Contract
    static <T> void cancelAll(Promise<T>... promises) {
        cancelAll(List.of(promises));
    }

    /// **[Resolution]**
    /// Cancel all provided promises.
    ///
    /// @param promises Input promises.
    @Contract
    static <T> void cancelAll(List<Promise<T>> promises) {
        failAll(PROMISE_CANCELLED, promises);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved with the list containing results from all passed promises.
    ///
    /// @param promises Collection of promises to be resolved.
    ///
    /// @return Promise instance, which will be resolved with the list of results from resolved promises.
    @SuppressWarnings("unchecked")
    static <T> Promise<List<Result<T>>> allOf(Collection<Promise<T>> promises) {
        if (promises.isEmpty()) {
            return Promise.success(List.of());
        }

        var array = promises.toArray(new Promise[0]);
        var promise = Promise.promise();
        var collector = ResultCollector.resultCollector(promises.size(),
                                                        values -> promise.succeed(List.of(values)));

        IntStream.range(0,
                        promises.size())
                 .forEach(index -> array[index].withResult(result -> collector.registerEvent(index, result)));

        return promise.map(list -> (List<Result<T>>) list);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// The function for a single input promise is provided for completeness.
    ///
    /// @param promise1 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    static <T1> Mapper1<T1> all(Promise<T1> promise1) {
        var causes = Causes.composite();

        return () -> promise1.map(Tuple::tuple)
                             .mapError(causes::append);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2> Mapper2<T1, T2> all(Promise<T1> promise1, Promise<T2> promise2) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0], (Result<T2>) values[1]).id(),
                                 promise1,
                                 promise2);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3> Mapper3<T1, T2, T3> all(Promise<T1> promise1, Promise<T2> promise2, Promise<T3> promise3) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2]).id(),
                                 promise1,
                                 promise2,
                                 promise3);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4> Mapper4<T1, T2, T3, T4> all(Promise<T1> promise1,
                                                        Promise<T2> promise2,
                                                        Promise<T3> promise3,
                                                        Promise<T4> promise4) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    /// @param promise5 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5> Mapper5<T1, T2, T3, T4, T5> all(Promise<T1> promise1,
                                                                Promise<T2> promise2,
                                                                Promise<T3> promise3,
                                                                Promise<T4> promise4,
                                                                Promise<T5> promise5) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    /// @param promise5 Input promise
    /// @param promise6 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6> Mapper6<T1, T2, T3, T4, T5, T6> all(Promise<T1> promise1,
                                                                        Promise<T2> promise2,
                                                                        Promise<T3> promise3,
                                                                        Promise<T4> promise4,
                                                                        Promise<T5> promise5,
                                                                        Promise<T6> promise6) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    /// @param promise5 Input promise
    /// @param promise6 Input promise
    /// @param promise7 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7> Mapper7<T1, T2, T3, T4, T5, T6, T7> all(Promise<T1> promise1,
                                                                                Promise<T2> promise2,
                                                                                Promise<T3> promise3,
                                                                                Promise<T4> promise4,
                                                                                Promise<T5> promise5,
                                                                                Promise<T6> promise6,
                                                                                Promise<T7> promise7) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    /// @param promise5 Input promise
    /// @param promise6 Input promise
    /// @param promise7 Input promise
    /// @param promise8 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8> Mapper8<T1, T2, T3, T4, T5, T6, T7, T8> all(Promise<T1> promise1,
                                                                                        Promise<T2> promise2,
                                                                                        Promise<T3> promise3,
                                                                                        Promise<T4> promise4,
                                                                                        Promise<T5> promise5,
                                                                                        Promise<T6> promise6,
                                                                                        Promise<T7> promise7,
                                                                                        Promise<T8> promise8) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8);
    }

    /// **[Factory]**
    /// Return a promise which will be resolved when all promises passed as a parameter are resolved. If any of the provided promises are
    /// resolved with error, then the resulting promise will be also resolved with error.
    ///
    /// @param promise1 Input promise
    /// @param promise2 Input promise
    /// @param promise3 Input promise
    /// @param promise4 Input promise
    /// @param promise5 Input promise
    /// @param promise6 Input promise
    /// @param promise7 Input promise
    /// @param promise8 Input promise
    /// @param promise9 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9> Mapper9<T1, T2, T3, T4, T5, T6, T7, T8, T9> all(Promise<T1> promise1,
                                                                                                Promise<T2> promise2,
                                                                                                Promise<T3> promise3,
                                                                                                Promise<T4> promise4,
                                                                                                Promise<T5> promise5,
                                                                                                Promise<T6> promise6,
                                                                                                Promise<T7> promise7,
                                                                                                Promise<T8> promise8,
                                                                                                Promise<T9> promise9) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> Mapper10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> all(Promise<T1> promise1,
                                                                                                           Promise<T2> promise2,
                                                                                                           Promise<T3> promise3,
                                                                                                           Promise<T4> promise4,
                                                                                                           Promise<T5> promise5,
                                                                                                           Promise<T6> promise6,
                                                                                                           Promise<T7> promise7,
                                                                                                           Promise<T8> promise8,
                                                                                                           Promise<T9> promise9,
                                                                                                           Promise<T10> promise10) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> Mapper11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> all(Promise<T1> promise1,
                                                                                                                     Promise<T2> promise2,
                                                                                                                     Promise<T3> promise3,
                                                                                                                     Promise<T4> promise4,
                                                                                                                     Promise<T5> promise5,
                                                                                                                     Promise<T6> promise6,
                                                                                                                     Promise<T7> promise7,
                                                                                                                     Promise<T8> promise8,
                                                                                                                     Promise<T9> promise9,
                                                                                                                     Promise<T10> promise10,
                                                                                                                     Promise<T11> promise11) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9],
                                                      (Result<T11>) values[10]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10,
                                 promise11);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> Mapper12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> all(Promise<T1> promise1,
                                                                                                                               Promise<T2> promise2,
                                                                                                                               Promise<T3> promise3,
                                                                                                                               Promise<T4> promise4,
                                                                                                                               Promise<T5> promise5,
                                                                                                                               Promise<T6> promise6,
                                                                                                                               Promise<T7> promise7,
                                                                                                                               Promise<T8> promise8,
                                                                                                                               Promise<T9> promise9,
                                                                                                                               Promise<T10> promise10,
                                                                                                                               Promise<T11> promise11,
                                                                                                                               Promise<T12> promise12) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9],
                                                      (Result<T11>) values[10],
                                                      (Result<T12>) values[11]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10,
                                 promise11,
                                 promise12);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> Mapper13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> all(Promise<T1> promise1,
                                                                                                                                         Promise<T2> promise2,
                                                                                                                                         Promise<T3> promise3,
                                                                                                                                         Promise<T4> promise4,
                                                                                                                                         Promise<T5> promise5,
                                                                                                                                         Promise<T6> promise6,
                                                                                                                                         Promise<T7> promise7,
                                                                                                                                         Promise<T8> promise8,
                                                                                                                                         Promise<T9> promise9,
                                                                                                                                         Promise<T10> promise10,
                                                                                                                                         Promise<T11> promise11,
                                                                                                                                         Promise<T12> promise12,
                                                                                                                                         Promise<T13> promise13) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9],
                                                      (Result<T11>) values[10],
                                                      (Result<T12>) values[11],
                                                      (Result<T13>) values[12]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10,
                                 promise11,
                                 promise12,
                                 promise13);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> Mapper14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> all(Promise<T1> promise1,
                                                                                                                                                   Promise<T2> promise2,
                                                                                                                                                   Promise<T3> promise3,
                                                                                                                                                   Promise<T4> promise4,
                                                                                                                                                   Promise<T5> promise5,
                                                                                                                                                   Promise<T6> promise6,
                                                                                                                                                   Promise<T7> promise7,
                                                                                                                                                   Promise<T8> promise8,
                                                                                                                                                   Promise<T9> promise9,
                                                                                                                                                   Promise<T10> promise10,
                                                                                                                                                   Promise<T11> promise11,
                                                                                                                                                   Promise<T12> promise12,
                                                                                                                                                   Promise<T13> promise13,
                                                                                                                                                   Promise<T14> promise14) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9],
                                                      (Result<T11>) values[10],
                                                      (Result<T12>) values[11],
                                                      (Result<T13>) values[12],
                                                      (Result<T14>) values[13]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10,
                                 promise11,
                                 promise12,
                                 promise13,
                                 promise14);
    }

    /// **[Factory]**
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> Mapper15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> all(Promise<T1> promise1,
                                                                                                                                                             Promise<T2> promise2,
                                                                                                                                                             Promise<T3> promise3,
                                                                                                                                                             Promise<T4> promise4,
                                                                                                                                                             Promise<T5> promise5,
                                                                                                                                                             Promise<T6> promise6,
                                                                                                                                                             Promise<T7> promise7,
                                                                                                                                                             Promise<T8> promise8,
                                                                                                                                                             Promise<T9> promise9,
                                                                                                                                                             Promise<T10> promise10,
                                                                                                                                                             Promise<T11> promise11,
                                                                                                                                                             Promise<T12> promise12,
                                                                                                                                                             Promise<T13> promise13,
                                                                                                                                                             Promise<T14> promise14,
                                                                                                                                                             Promise<T15> promise15) {
        return () -> setupResult(values -> Result.all((Result<T1>) values[0],
                                                      (Result<T2>) values[1],
                                                      (Result<T3>) values[2],
                                                      (Result<T4>) values[3],
                                                      (Result<T5>) values[4],
                                                      (Result<T6>) values[5],
                                                      (Result<T7>) values[6],
                                                      (Result<T8>) values[7],
                                                      (Result<T9>) values[8],
                                                      (Result<T10>) values[9],
                                                      (Result<T11>) values[10],
                                                      (Result<T12>) values[11],
                                                      (Result<T13>) values[12],
                                                      (Result<T14>) values[13],
                                                      (Result<T15>) values[14]).id(),
                                 promise1,
                                 promise2,
                                 promise3,
                                 promise4,
                                 promise5,
                                 promise6,
                                 promise7,
                                 promise8,
                                 promise9,
                                 promise10,
                                 promise11,
                                 promise12,
                                 promise13,
                                 promise14,
                                 promise15);
    }

    //------------------------------------------------------------------------------------------------------------------
    // Static allOrCancel() methods - like all() but cancel remaining on first failure
    //------------------------------------------------------------------------------------------------------------------
    /// **[Factory]**
    /// Like [#all(Promise)], but cancels remaining promises on first failure.
    /// Single promise variant - no cancellation needed, delegates to [#all(Promise)].
    ///
    /// @param promise1 Input promise
    ///
    /// @return Promise instance, which will be resolved with all collected results.
    static <T1> Mapper1<T1> allOrCancel(Promise<T1> promise1) {
        return all(promise1);
    }

    /// **[Factory]**
    /// Like [#all(Promise, Promise)], but cancels remaining promises on first failure.
    /// The result promise is resolved with the first failure's cause.
    @SuppressWarnings("unchecked")
    static <T1, T2> Mapper2<T1, T2> allOrCancel(Promise<T1> promise1, Promise<T2> promise2) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0], (Result<T2>) values[1]).id(),
                                         promise1,
                                         promise2);
    }

    /// **[Factory]**
    /// Like [#all(Promise, Promise, Promise)], but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3> Mapper3<T1, T2, T3> allOrCancel(Promise<T1> promise1,
                                                        Promise<T2> promise2,
                                                        Promise<T3> promise3) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2]).id(),
                                         promise1,
                                         promise2,
                                         promise3);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4> Mapper4<T1, T2, T3, T4> allOrCancel(Promise<T1> promise1,
                                                                Promise<T2> promise2,
                                                                Promise<T3> promise3,
                                                                Promise<T4> promise4) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5> Mapper5<T1, T2, T3, T4, T5> allOrCancel(Promise<T1> promise1,
                                                                        Promise<T2> promise2,
                                                                        Promise<T3> promise3,
                                                                        Promise<T4> promise4,
                                                                        Promise<T5> promise5) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6> Mapper6<T1, T2, T3, T4, T5, T6> allOrCancel(Promise<T1> promise1,
                                                                                Promise<T2> promise2,
                                                                                Promise<T3> promise3,
                                                                                Promise<T4> promise4,
                                                                                Promise<T5> promise5,
                                                                                Promise<T6> promise6) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7> Mapper7<T1, T2, T3, T4, T5, T6, T7> allOrCancel(Promise<T1> promise1,
                                                                                        Promise<T2> promise2,
                                                                                        Promise<T3> promise3,
                                                                                        Promise<T4> promise4,
                                                                                        Promise<T5> promise5,
                                                                                        Promise<T6> promise6,
                                                                                        Promise<T7> promise7) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8> Mapper8<T1, T2, T3, T4, T5, T6, T7, T8> allOrCancel(Promise<T1> promise1,
                                                                                                Promise<T2> promise2,
                                                                                                Promise<T3> promise3,
                                                                                                Promise<T4> promise4,
                                                                                                Promise<T5> promise5,
                                                                                                Promise<T6> promise6,
                                                                                                Promise<T7> promise7,
                                                                                                Promise<T8> promise8) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9> Mapper9<T1, T2, T3, T4, T5, T6, T7, T8, T9> allOrCancel(Promise<T1> promise1,
                                                                                                        Promise<T2> promise2,
                                                                                                        Promise<T3> promise3,
                                                                                                        Promise<T4> promise4,
                                                                                                        Promise<T5> promise5,
                                                                                                        Promise<T6> promise6,
                                                                                                        Promise<T7> promise7,
                                                                                                        Promise<T8> promise8,
                                                                                                        Promise<T9> promise9) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> Mapper10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> allOrCancel(Promise<T1> promise1,
                                                                                                                   Promise<T2> promise2,
                                                                                                                   Promise<T3> promise3,
                                                                                                                   Promise<T4> promise4,
                                                                                                                   Promise<T5> promise5,
                                                                                                                   Promise<T6> promise6,
                                                                                                                   Promise<T7> promise7,
                                                                                                                   Promise<T8> promise8,
                                                                                                                   Promise<T9> promise9,
                                                                                                                   Promise<T10> promise10) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> Mapper11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> allOrCancel(Promise<T1> promise1,
                                                                                                                             Promise<T2> promise2,
                                                                                                                             Promise<T3> promise3,
                                                                                                                             Promise<T4> promise4,
                                                                                                                             Promise<T5> promise5,
                                                                                                                             Promise<T6> promise6,
                                                                                                                             Promise<T7> promise7,
                                                                                                                             Promise<T8> promise8,
                                                                                                                             Promise<T9> promise9,
                                                                                                                             Promise<T10> promise10,
                                                                                                                             Promise<T11> promise11) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9],
                                                              (Result<T11>) values[10]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10,
                                         promise11);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> Mapper12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> allOrCancel(Promise<T1> promise1,
                                                                                                                                       Promise<T2> promise2,
                                                                                                                                       Promise<T3> promise3,
                                                                                                                                       Promise<T4> promise4,
                                                                                                                                       Promise<T5> promise5,
                                                                                                                                       Promise<T6> promise6,
                                                                                                                                       Promise<T7> promise7,
                                                                                                                                       Promise<T8> promise8,
                                                                                                                                       Promise<T9> promise9,
                                                                                                                                       Promise<T10> promise10,
                                                                                                                                       Promise<T11> promise11,
                                                                                                                                       Promise<T12> promise12) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9],
                                                              (Result<T11>) values[10],
                                                              (Result<T12>) values[11]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10,
                                         promise11,
                                         promise12);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> Mapper13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> allOrCancel(Promise<T1> promise1,
                                                                                                                                                 Promise<T2> promise2,
                                                                                                                                                 Promise<T3> promise3,
                                                                                                                                                 Promise<T4> promise4,
                                                                                                                                                 Promise<T5> promise5,
                                                                                                                                                 Promise<T6> promise6,
                                                                                                                                                 Promise<T7> promise7,
                                                                                                                                                 Promise<T8> promise8,
                                                                                                                                                 Promise<T9> promise9,
                                                                                                                                                 Promise<T10> promise10,
                                                                                                                                                 Promise<T11> promise11,
                                                                                                                                                 Promise<T12> promise12,
                                                                                                                                                 Promise<T13> promise13) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9],
                                                              (Result<T11>) values[10],
                                                              (Result<T12>) values[11],
                                                              (Result<T13>) values[12]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10,
                                         promise11,
                                         promise12,
                                         promise13);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> Mapper14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> allOrCancel(Promise<T1> promise1,
                                                                                                                                                           Promise<T2> promise2,
                                                                                                                                                           Promise<T3> promise3,
                                                                                                                                                           Promise<T4> promise4,
                                                                                                                                                           Promise<T5> promise5,
                                                                                                                                                           Promise<T6> promise6,
                                                                                                                                                           Promise<T7> promise7,
                                                                                                                                                           Promise<T8> promise8,
                                                                                                                                                           Promise<T9> promise9,
                                                                                                                                                           Promise<T10> promise10,
                                                                                                                                                           Promise<T11> promise11,
                                                                                                                                                           Promise<T12> promise12,
                                                                                                                                                           Promise<T13> promise13,
                                                                                                                                                           Promise<T14> promise14) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9],
                                                              (Result<T11>) values[10],
                                                              (Result<T12>) values[11],
                                                              (Result<T13>) values[12],
                                                              (Result<T14>) values[13]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10,
                                         promise11,
                                         promise12,
                                         promise13,
                                         promise14);
    }

    /// **[Factory]**
    /// Like static all(), but cancels remaining promises on first failure.
    @SuppressWarnings("unchecked")
    static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> Mapper15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> allOrCancel(Promise<T1> promise1,
                                                                                                                                                                     Promise<T2> promise2,
                                                                                                                                                                     Promise<T3> promise3,
                                                                                                                                                                     Promise<T4> promise4,
                                                                                                                                                                     Promise<T5> promise5,
                                                                                                                                                                     Promise<T6> promise6,
                                                                                                                                                                     Promise<T7> promise7,
                                                                                                                                                                     Promise<T8> promise8,
                                                                                                                                                                     Promise<T9> promise9,
                                                                                                                                                                     Promise<T10> promise10,
                                                                                                                                                                     Promise<T11> promise11,
                                                                                                                                                                     Promise<T12> promise12,
                                                                                                                                                                     Promise<T13> promise13,
                                                                                                                                                                     Promise<T14> promise14,
                                                                                                                                                                     Promise<T15> promise15) {
        return () -> setupResultOrCancel(values -> Result.all((Result<T1>) values[0],
                                                              (Result<T2>) values[1],
                                                              (Result<T3>) values[2],
                                                              (Result<T4>) values[3],
                                                              (Result<T5>) values[4],
                                                              (Result<T6>) values[5],
                                                              (Result<T7>) values[6],
                                                              (Result<T8>) values[7],
                                                              (Result<T9>) values[8],
                                                              (Result<T10>) values[9],
                                                              (Result<T11>) values[10],
                                                              (Result<T12>) values[11],
                                                              (Result<T13>) values[12],
                                                              (Result<T14>) values[13],
                                                              (Result<T15>) values[14]).id(),
                                         promise1,
                                         promise2,
                                         promise3,
                                         promise4,
                                         promise5,
                                         promise6,
                                         promise7,
                                         promise8,
                                         promise9,
                                         promise10,
                                         promise11,
                                         promise12,
                                         promise13,
                                         promise14,
                                         promise15);
    }

    /// **[Factory]**
    /// Like [#allOf(Collection)], but cancels remaining promises on first failure.
    /// The result promise is resolved with the first failure's cause.
    ///
    /// @param promises Collection of promises to be resolved.
    ///
    /// @return Promise instance, which will be resolved with the list of results from resolved promises.
    @SuppressWarnings("unchecked")
    static <T> Promise<List<Result<T>>> allOfOrCancel(Collection<Promise<T>> promises) {
        if (promises.isEmpty()) {
            return Promise.success(List.of());
        }

        var promiseList = List.copyOf(promises);
        var promise = Promise.promise();
        var collector = ResultCollector.resultCollector(promiseList.size(),
                                                        values -> promise.succeed(List.of(values)));

        for (int i = 0; i < promiseList.size(); i++) {
            final var index = i;

            promiseList.get(index)
                       .withResult(result -> collector.registerEvent(index, result))
                       .withFailure(cause -> cancelAllOfOrCancel(cause, promise, promiseList));
        }

        return promise.map(list -> (List<Result<T>>) list);
    }

    private static <T> void cancelAllOfOrCancel(Cause cause, Promise<?> output, List<Promise<T>> promises) {
        output.fail(cause);
        promises.forEach(Promise::cancel);
    }

    Promise<Unit> UNIT = Promise.resolved(unitResult());

    CoreError.Cancelled PROMISE_CANCELLED = new CoreError.Cancelled("Promise cancelled");

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper1
    interface Mapper1<T1> {
        Promise<Tuple1<T1>> id();

        default <R> Promise<R> map(Fn1<R, T1> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn1<Promise<R>, T1> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper2
    interface Mapper2<T1, T2> {
        Promise<Tuple2<T1, T2>> id();

        default <R> Promise<R> map(Fn2<R, T1, T2> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn2<Promise<R>, T1, T2> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper3
    interface Mapper3<T1, T2, T3> {
        Promise<Tuple3<T1, T2, T3>> id();

        default <R> Promise<R> map(Fn3<R, T1, T2, T3> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn3<Promise<R>, T1, T2, T3> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper4
    interface Mapper4<T1, T2, T3, T4> {
        Promise<Tuple4<T1, T2, T3, T4>> id();

        default <R> Promise<R> map(Fn4<R, T1, T2, T3, T4> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn4<Promise<R>, T1, T2, T3, T4> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper5
    interface Mapper5<T1, T2, T3, T4, T5> {
        Promise<Tuple5<T1, T2, T3, T4, T5>> id();

        default <R> Promise<R> map(Fn5<R, T1, T2, T3, T4, T5> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn5<Promise<R>, T1, T2, T3, T4, T5> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper6
    interface Mapper6<T1, T2, T3, T4, T5, T6> {
        Promise<Tuple6<T1, T2, T3, T4, T5, T6>> id();

        default <R> Promise<R> map(Fn6<R, T1, T2, T3, T4, T5, T6> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn6<Promise<R>, T1, T2, T3, T4, T5, T6> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper7
    interface Mapper7<T1, T2, T3, T4, T5, T6, T7> {
        Promise<Tuple7<T1, T2, T3, T4, T5, T6, T7>> id();

        default <R> Promise<R> map(Fn7<R, T1, T2, T3, T4, T5, T6, T7> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn7<Promise<R>, T1, T2, T3, T4, T5, T6, T7> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper8
    interface Mapper8<T1, T2, T3, T4, T5, T6, T7, T8> {
        Promise<Tuple8<T1, T2, T3, T4, T5, T6, T7, T8>> id();

        default <R> Promise<R> map(Fn8<R, T1, T2, T3, T4, T5, T6, T7, T8> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn8<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper9
    interface Mapper9<T1, T2, T3, T4, T5, T6, T7, T8, T9> {
        Promise<Tuple9<T1, T2, T3, T4, T5, T6, T7, T8, T9>> id();

        default <R> Promise<R> map(Fn9<R, T1, T2, T3, T4, T5, T6, T7, T8, T9> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn9<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper10
    interface Mapper10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> {
        Promise<Tuple10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10>> id();

        default <R> Promise<R> map(Fn10<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn10<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper11
    interface Mapper11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> {
        Promise<Tuple11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11>> id();

        default <R> Promise<R> map(Fn11<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn11<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper12
    interface Mapper12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> {
        Promise<Tuple12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12>> id();

        default <R> Promise<R> map(Fn12<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn12<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper13
    interface Mapper13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> {
        Promise<Tuple13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13>> id();

        default <R> Promise<R> map(Fn13<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn13<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper14
    interface Mapper14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> {
        Promise<Tuple14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>> id();

        default <R> Promise<R> map(Fn14<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn14<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    /// Helper interface for convenient tuple transformation.
    ///
    /// @see Result.Mapper15
    interface Mapper15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> {
        Promise<Tuple15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15>> id();

        default <R> Promise<R> map(Fn15<R, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> mapper) {
            return id().map(tuple -> tuple.map(mapper));
        }

        default <R> Promise<R> flatMap(Fn15<Promise<R>, T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> mapper) {
            return id().flatMap(tuple -> tuple.map(mapper));
        }
    }

    private static <R> Promise<R> setupResult(FnX<Result<R>> transformer, Promise<?>... promises) {
        var promise = Promise.<R> promise();
        var collector = resultCollector(promises.length,
                                        values -> promise.resolve(transformer.apply(values)));
        int count = 0;

        for (var p : promises) {
            final var index = count++;

            p.withResult(result -> collector.registerEvent(index, result));
        }

        return promise;
    }

    private static <R> Promise<R> setupResultOrCancel(FnX<Result<R>> transformer, Promise<?>... promises) {
        var promise = Promise.<R> promise();
        var collector = resultCollector(promises.length,
                                        values -> promise.resolve(transformer.apply(values)));
        int count = 0;

        for (var p : promises) {
            final var index = count++;

            p.withResult(result -> collector.registerEvent(index, result))
             .withFailure(cause -> cancelAllUntyped(cause, promise, promises));
        }

        return promise;
    }

    private static void cancelAllUntyped(Cause cause, Promise<?> output, Promise<?>... promises) {
        output.fail(cause);
        for (var p : promises) {
            p.cancel();
        }
    }
}

enum AsyncExecutor {
    INSTANCE;
    // #749/#750: .timeout()'s delayed-failure task used to share this pool's virtual-thread carriers with
    // every other .async() offload in the codebase. A timeout is exactly the guard relied on when the
    // system is under load -- and CPU-bound work pinning every carrier is a form of load -- so a timeout
    // that must win a carrier to fire is not actually bounded. This scheduler is dedicated SOLELY to
    // runAsync(TimeSpan, Runnable): platform threads, scheduled by the OS rather than the JVM's
    // virtual-thread carrier pool, so they cannot be starved by virtual-thread carrier exhaustion.
    // General .async() offload work (runAsync(Runnable)) is unchanged and still runs on `executor`.
    //
    // Sized at a small fixed pool rather than one thread: firing a timeout resolves its promise inline
    // on this scheduler's own thread (Promise.allOf's aggregation runs inline via CompletionMap, not
    // offloaded -- see #749 condition-1 analysis), so a continuation that blocks on that thread would
    // stall every OTHER pending timeout sharing a single-threaded scheduler. Four lanes bound that blast
    // radius to "more than four timeouts blocked concurrently", not "any one blocked timeout".
    //
    // #838 review round 1: this deliberately does NOT reuse org.pragmatica.lang.utils.VirtualThreadScheduler
    // (whose own class doc states the opposite principle: timekeeping submits to virtual threads, never
    // runs a task body inline). The two designs solve different problems -- VirtualThreadScheduler
    // decouples timing from arbitrary task execution; this pool's job is narrower, to fire the timeout
    // ITSELF without depending on carrier availability, which is exactly the dependency
    // VirtualThreadScheduler's own submit-to-virtual-thread step would reintroduce. See
    // VirtualThreadScheduler's class doc for the full reconciliation of both designs' trade-offs.
    private static final int TIMEOUT_SCHEDULER_THREADS = 4;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    // ScheduledThreadPoolExecutor (not the ScheduledExecutorService interface) so setRemoveOnCancelPolicy
    // is reachable: without it, a cancelled task's slot in the internal DelayedWorkQueue is reclaimed only
    // when its delay elapses, not at cancel() time. .timeout() (below) cancels its scheduled fail task the
    // moment the promise resolves by any other means -- with the policy off, that cancellation would be a
    // logical no-op as far as the queue is concerned, and a server minting thousands of 30s-timeout promises
    // per second would still accumulate thousands of dead-but-queued entries (each holding a closure and a
    // ContextPropagation snapshot) for up to the full timeout duration. #749/#750 follow-up.
    private final ScheduledThreadPoolExecutor timeoutScheduler = createTimeoutScheduler();
    private static ScheduledThreadPoolExecutor createTimeoutScheduler() {
        var pool = new ScheduledThreadPoolExecutor(TIMEOUT_SCHEDULER_THREADS, timeoutSchedulerThreads());

        pool.setRemoveOnCancelPolicy(true);

        return pool;
    }
    // The marker is the thread's class, set by this factory alone: a platform thread that merely carries the
    // scheduler's name, and every virtual thread, are not TimeoutSchedulerThreads.
    private static ThreadFactory timeoutSchedulerThreads() {
        var created = new AtomicInteger();

        return task -> new TimeoutSchedulerThread(task, "promise-timeout-scheduler-" + created.getAndIncrement());
    }
    // Whether the calling thread was made by the timeout scheduler's factory.
    static boolean onTimeoutScheduler() {
        return Thread.currentThread() instanceof TimeoutSchedulerThread;
    }
    private static final class TimeoutSchedulerThread extends Thread {
        TimeoutSchedulerThread(Runnable task, String name) {
            super(task, name);
            setDaemon(true);
        }
    }
    // The virtual-thread-per-task pool behind runAsync(Runnable), for Promise.continueOn(), which captures and
    // restores the ContextPropagation snapshot itself.
    Executor executor() {
        return executor;
    }
    @Contract
    void runAsync(Runnable runnable) {
        var snapshot = ContextPropagation.INSTANCE.capture();
        // #1311: execute, not submit. submit() wrapped the task in a Future nobody read, so a Throwable
        // leaving the task was silently kept there. Continuations now contain their own escapes and
        // rethrow only a VirtualMachineError, which execute() lets reach the thread's uncaught handler.
        execute(executor, () -> ContextPropagation.INSTANCE.runWith(snapshot, runnable));
    }
    /// Hands `task` to `executor`. A controlling clock counts it from here, so there is no moment between the
    /// submission and the start of the task in which nothing seems to run.
    @Contract
    static void execute(Executor executor, Runnable task) {
        var control = Time.control();

        if (control == null) {
            executor.execute(task);

            return;
        }

        var counted = TaskCount.submitted(task);
        var accepted = false;

        try {
            executor.execute(counted);
            accepted = true;
        } finally {
            if (!accepted) {
                counted.abandon();
            }
        }
    }
    @Contract
    ScheduledFuture<?> runAsync(TimeSpan delay, Runnable runnable) {
        var snapshot = ContextPropagation.INSTANCE.capture();
        Runnable task = () -> ContextPropagation.INSTANCE.runWith(snapshot, runnable);
        var control = Time.control();

        if (control == null) {
            return timeoutScheduler.schedule(task, delay.nanos(), TimeUnit.NANOSECONDS);
        }

        return control.arm(task,
                           delay.nanos(),
                           0L,
                           timeoutScheduler,
                           body -> timeoutScheduler.schedule(body, delay.nanos(), TimeUnit.NANOSECONDS));
    }
    // Test-only observability: number of tasks still sitting in the scheduler's delay queue. With
    // setRemoveOnCancelPolicy(true) above, a cancelled task is purged from this count synchronously,
    // on the cancelling thread -- no polling needed to observe the effect of an early promise resolution.
    @Contract
    int pendingTimeoutCount() {
        return timeoutScheduler.getQueue()
                               .size();
    }
}

final class PromiseImpl<T> implements Promise<T> {
    @SuppressWarnings("LoggerInitializedWithForeignClass")
    private static final Logger log = LoggerFactory.getLogger(Promise.class);

    volatile Result<T> result;
    volatile Completion<T> stack;

    // Rely on default initialization to null
    PromiseImpl(Result<T> result) {
        this.result = result;
    }

    @Override
    public String toString() {
        return result == null
               ? "Promise<>"
               : "Promise<" + result + '>';
    }

    @Override
    public boolean isResolved() {
        return result != null;
    }

    @Override
    public Promise<T> onResult(Consumer<Result<T>> action) {
        if (result != null) {
            try {
                action.accept(result);
            } catch (Throwable escape) {
                escaped(ON_RESULT, escape);
                rethrowIfFatal(escape);
            }
        } else {
            push(new CompletionOnResult<>(action));
        }

        return this;
    }

    @Override
    public <U> Promise<U> fold(Fn1<Promise<U>, Result<T>> action) {
        if (result != null) {
            try {
                return action.apply(result);
            } catch (Throwable escape) {
                var cause = escaped(FOLD, escape);

                rethrowIfFatal(escape);

                return new PromiseImpl<>(cause.result());
            }
        } else {
            return chain(action);
        }
    }

    @Override
    public <U> Promise<U> replaceResult(Fn1<Result<U>, Result<T>> transformation) {
        if (result != null) {
            try {
                return new PromiseImpl<>(transformation.apply(result));
            } catch (Throwable escape) {
                var cause = escaped(REPLACE_RESULT, escape);

                rethrowIfFatal(escape);

                return new PromiseImpl<>(cause.result());
            }
        } else {
            var dependency = new PromiseImpl<U>(null);

            push(new CompletionMap<>(dependency, transformation));

            return dependency;
        }
    }

    @Override
    public Result<T> await() {
        if (result != null) {
            return result;
        }

        var thread = Thread.currentThread();

        if (log.isTraceEnabled()) {
            var stackTraceElement = thread.getStackTrace() [2];

            log.trace("Thread {} ({}) is waiting for resolution of Promise {} at {}:{}",
                      thread.threadId(),
                      thread.getName(),
                      this,
                      stackTraceElement.getFileName(),
                      stackTraceElement.getLineNumber());
        }

        var control = Time.control();

        if (control != null) {
            return awaitOn(HeldAwait.heldAwait(control), Long.MAX_VALUE);
        }

        push(new CompletionJoin<>(thread));
        while (result == null) {
            // #914: park() returns at once, flag intact, on an interrupted thread -- without this
            // check the loop re-parked forever at 100% CPU and no supervisor could end the wait.
            if (thread.isInterrupted()) {
                return interruptedUnlessResolved();
            }

            LockSupport.park();
        }

        return result;
    }

    /// Await for resolution of current instance with specified timeout. Note that if timeout is expired, then the current instance remains unresolved.
    ///
    /// @param timeout Timeout to wait for resolution
    ///
    /// @return If the instance is resolved while waiting, then the result of resolution is returned. Otherwise, the Timeout error is returned.
    @Override
    public Result<T> await(TimeSpan timeout) {
        if (result != null) {
            return result;
        }

        var thread = Thread.currentThread();

        if (log.isTraceEnabled()) {
            var stackTraceElement = thread.getStackTrace() [2];

            log.trace("Thread {} ({}) is waiting for resolution of Promise {} at {}:{} for {}ns",
                      thread.threadId(),
                      thread.getName(),
                      this,
                      stackTraceElement.getFileName(),
                      stackTraceElement.getLineNumber(),
                      timeout.nanos());
        }

        var control = Time.control();

        if (control != null) {
            return awaitOn(HeldAwait.heldAwait(control), timeout.nanos());
        }

        push(new CompletionJoin<>(thread));
        var deadline = System.nanoTime() + timeout.nanos();
        // By difference: a timeout too large to add wraps the deadline around.
        while (result == null && System.nanoTime() - deadline < 0) {
            if (thread.isInterrupted()) {
                return interruptedUnlessResolved();
            }

            LockSupport.parkNanos(deadline - System.nanoTime());
        }

        if (result == null) {
            return new CoreError.Timeout("Promise is not resolved within specified timeout").result();
        }

        return result;
    }

    /// Both forms of `await` under a controlling clock: the waiter parks, and measures the timeout, on that clock.
    private Result<T> awaitOn(HeldAwait waiter, long timeoutNanos) {
        push(new CompletionJoin<>(Thread.currentThread(), waiter));
        var timeOver = waiter.await(() -> result != null, timeoutNanos);

        if (result != null) {
            return result;
        }
        // As on the system clock: a time already over is a timeout, whether or not the flag is set.
        return timeoutNanos > 0 && ! timeOver && Thread.currentThread().isInterrupted()
               ? interruptedUnlessResolved()
               : new CoreError.Timeout("Promise is not resolved within specified timeout").result();
    }

    /// #914 policy: interruption ENDS the wait with this failure and PRESERVES the flag (the
    /// interrupt addressed the thread, not this wait, so an outer loop that checks it stops too);
    /// the promise itself stays unresolved, exactly as on a timeout. Chosen over
    /// "uninterruptible but non-spinning" because every test backstop and executor shutdown in
    /// the codebase relies on interrupt actually ending a wait, and every `await()` caller already
    /// handles a failed `Result`.
    private static final CoreError.Interrupted AWAIT_INTERRUPTED = new CoreError.Interrupted("Thread interrupted while awaiting Promise resolution");

    /// A resolution that landed between the loop condition and the interrupt check still wins —
    /// the same re-read the timed variant does after its loop.
    private Result<T> interruptedUnlessResolved() {
        var resolved = result;

        return resolved != null
               ? resolved
               : AWAIT_INTERRUPTED.result();
    }

    @Override
    public Promise<T> resolve(Result<T> value) {
        if (RESULT.compareAndSet(this, null, value)) {
            VirtualMachineError fatal = null;
            // #1311, defensive and NOT exercised by a test (rev1362 R2-M2 reddened nothing): a completion
            // pushed while a batch was running is drained by push()'s own lost-wakeup guard, so this loop
            // rarely has a second round to protect. It stays so that a VME out of one round cannot orphan a
            // round that does exist.
            do {
                try {
                    processActions();
                } catch (VirtualMachineError escape) {
                    fatal = fatal == null
                            ? escape
                            : fatal;
                }
            } while (this.stack != null);

            rethrowIfFatal(fatal);
        }

        return this;
    }

    @SuppressWarnings("rawtypes")
    private void processActions() {
        Completion head;

        do {
            head = this.stack;
        } while (!STACK.compareAndSet(this, head, null));
        // Fast path: single dependent completion (most common case in chains)
        if (head != null && head.next == null && !(head instanceof CompletionOnResult)) {
            head.complete(result);

            return;
        }
        // Split all completions into three lists - joins, regular completions (dependent transformations), and
        // event handlers.
        // Regular completions are executed immediately, event processors executed asynchronously.
        // Joins are executed after all regular completions are done.
        CompletionJoin joins = null;
        CompletionOnResult events = null;
        Completion actions = null;
        Completion current = head;
        Completion tmp;
        // Split and reverse the list in one pass
        while (current != null) {
            tmp = current.next;
            switch ((CompletionMarker) current) {
                case CompletionJoin join -> {
                    join.next = joins;
                    joins = join;
                }
                case CompletionOnResult event -> {
                    event.next = events;
                    events = event;
                }
                case CompletionFold action -> {
                    action.next = actions;
                    actions = action;
                }
                case CompletionMap map -> {
                    map.next = actions;
                    actions = map;
                }
                case CompletionResolve resolve -> {
                    resolve.next = actions;
                    actions = resolve;
                }
            }

            current = tmp;
        }

        runEventHandlers(events);
        rethrowIfFatal(runAll(joins, runAll(actions, null)));
    }

    // JBCT-RET-06 waived on the two list walkers: Completion is an intrusive singly-linked list whose
    // terminator is null; wrapping each node in an Option would allocate on the completion hot path (#1356).
    /// #1311: a VirtualMachineError rethrown by one completion must not abandon the rest of the batch this
    /// call CAS-claimed — the sibling dependents would never resolve and a thread parked in `await()` would
    /// never be unparked, which is the ticket's own wedge re-created for a StackOverflowError in one mapper.
    /// Every completion of the batch runs; the first error is returned and rethrown by the caller once the
    /// joins have been unparked, so "rethrown after logging" still holds, one batch later. The call site
    /// nests the two calls: the inner (argument) runs the sequential actions first, the outer the joins
    /// after — the original order.
    @SuppressWarnings({"rawtypes", "unchecked", "JBCT-RET-06"})
    private VirtualMachineError runAll(Completion current, VirtualMachineError first) {
        var fatal = first;

        while (current != null) {
            try {
                current.complete(result);
            } catch (VirtualMachineError escape) {
                fatal = fatal == null
                        ? escape
                        : fatal;
            }

            current = current.next;
        }

        return fatal;
    }

    @SuppressWarnings({"rawtypes", "unchecked", "JBCT-RET-06"})
    private void runEventHandlers(Completion asyncEvents) {
        if (asyncEvents == null) {
            return;
        }

        AsyncExecutor.INSTANCE.runAsync(() -> rethrowIfFatal(runAll(asyncEvents, null)));
    }

    private <U> Promise<U> chain(Fn1<Promise<U>, Result<T>> transformer) {
        var dependency = new PromiseImpl<U>(null);

        push(new CompletionFold<>(dependency, transformer));

        return dependency;
    }

    private void push(Completion<T> completion) {
        Completion<T> prevStack;

        do {
            if (result != null) {
                // In rare circumstances, when one thread resolves the instance while other tries to
                // add new independent completion, we resolve completion here. There might be chances that this might
                // lead to race condition if actions done by completions attached to this Promise have shared data.
                // Otherwise, the dependency chain is still maintained properly even with this invocation.
                completion.complete(result);

                return;
            }

            prevStack = stack;
            completion.next = prevStack;
        } while (!STACK.compareAndSet(this, prevStack, completion));
        // Lost-wakeup guard: the CAS can succeed AFTER a concurrent resolve already drained and
        // exited (empty-stack case), orphaning this completion. If now resolved, drain it ourselves.
        // processActions() CAS-claims the whole stack (STACK.compareAndSet(this, head, null)), so each
        // completion runs EXACTLY once whether the resolver or this push wins the claim.
        if (result != null) {
            processActions();
        }
    }

    static final String FOLD = "fold";
    static final String REPLACE_RESULT = "replaceResult";
    static final String ON_RESULT = "onResult";
    static final String ASYNC = "async";

    /// #1311: the one place a Throwable escaping a continuation is handled. Before it, an escape on an
    /// executor thread vanished into the Future that [AsyncExecutor#runAsync(Runnable)] discarded: the
    /// dependent promise never resolved, nothing was logged, and every completion claimed in the same
    /// batch — handlers behind the thrower, joins of threads already parked in `await()` — was skipped.
    ///
    /// Logs the escape at ERROR with its origin and returns the cause the dependent promise fails
    /// with. The origin is the top frame of the escape's own stack trace: for a mapper that is the
    /// line that threw, which the continuation's class name (a `Promise$$Lambda` for `map`/`flatMap`)
    /// could not give. The caller resolves the dependent, THEN calls [#rethrowIfFatal(Throwable)]:
    /// a [VirtualMachineError] must not be hidden behind a failed Result, but the dependent must not
    /// stay wedged either, so both happen, in that order. Not classified [Cause.Terminal] or
    /// [Cause.Transient]: an escape is a bug, and whether a retry can help is the caller's call
    /// (#1297's sealer retries its drain after a pause by design).
    ///
    /// Every [Error], a [VirtualMachineError] or not, is then handed to the installed [FatalEscapeHandler]
    /// (see [FatalEscapes]); a [RuntimeException] is not. This is the only call into the hook, and it sits on
    /// the escape path: the completion path does not reach it.
    static Cause escaped(String continuation, Throwable escape) {
        var origin = originOf(escape);
        var cause = new CoreError.Exception("Throwable escaped " + continuation
                                           + " continuation at " + origin
                                           + ": " + escape,
                                            escape);

        log.error("{}", cause.message(), escape);
        if (escape instanceof Error error) {
            notifyFatalEscape(continuation, error, origin);
        }

        return cause;
    }

    /// The hook must never change the escape's own handling: whatever it throws (a StackOverflowError on a
    /// near-exhausted stack, a NoClassDefFoundError once its class failed to initialise) is dropped here, so
    /// the caller still resolves the dependent and rethrows a VME exactly as without a handler.
    @SuppressWarnings("JBCT-EX-03")
    private static void notifyFatalEscape(String continuation, Error error, String origin) {
        try {
            FatalEscapes.escaped(continuation, error, origin);
        } catch (Throwable hookFailure) {
        // Nothing safe to do on this path; the escape itself was already logged above.
        }
    }

    /// The origin named in the Cause is the first frame that belongs to neither the JDK nor this library:
    /// a mapper that calls `Integer.parseInt` throws from `NumberFormatException.forInputString`, and that
    /// frame would tell a reader nothing about which continuation broke. This finds the continuation's own
    /// line only when the continuation HAS a frame — a method reference straight into the JDK
    /// (`map(Integer::parseInt)`) has none, so the frame named is the next caller below: the line that
    /// RESOLVED the source (or the executor's frame when that was the timeout scheduler), not the `map`
    /// line. Falls back to the top frame when every frame is framework (a JDK-internal recursion), and
    /// says so when the trace is empty.
    private static String originOf(Throwable escape) {
        var trace = escape.getStackTrace();

        if (trace.length == 0) {
            return "unknown origin (empty stack trace)";
        }

        for (var frame : trace) {
            if (!isFrameworkFrame(frame.getClassName())) {
                return frame.toString();
            }
        }

        return trace[0].toString();
    }

    private static boolean isFrameworkFrame(String className) {
        return className.startsWith("java.") || className.startsWith("jdk.") || className.startsWith("sun.") || className.startsWith("org.pragmatica.lang.");
    }

    /// Also the rethrow-after-the-batch primitive: `Causes.rethrowIfFatal(null)` is a no-op, so the
    /// batch loops hand it whatever they collected without a null check of their own.
    private static void rethrowIfFatal(Throwable escape) {
        Causes.rethrowIfFatal(escape);
    }

    /// [Promise#continueOn(Executor)]: the hopped promise is resolved only by the task submitted from
    /// [#resolveOn(Executor, PromiseImpl, Result)], never by `source`'s own completion.
    static <T> Promise<T> continueOn(Promise<T> source, Executor executor) {
        var hopped = new PromiseImpl<T>(null);

        source.onResult(result -> resolveOn(executor, hopped, result));

        return hopped;
    }

    /// Submits the resolution of `target` to `executor`, restoring the context snapshot captured here. This method
    /// runs inside the source's event-handler task when the source is pending, so the snapshot is that task's (the
    /// resolver's context, as for a plain `map`), and the caller's context when the source is already resolved. A
    /// submission that throws anything non-fatal (a rejection or any other exception out of `Executor.execute`) fails
    /// `target` with it (FER: the caller observes the failure instead of a promise that never resolves); a
    /// [VirtualMachineError] fails `target` first and is then rethrown. The result itself is never delivered on this
    /// thread.
    private static <T> Unit resolveOn(Executor executor, PromiseImpl<T> target, Result<T> result) {
        var snapshot = ContextPropagation.INSTANCE.capture();

        try {
            AsyncExecutor.execute(executor,
                                  () -> ContextPropagation.INSTANCE.runWith(snapshot, () -> target.resolve(result)));
        } catch (Throwable thrown) {
            target.resolve(CoreError.exception(thrown).result());
            rethrowIfFatal(thrown);
        }

        return Unit.unit();
    }

    /// The consumer given to `async`/`Promise.promise(consumer)` is entrusted with resolving the promise
    /// it receives, so an escape fails that promise (a no-op if the consumer already resolved it).
    static <T> Unit runContained(Promise<T> promise, Consumer<Promise<T>> consumer) {
        try {
            consumer.accept(promise);
        } catch (Throwable escape) {
            promise.resolve(escaped(ASYNC, escape).result());
            rethrowIfFatal(escape);
        }

        return Unit.unit();
    }

    sealed interface CompletionMarker permits CompletionOnResult, CompletionFold, CompletionMap, CompletionResolve, CompletionJoin {}

    abstract static class Completion<T> {
        volatile Completion<T> next;

        @Contract
        abstract public void complete(Result<T> value);
    }

    final static class CompletionFold<U, T> extends Completion<T> implements CompletionMarker {
        private final PromiseImpl<U> dependency;
        private final Fn1<Promise<U>, Result<T>> transformer;

        CompletionFold(PromiseImpl<U> dependency, Fn1<Promise<U>, Result<T>> transformer) {
            this.dependency = dependency;
            this.transformer = transformer;
        }

        @Override
        @SuppressWarnings("unchecked")
        @Contract
        public void complete(Result<T> value) {
            Promise<U> inner;

            try {
                inner = transformer.apply(value);
            } catch (Throwable escape) {
                dependency.resolve(escaped(FOLD, escape).result());
                rethrowIfFatal(escape);

                return;
            }

            if (inner instanceof PromiseImpl<?> impl) {
                if (impl.result != null) {
                    dependency.resolve((Result<U>) impl.result);
                } else {
                    ((PromiseImpl<U>) impl).push(new CompletionResolve<>(dependency));
                }
            } else {
                inner.onResult(dependency::resolve);
            }
        }
    }

    final static class CompletionMap<U, T> extends Completion<T> implements CompletionMarker {
        private final PromiseImpl<U> dependency;
        private final Fn1<Result<U>, Result<T>> transformer;

        CompletionMap(PromiseImpl<U> dependency, Fn1<Result<U>, Result<T>> transformer) {
            this.dependency = dependency;
            this.transformer = transformer;
        }

        @Override
        @Contract
        public void complete(Result<T> value) {
            Result<U> mapped;

            try {
                mapped = transformer.apply(value);
            } catch (Throwable escape) {
                dependency.resolve(escaped(REPLACE_RESULT, escape).result());
                rethrowIfFatal(escape);

                return;
            }

            dependency.resolve(mapped);
        }
    }

    final static class CompletionResolve<T> extends Completion<T> implements CompletionMarker {
        private final PromiseImpl<T> target;

        CompletionResolve(PromiseImpl<T> target) {
            this.target = target;
        }

        @Override
        @Contract
        public void complete(Result<T> value) {
            target.resolve(value);
        }
    }

    final static class CompletionOnResult<T> extends Completion<T> implements CompletionMarker {
        private final Consumer<Result<T>> consumer;

        CompletionOnResult(Consumer<Result<T>> consumer) {
            this.consumer = consumer;
        }

        @Override
        @Contract
        public void complete(Result<T> value) {
            try {
                consumer.accept(value);
            } catch (Throwable escape) {
                escaped(ON_RESULT, escape);
                rethrowIfFatal(escape);
            }
        }
    }

    final static class CompletionJoin<T> extends Completion<T> implements CompletionMarker {
        private final Thread thread;
        private final HeldAwait waiter;

        CompletionJoin(Thread thread) {
            this(thread, null);
        }

        CompletionJoin(Thread thread, HeldAwait waiter) {
            this.waiter = waiter;
            this.thread = thread;
        }

        @Override
        @Contract
        public void complete(Result<T> value) {
            if (log.isTraceEnabled()) {
                var stackTraceElement = thread.getStackTrace() [2];

                log.trace("Unblocking thread {} ({}) after resolution of Promise with {} at {}:{}",
                          thread.threadId(),
                          thread.getName(),
                          value,
                          stackTraceElement.getFileName(),
                          stackTraceElement.getLineNumber());
            }

            if (waiter == null) {
                LockSupport.unpark(thread);
            } else {
                waiter.wake();
            }
        }
    }

    private static final VarHandle RESULT = lookupHandle("result", Result.class);
    private static final VarHandle STACK = lookupHandle("stack", PromiseImpl.Completion.class);

    @Contract
    private static VarHandle lookupHandle(String fieldName, Class<?> fieldType) {
        try {
            return MethodHandles.lookup().findVarHandle(PromiseImpl.class, fieldName, fieldType);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static {
        // Reduce the risk of rare disastrous classloading in the first call to
        // LockSupport.park: https://bugs.openjdk.org/browse/JDK-8074773
        @SuppressWarnings("unused")
        Class<?> ensureLoaded = LockSupport.class;
        // Initialise the fatal-escape hook here, on an ordinary stack: initialised first inside the catch of a
        // StackOverflowError it can fail, and a class that failed to initialise stays unusable for the JVM's life.
        FatalEscapes.unowned();
    }
}
