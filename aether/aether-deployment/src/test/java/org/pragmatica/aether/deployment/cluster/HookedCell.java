// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.lang.Contract;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/// The interleaving instrument of the tenure tests (#3413, G21): a [ActivationTenure.TenureCell] that fires a tenure change ONCE, at the read
/// point of the tenure itself, so any pair of reads of one decision, in one method or across a call chain, can be interleaved with a
/// `deactivate` + `activate`.
///
/// The hook is armed with the names of the manager methods it is aimed at ([ClusterTopologyManagerRecord] methods, a lambda counting as the method
/// that declares it) and runs on the first read made INSIDE one of them (the nearest such method on the reader's stack):
/// - [When#AFTER]: right after the read returned its value to the reader, the gap between a guard and the act it guards;
/// - [When#BEFORE]: right before the read, the gap between the write that began the tenure (or the statement before the read) and the read.
///
/// The hook runs on the reader's own thread, inside the reader's frames, so it interleaves exactly where the read is. It is disarmed before it
/// runs: the `deactivate` and `activate` it calls read this cell too and cannot fire it again. A hook set with [#hold] stays armed and stops every reader.
final class HookedCell implements ActivationTenure.TenureCell {
    enum When {
        BEFORE,
        AFTER
    }

    /// Whose reads can fire the hook: any thread's, or only the thread that armed it. A chain driven synchronously from the arming thread ([Scope#ARMING_THREAD])
    /// must not have its hook fired by the read of another chain on a timer thread (a retry of an earlier reap, #4054).
    enum Scope {
        ANY_THREAD,
        ARMING_THREAD
    }

    private record Trigger(Set<String> methods, When when, Runnable hook, Scope scope, Thread armedBy, boolean standing) {
        boolean admits(Thread reader) {
            return scope == Scope.ANY_THREAD || armedBy == reader;
        }
    }

    private static final String MANAGER = ClusterTopologyManagerRecord.class.getName();
    private static final Pattern LAMBDA = Pattern.compile("lambda\\$(.+)\\$\\d+");

    private final AtomicLong value = new AtomicLong();
    private final AtomicReference<Trigger> armed = new AtomicReference<>();
    private final AtomicBoolean fired = new AtomicBoolean();
    private final AtomicReference<Thread> firedBy = new AtomicReference<>();

    static HookedCell hookedCell() {
        return new HookedCell();
    }

    /// Arms the one-shot hook: it runs on the first read made inside any of `methods`, by any thread.
    void arm(When when, Runnable hook, String... methods) {
        arm(Scope.ANY_THREAD, when, hook, methods);
    }

    /// Arms the one-shot hook for `scope`: with [Scope#ARMING_THREAD] only reads by the thread that armed it can fire it.
    void arm(Scope scope, When when, Runnable hook, String... methods) {
        fired.set(false);
        firedBy.set(null);
        armed.set(new Trigger(Set.of(methods), when, hook, scope, Thread.currentThread(), false));
    }

    /// Runs `hook` before EVERY read made inside any of `methods`, by any thread, until something else is armed. A hold needs this: a one-shot hook that re-arms
    /// itself leaves a gap in which a second reader passes unheld (#4363). The hook must not read this cell inside one of `methods`.
    @Contract
    void hold(Runnable hook, String... methods) {
        fired.set(false);
        firedBy.set(null);
        armed.set(new Trigger(Set.of(methods), When.BEFORE, hook, Scope.ANY_THREAD, Thread.currentThread(), true));
    }

    boolean fired() {
        return fired.get();
    }

    /// Whether the hook ran on `thread`: the read it interleaved was made by that thread's own chain.
    boolean firedOn(Thread thread) {
        return firedBy.get() == thread;
    }

    @Override
    public long get() {
        var trigger = armed.get();
        var due = trigger != null && trigger.admits(Thread.currentThread()) && trigger.methods().contains(nearestManagerMethod());

        if (due && trigger.when() == When.BEFORE) {
            fire(trigger);
        }

        var read = value.get();

        if (due && trigger.when() == When.AFTER) {
            fire(trigger);
        }

        return read;
    }

    @Contract
    @Override
    public void set(long next) {
        value.set(next);
    }

    @Contract
    private void fire(Trigger trigger) {
        if (trigger.standing() || armed.compareAndSet(trigger, null)) {
            firedBy.set(Thread.currentThread());
            fired.set(true);
            trigger.hook().run();
        }
    }

    /// The method of the manager nearest to the read on the stack; a lambda is the method that declares it. Empty when no manager frame is on it.
    private static String nearestManagerMethod() {
        return StackWalker.getInstance()
                          .walk(frames -> frames.filter(frame -> frame.getClassName().equals(MANAGER))
                                                .map(frame -> declaring(frame.getMethodName()))
                                                .findFirst()
                                                .orElse(""));
    }

    private static String declaring(String frameMethod) {
        var matcher = LAMBDA.matcher(frameMethod);

        return matcher.matches() ? declaring(matcher.group(1)) : frameMethod;
    }
}
