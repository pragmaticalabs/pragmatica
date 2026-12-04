// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.testing.PollUntil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancerTest.LOCAL;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_A;
import static org.pragmatica.dht.DHTRebalancerTest.PEER_B;
import static org.pragmatica.dht.DHTRebalancerTest.value;
import static org.pragmatica.dht.DepartureDirectRuns.fiveNodeRing;
import static org.pragmatica.dht.DepartureDirectRuns.soleKey;
import static org.pragmatica.dht.DepartureViewRuns.completed;
import static org.pragmatica.dht.DepartureViewRuns.entry;
import static org.pragmatica.dht.DepartureViewRuns.holding;
import static org.pragmatica.dht.DepartureViewRuns.tokens;
import static org.pragmatica.dht.DepartureViewRuns.view;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #3413 P12b lane A, the fifth reconcile trigger (r3:193-195, R2-F7): the held view re-plans a run only when its `queue` or `ends`
/// changed, never on a bare revision bump. The holder half (`offer` reports a content change only) is `DrainViewHolderTest`'s; this is
/// the run's half.
///
/// The pairs: the tripwire is [#today_theRunHoldsNoViewAndTheHolderHasNoSubscriber]; lane B enables the two real tests, deletes the
/// tripwire and fills [#subscribe], the one place that connects a holder to a run (a guess at the mechanism, marked: the memo
/// fixes the trigger, not its wiring). Mutation named by the memo: trigger on revision -> `reconcile_afterARevisionBumpWithEqualContent_...` red.
class DepartureViewTriggerTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long TOKEN = 7L;
    private static final int SETTLE_MS = 300;

    /// TRIPWIRE for R4, R5: today no run member takes or holds a drain view, and the holder has no way to tell a run of a change. When
    /// this goes red (a `DrainView` or `DrainViewSource` parameter or field appeared on `DeparturePushRun`), enable both real tests below,
    /// delete this one and implement [#subscribe].
    @Test
    void today_theRunHoldsNoViewAndTheHolderHasNoSubscriber() {
        var mentionsAView = Arrays.stream(DeparturePushRun.class.getDeclaredFields())
                                  .map(Field::getType)
                                  .anyMatch(DepartureViewTriggerTest::isViewType);
        var holderHasSubscription = Arrays.stream(DrainViewHolder.class.getDeclaredMethods())
                                          .filter(method -> Modifier.isPublic(method.getModifiers()))
                                          .map(Method::getName)
                                          .anyMatch(name -> !name.equals("offer") && !name.equals("current") && !name.equals("drainViewHolder"));

        assertThat(mentionsAView).as("lane B: DeparturePushRun holds the view source; enable R4, R5").isFalse();
        assertThat(holderHasSubscription).as("lane B: the holder (or the rebalancer) carries a content-change subscription; enable R4, R5").isFalse();
    }

    /// R4, r3:193-195: offer a view with a higher revision and equal content; no re-plan.
    @Disabled("P12b lane B: enable once the run is fed by a DrainViewSource and the holder's content change reaches it (r3:193-195)")
    @Test
    @Timeout(20)
    void reconcile_afterARevisionBumpWithEqualContent_doesNotRun() {
        var holder = holding(view(0, List.of(entry(LOCAL, true)), List.of()));
        var counts = new Counts();

        runWhileOffering(holder, view(1, List.of(entry(LOCAL, true)), List.of()), counts);

        assertThat(counts.polled.get().met()).as("equal content at revision 1: the run's reconcile count stays at " + counts.before.get()).isFalse();
    }

    /// R5, r3:193-195: a content change re-plans once, and the next send carries the new L (a node now plannedGone is in `leaving`).
    @Disabled("P12b lane B: enable once the run is fed by a DrainViewSource and the holder's content change reaches it (r3:193-195)")
    @Test
    @Timeout(20)
    void reconcile_afterAContentChange_runsOnce_andTheNextSendCarriesTheNewLeavingSet() {
        var holder = holding(view(0, List.of(entry(LOCAL, true), entry(PEER_B, false)), List.of()));
        var counts = new Counts();

        var network = runWhileOffering(holder,
                                       view(1, List.of(entry(LOCAL, true), entry(PEER_B, false)), List.of(completed(PEER_A, TOKEN))),
                                       counts);

        assertThat(counts.polled.get().met()).as("a content change re-plans the run").isTrue();
        assertThat(counts.polled.get().finalValue()).as("one content change, one reconcile").isEqualTo(counts.before.get() + 1);
        assertThat(network.sends().subList(counts.sendsAtOffer.get(), network.sends().size()))
            .as("a send after the change").isNotEmpty()
            .anyMatch(sent -> sent.response().leaving().contains(PEER_A));
    }

    private static boolean isViewType(Class<?> type) {
        return type == DrainView.class || type == DrainViewSource.class;
    }

    /// The one connection of a holder to a run: lane B writes what production does here (the holder's content change reaching the run).
    private static void subscribe(DrainViewHolder holder, DeparturePushRun run) {
        throw new AssertionError("P12b lane B: no content-change path from the DrainViewHolder to a run exists; connect them here as"
                                 + " production does (r3:193-195)");
    }

    private static final class Counts {
        final AtomicInteger before = new AtomicInteger();
        final AtomicReference<PollUntil.Report<Integer>> polled = new AtomicReference<>();
        final AtomicInteger sendsAtOffer = new AtomicInteger();
    }

    /// A run over `holder` whose one target never answers (so the run lives and resends); at the silent target's second send `next` is
    /// offered and the run's reconcile count is read right before and `SETTLE_MS` after.
    private static ScriptedNetwork runWhileOffering(DrainViewHolder holder, DrainView next, Counts counts) {
        var ring = fiveNodeRing();
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);
        var handle = new AtomicReference<DeparturePushRun>();
        var sends = new AtomicInteger();
        var networkRef = new AtomicReference<ScriptedNetwork>();
        var network = ScriptedNetwork.scripted((_, _) -> offerAtSecondSend(holder, next, handle, networkRef, sends, counts));

        networkRef.set(network);

        node.putLocal(soleKey(ring, "tr-silent"), value("payload")).await();
        DepartureViewRuns.direct(node, network, 900, 100, holder, tokens(PEER_A, TOKEN), handle, run -> subscribe(holder, run));

        return network;
    }

    private static Reply offerAtSecondSend(DrainViewHolder holder,
                                           DrainView next,
                                           AtomicReference<DeparturePushRun> handle,
                                           AtomicReference<ScriptedNetwork> network,
                                           AtomicInteger sends,
                                           Counts counts) {
        if (sends.getAndIncrement() == 1) {
            counts.before.set(handle.get().reconciles());
            counts.sendsAtOffer.set(network.get().sends().size());
            holder.offer(next);
            counts.polled.set(PollUntil.pollUntil(() -> handle.get().reconciles(),
                                                  reconciles -> reconciles > counts.before.get(),
                                                  Duration.ofMillis(SETTLE_MS)));
        }

        return Reply.DROP;
    }
}
