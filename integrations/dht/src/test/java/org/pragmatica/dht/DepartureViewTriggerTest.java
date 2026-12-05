// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;
import org.pragmatica.dht.DHTRebalancerTest.Reply;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.testing.PollUntil;

import java.lang.ref.WeakReference;
import java.time.Duration;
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
/// The connection of the holder to the run is the run's own: it subscribes to its [DrainViewSource] when it starts and cancels when it
/// resolves (a guess at the mechanism, marked: the memo fixes the trigger, not its wiring). Mutation named by the memo: trigger on
/// revision -> `reconcile_afterARevisionBumpWithEqualContent_...` red.
class DepartureViewTriggerTest {
    private static final DHTConfig RF1 = new DHTConfig(1, 1, 1, DHTConfig.DEFAULT_TIMEOUT);
    private static final long TOKEN = 7L;
    private static final int SETTLE_MS = 300;

    /// R4, r3:193-195: offer a view with a higher revision and equal content; no re-plan.
    @Test
    @Timeout(20)
    void reconcile_afterARevisionBumpWithEqualContent_doesNotRun() {
        var holder = holding(view(0, List.of(entry(LOCAL, true)), List.of()));
        var counts = new Counts();

        runWhileOffering(holder, view(1, List.of(entry(LOCAL, true)), List.of()), counts);

        assertThat(counts.polled.get().met()).as("equal content at revision 1: the run's reconcile count stays at " + counts.before.get()).isFalse();
    }

    /// R5, r3:193-195: a content change re-plans once, and the next send carries the new L (a node now plannedGone is in `leaving`).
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

    /// The subscription ends with the run (r3:193-195, a guess at the mechanism): the holder outlives the push, so a listener left on it
    /// would keep the resolved run reachable. A closed run re-plans nothing, so retention is the only effect the subscription has after
    /// the run, and it is what this test reads.
    @Test
    @Timeout(20)
    void resolvedRun_isNotRetainedByTheHolderItOutlives() {
        var holder = holding(view(0, List.of(entry(LOCAL, true)), List.of()));
        var run = new WeakReference<>(resolvedRunOver(holder));

        var polled = PollUntil.pollUntil(() -> collected(run), Boolean::booleanValue, Duration.ofSeconds(5));

        assertThat(polled.met()).as("the resolved run is collectable while its holder lives: the content subscription ended").isTrue();
        assertThat(holder.current()).as("the holder is still in use").isNotNull();
    }

    private static DeparturePushRun resolvedRunOver(DrainViewHolder holder) {
        var ring = fiveNodeRing();
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, RF1);
        var network = ScriptedNetwork.scripted((_, _) -> Reply.DROP);

        node.putLocal(soleKey(ring, "tr-resolved"), value("payload")).await();

        return DepartureViewRuns.direct(node, network, 400, 100, holder, tokens(PEER_A, TOKEN), new AtomicReference<>(), _ -> {}).run();
    }

    private static boolean collected(WeakReference<DeparturePushRun> run) {
        System.gc();
        return run.get() == null;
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
        DepartureViewRuns.direct(node, network, 900, 100, holder, tokens(PEER_A, TOKEN), handle, _ -> {});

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
