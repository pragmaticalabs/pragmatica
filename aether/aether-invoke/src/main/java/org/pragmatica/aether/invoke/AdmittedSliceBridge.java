// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.ExecutionOutcome;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Settlement;
import org.pragmatica.aether.slice.CallerIdentity;
import org.pragmatica.aether.slice.ObservabilityStrategyCell;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.SliceDefect;
import org.pragmatica.aether.slice.topic.MessageContext;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.serialization.SliceCodec;


/// One admission boundary for every registered bridge, including same-node invocations.
///
/// #1573: it is also the one place every execution on this node passes, so it records each execution's
/// outcome for the leader's all-instances-failed detector — success, or a [SliceDefect] the bridge
/// produced. A failure the method returned itself, an admission refusal, and a reply timeout are not recorded.
record AdmittedSliceBridge(SliceBridge delegate,
                           Supplier<InvocationAdmission> admission,
                           ExecutionRecorder recorder,
                           CallRecorder calls) implements SliceBridge {
    /// #1573: receives one outcome per finished execution.
    @FunctionalInterface
    interface ExecutionRecorder {
        ExecutionRecorder NONE = (_, _) -> Unit.unit();
        Unit record(String method, ExecutionOutcome outcome);
    }

    /// Rc6 f3a: receives the offered-load counts of INTERNAL calls entering through [#invoke] and
    /// [#invokeWithContext] (same-node slice-to-slice, topic, scheduled). Calls arriving from another node
    /// are counted at the `InvocationHandler` entry instead, so [#invokeWithReply] never counts here.
    interface CallRecorder {
        CallRecorder NONE = new CallRecorder() {
            @Override
            public Unit arrived(String method) {
                return Unit.unit();
            }

            @Override
            public Unit settled(String method, Settlement settlement) {
                return Unit.unit();
            }
        };

        Unit arrived(String method);
        Unit settled(String method, Settlement settlement);
    }

    AdmittedSliceBridge(SliceBridge delegate, Supplier<InvocationAdmission> admission, ExecutionRecorder recorder) {
        this(delegate, admission, recorder, CallRecorder.NONE);
    }

    AdmittedSliceBridge(SliceBridge delegate, Supplier<InvocationAdmission> admission) {
        this(delegate, admission, ExecutionRecorder.NONE, CallRecorder.NONE);
    }

    /// A refused call is REJECTED (draining); any other failure is FAILED; a value is COMPLETED.
    static Settlement settlementOf(Cause cause) {
        return cause instanceof InvocationAdmission.Error
               ? Settlement.REJECTED
               : Settlement.FAILED;
    }

    @Override
    public Promise<byte[]> invoke(String methodName, byte[] input) {
        return counted(methodName,
                       () -> admission.get()
                                      .execute(() -> recorded(methodName,
                                                              delegate.invoke(methodName, input))));
    }

    /// #2157: a same-node slice-to-slice call made on a caller's behalf; admitted and counted as [#invoke] is.
    @Override
    public Promise<byte[]> invokeAsCaller(String methodName, byte[] input, Option<CallerIdentity> caller) {
        return counted(methodName,
                       () -> admission.get()
                                      .execute(() -> recorded(methodName,
                                                              delegate.invokeAsCaller(methodName, input, caller))));
    }

    @Override
    public Promise<byte[]> invokeWithContext(String methodName, byte[] input, MessageContext context) {
        return counted(methodName,
                       () -> admission.get()
                                      .execute(() -> recorded(methodName,
                                                              delegate.invokeWithContext(methodName, input, context))));
    }

    /// Counts the arrival BEFORE the admission gate runs, then how the call settled.
    private Promise<byte[]> counted(String method, Supplier<Promise<byte[]>> call) {
        calls.arrived(method);

        return call.get()
                   .withResult(result -> countSettled(method, result));
    }

    @Contract
    private void countSettled(String method, Result<byte[]> result) {
        calls.settled(method, result.fold(AdmittedSliceBridge::settlementOf, _ -> Settlement.COMPLETED));
    }

    /// Ordered (`withResult`): whatever the caller chains on this promise runs after the outcome is recorded.
    private Promise<byte[]> recorded(String method, Promise<byte[]> execution) {
        return execution.withResult(result -> recordOutcome(method, result));
    }

    @Contract
    private void recordOutcome(String method, Result<byte[]> result) {
        outcomeOf(result).onPresent(outcome -> recorder.record(method, outcome));
    }

    private static Option<ExecutionOutcome> outcomeOf(Result<byte[]> result) {
        return result.fold(AdmittedSliceBridge::failureOutcome, _ -> Option.some(ExecutionOutcome.SUCCESS));
    }

    private static Option<ExecutionOutcome> failureOutcome(Cause cause) {
        return cause instanceof SliceDefect
               ? Option.some(ExecutionOutcome.DEFECT)
               : Option.none();
    }

    /// QUIC response deadlines bound the reply, not the application execution. Both execution
    /// settlement and reply enqueue must finish before drain can release this single admission.
    /// #2157: `caller` is the identity the invoke message carried; the target method receives it as its explicit
    /// parameter through [SliceBridge#invokeAsCaller].
    Unit invokeWithReply(String method,
                         byte[] input,
                         Option<CallerIdentity> caller,
                         TimeSpan timeout,
                         Consumer<Result<byte[]>> completion) {
        var gate = admission.get();

        return gate.admit()
                   .fold(cause -> refused(cause, completion),
                         _ -> admitted(gate, method, input, caller, timeout, completion));
    }

    private static Unit refused(Cause cause, Consumer<Result<byte[]>> completion) {
        completion.accept(cause.result());

        return Unit.unit();
    }

    private Unit admitted(InvocationAdmission gate,
                          String method,
                          byte[] input,
                          Option<CallerIdentity> caller,
                          TimeSpan timeout,
                          Consumer<Result<byte[]>> completion) {
        var remaining = new AtomicInteger(2);
        var execution = recorded(method,
                                 ObservabilityCells.around(delegate,
                                                           method,
                                                           () -> delegate.invokeAsCaller(method, input, caller)));

        execution.onResultRun(() -> releaseAfterBoth(remaining, gate));
        execution.map(bytes -> bytes)
                 .timeout(timeout)
                 .withResult(completion)
                 .onResultRun(() -> releaseAfterBoth(remaining, gate));

        return Unit.unit();
    }

    @Contract
    private static void releaseAfterBoth(AtomicInteger remaining, InvocationAdmission gate) {
        if (remaining.decrementAndGet() == 0) {
            gate.exit();
        }
    }

    @Override
    public Promise<Unit> start() {
        return delegate.start();
    }

    @Override
    public Promise<Unit> stop() {
        return delegate.stop();
    }

    @Override
    public Promise<byte[]> encode(Object input) {
        return delegate.encode(input);
    }

    @Override
    public Promise<Object> decode(byte[] bytes) {
        return delegate.decode(bytes);
    }

    @Override
    public ClassLoader classLoader() {
        return delegate.classLoader();
    }

    @Override
    public List<String> methodNames() {
        return delegate.methodNames();
    }

    @Override
    public Option<SliceCodec> sliceCodec() {
        return delegate.sliceCodec();
    }

    @Override
    public Option<ObservabilityStrategyCell> observabilityCell(String method) {
        return delegate.observabilityCell(method);
    }

    @Override
    public List<ObservabilityStrategyCell> observabilityCells() {
        return delegate.observabilityCells();
    }
}
