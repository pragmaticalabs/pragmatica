// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.DrainViewSource;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.dht.DHTRebalancerTest.ScriptedNetwork;
import org.pragmatica.dht.DepartureDirectRuns.Direct;
import org.pragmatica.lang.Option;

import java.lang.reflect.Proxy;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/// #3413 P12b: the direct-run fixture of the view-fed push (r3:177, :193-217) and the builders of the ledger views the tests offer.
/// The run is built by [DepartureDirectRuns#direct] through the `departurePushRun` factory that takes a [DrainViewSource].
final class DepartureViewRuns {
    private DepartureViewRuns() {}

    /// As [DepartureDirectRuns#direct], over the held `view`; `tokens` answers `BootTokens.tokenOf` for `plannedGone`. `beforeRun`
    /// sees the built run before it starts.
    static Direct direct(DHTNode node,
                         ScriptedNetwork network,
                         long windowMs,
                         long resendMs,
                         DrainViewSource view,
                         BootTokens tokens,
                         AtomicReference<DeparturePushRun> handle,
                         Consumer<DeparturePushRun> beforeRun) {
        return DepartureDirectRuns.direct(node, network, windowMs, resendMs, view, tokens, handle, () -> false, beforeRun);
    }

    /// A holder with an empty queue and no ends: nobody is draining but the pusher itself.
    static DrainViewHolder noDrains() {
        return DrainViewHolder.drainViewHolder();
    }

    /// A token registry that knows no peer (`tokenOf` is 0, which compares UNKNOWN): every COMPLETED end reads plannedGone.
    static BootTokens noTokens() {
        return BootTokens.bootTokens(0L);
    }

    /// A token registry that knows no peer and runs `atRead` at each `tokenOf`: the run asks it while it computes L, right after its ring
    /// snapshot, so a test can change the ring at that point. Only `tokenOf` is implemented.
    static BootTokens tokensReadBy(Runnable atRead) {
        return (BootTokens) Proxy.newProxyInstance(BootTokens.class.getClassLoader(),
                                                   new Class<?>[]{BootTokens.class},
                                                   (_, method, _) -> answer(method.getName(), atRead));
    }

    private static Object answer(String method, Runnable atRead) {
        if ("tokenOf".equals(method)) {
            atRead.run();
            return 0L;
        }
        return null;
    }

    /// The ledger view of a legacy node set (the tests written before the push read the view): the first node in id order is the
    /// delivered head, every other node is a COMPLETED end whose token is unknown, so `L = self + leaving` as the set said. A view
    /// holds one delivered drain at a time (INV-L1); the others are nodes that already completed, which is what a co-departing node
    /// is to a node pushing after it.
    static DrainViewHolder viewOf(Set<NodeId> leaving) {
        return holding(legacyView(0L, leaving));
    }

    /// A holder whose held set the test changes while the run lives: each [SetView#set] offers a view of the new set at the next
    /// revision, so the run sees a content change (its fifth reconcile trigger), as a ledger change reaches a node.
    static final class SetView {
        private final DrainViewHolder holder = DrainViewHolder.drainViewHolder();
        private final AtomicLong revision = new AtomicLong();
        private final AtomicReference<Set<NodeId>> held = new AtomicReference<>(Set.of());

        private SetView(Set<NodeId> initial) {
            set(initial);
        }

        static SetView setView(Set<NodeId> initial) {
            return new SetView(initial);
        }

        DrainViewHolder holder() {
            return holder;
        }

        /// Replace the held set; the previous one is returned (as an `AtomicReference#getAndSet` does).
        Set<NodeId> set(Set<NodeId> leaving) {
            var previous = held.getAndSet(leaving);

            holder.offer(legacyView(revision.incrementAndGet(), leaving));

            return previous;
        }
    }

    private static DrainView legacyView(long revision, Set<NodeId> leaving) {
        var ordered = leaving.stream().sorted(Comparator.comparing(NodeId::id)).toList();
        var head = ordered.stream().limit(1).map(target -> entry(target, true)).toList();
        var ended = ordered.stream().skip(1).map(target -> completed(target, 0L)).toList();

        return view(revision, head, ended);
    }

    /// A holder already holding `view`.
    static DrainViewHolder holding(DrainView view) {
        var holder = DrainViewHolder.drainViewHolder();

        holder.offer(view);

        return holder;
    }

    /// A queue entry of `target`; started iff it is the head the drain authorized.
    static OpenDrain entry(NodeId target, boolean started) {
        return OpenDrain.openDrain(target, acceptId(target), 0L, Origin.OPERATOR, started, Option.none(), 0L);
    }

    /// A COMPLETED end of `target` carrying the process `token` it ended under.
    static DrainEnd completed(NodeId target, long token) {
        return DrainEnd.drainEnd(target, acceptId(target), token, EndCause.COMPLETED, true, 0L);
    }

    static DrainView view(long revision, List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainView.drainView(revision, queue, ends);
    }

    /// Tokens as the node's registry holds them: `peer` was admitted under `token`.
    static BootTokens tokens(NodeId peer, long token) {
        var tokens = BootTokens.bootTokens(1L);

        tokens.admit(peer, token);

        return tokens;
    }

    private static AcceptId acceptId(NodeId target) {
        return AcceptId.acceptId(UUID.nameUUIDFromBytes(target.id().getBytes()));
    }
}
