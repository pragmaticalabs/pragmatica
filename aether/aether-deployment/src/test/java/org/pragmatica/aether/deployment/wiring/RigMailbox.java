// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.lang.Contract;
import org.pragmatica.testing.PollUntil;


/// What the rigs see of their interpreter's mailbox: every item as the consumer takes it and after it is handled, and the wait behind `settle()`.
/// Production has no seam for that, hence the reflective write; it has to happen before `start()` creates the consumer thread.
///
/// A barrier in the mailbox alone does not mean the FSM is at rest (#4655): a step enqueues inputs of its own (`Reconcile`, `Flush`), which land
/// behind a barrier that was already queued, and the outcome of an answered submission is delivered by another thread. So a barrier counts only if,
/// at the moment the consumer finished it, no outcome was still on its way and nothing was queued behind it; otherwise another one is sent. The two are read
/// in that order: a hand-over enqueues its outcome before it stops counting as on its way, so the depth read afterwards sees it.
final class RigMailbox {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Duration INTERVAL = Duration.ofMillis(1);

    private final FsmMailbox<?> mailbox;
    private final BooleanSupplier nothingOnItsWay;
    private final Set<Object> barriers = ConcurrentHashMap.newKeySet();
    private final Map<Object, Boolean> atRest = new ConcurrentHashMap<>();

    private RigMailbox(FsmMailbox<?> mailbox, BooleanSupplier nothingOnItsWay) {
        this.mailbox = mailbox;
        this.nothingOnItsWay = nothingOnItsWay;
    }

    /// `taken` and `handled` run on the consumer thread around each item, with the FSM input it carries (the item itself if it carries none).
    /// `nothingOnItsWay` answers whether every outcome owed to the FSM has been handled.
    @SuppressWarnings("unchecked")
    static RigMailbox rigMailbox(FsmRuntime<?, ?, ?> interpreter,
                                 Consumer<Object> taken,
                                 Consumer<Object> handled,
                                 BooleanSupplier nothingOnItsWay) {
        try {
            var mailboxField = FsmRuntime.class.getDeclaredField("mailbox");
            var handlerField = FsmMailbox.class.getDeclaredField("handler");

            mailboxField.setAccessible(true);
            handlerField.setAccessible(true);
            var mailbox = (FsmMailbox<?>) mailboxField.get(interpreter);
            var handler = (Consumer<Object>) handlerField.get(mailbox);
            var rigMailbox = new RigMailbox(mailbox, nothingOnItsWay);
            Consumer<Object> wrapped = item -> rigMailbox.handle(inputOf(item),
                                                                 () -> handler.accept(item),
                                                                 taken,
                                                                 handled);

            handlerField.set(mailbox, wrapped);

            return rigMailbox;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("the rig cannot reach the mailbox handler", e);
        }
    }

    private static Object inputOf(Object item) {
        return switch (item) {
            case FsmItem.Input<?, ?> input -> input.input();
            case FsmItem.Kv<?, ?> kv -> kv.input();
            default -> item;
        };
    }

    @Contract
    private void handle(Object input, Runnable handler, Consumer<Object> taken, Consumer<Object> handled) {
        taken.accept(input);
        handler.run();
        handled.accept(input);
        if (barriers.remove(input)) {
            atRest.put(input,
                       nothingOnItsWay.getAsBoolean() && mailbox.depth() == 0);
        }
    }

    /// Marks `input`, which the caller is about to deliver, as a barrier.
    @Contract
    void barrier(Object input) {
        barriers.add(input);
    }

    /// Waits until the consumer has finished the barrier `input`.
    @Contract
    void awaitBarrier(Object input) {
        await("the consumer finished " + input, () -> atRest.containsKey(input));
    }

    /// Waits until a barrier delivered by `deliverBarrier`, which returns the input it delivered, finds the FSM at rest.
    @Contract
    void settle(Supplier<Object> deliverBarrier) {
        await("the mailbox is empty and every answered submission's outcome is handled",
              () -> restsAt(deliverBarrier.get()));
    }

    private boolean restsAt(Object input) {
        awaitBarrier(input);

        return atRest.remove(input);
    }

    @Contract
    static void await(String what, BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, Boolean.TRUE::equals, WAIT, INTERVAL).assertMet(what);
    }
}
