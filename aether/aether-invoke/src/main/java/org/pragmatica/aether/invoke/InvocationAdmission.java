// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.Consumer;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Unit;


/// Admission and lifetime accounting for actual local execution, shared by remote and local calls.
public interface InvocationAdmission {
    enum Error implements Cause {
        DRAINING("Node is draining and cannot accept new execution"),
        /// The node's serving gate is closed: it has seen no majority quorum heartbeat within the quorum timeout. Reversible:
        /// after the next majority heartbeat, a consensus read of the node's own record reopens it while the node is a voter.
        QUORUM_UNAVAILABLE("Node has no current quorum and refuses new execution until it hears a majority again, has read its own record and is a voter");
        private final String message;
        Error(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    boolean tryEnter();

    /// Enter, or name the refusal. Entering takes the same accounting as [#tryEnter]; a refusal takes none.
    default Result<Unit> admit() {
        return tryEnter()
               ? Result.unitResult()
               : Error.DRAINING.result();
    }

    /// Account for execution settlement, independently of a caller's response deadline.
    default <T> Promise<T> execute(Supplier<Promise<T>> execution) {
        return execute(execution,
                       _ -> {});
    }

    /// Emit exactly one result, including admission refusal, before releasing execution accounting.
    default <T> Promise<T> execute(Supplier<Promise<T>> execution, Consumer<Result<T>> completion) {
        return admit().fold(cause -> refused(cause, completion), _ -> admitted(execution, completion));
    }

    private static <T> Promise<T> refused(Cause cause, Consumer<Result<T>> completion) {
        var refused = cause.<T> result();

        completion.accept(refused);

        return refused.async();
    }

    private <T> Promise<T> admitted(Supplier<Promise<T>> execution, Consumer<Result<T>> completion) {
        var response = Promise.<T> promise();

        execution.get().withResult(completion).withResult(response::resolve).onResultRun(this::exit);

        return response;
    }

    @Contract
    void exit();

    /// Independent admission conditions compose with the lifetime counter; they never reopen
    /// a tracker already closed by drain. Calls admitted before closure retain their accounting.
    static InvocationAdmission gated(InvocationAdmission delegate, BooleanSupplier isCurrent) {
        return gated(delegate, isCurrent, Error.DRAINING);
    }

    /// As [#gated(InvocationAdmission, BooleanSupplier)], answering `refusal` when `isCurrent` is false. The condition is read
    /// first, so a closed condition takes no accounting from `delegate`; the delegate's own refusal passes through unchanged.
    static InvocationAdmission gated(InvocationAdmission delegate, BooleanSupplier isCurrent, Cause refusal) {
        record gated(InvocationAdmission delegate, BooleanSupplier isCurrent, Cause refusal) implements InvocationAdmission {
            @Override
            public boolean tryEnter() {
                return admit().isSuccess();
            }

            @Override
            public Result<Unit> admit() {
                return isCurrent.getAsBoolean()
                       ? delegate.admit()
                       : refusal.result();
            }

            @Override
            @Contract
            public void exit() {
                delegate.exit();
            }
        }

        return new gated(delegate, isCurrent, refusal);
    }

    static InvocationAdmission open() {
        record open() implements InvocationAdmission {
            @Override
            public boolean tryEnter() {
                return true;
            }

            @Override
            @Contract
            public void exit() {}
        }

        return new open();
    }
}
