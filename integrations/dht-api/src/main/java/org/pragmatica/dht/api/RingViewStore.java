// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.dht.api.RingViewError.NonQuorumGlobalView;
import org.pragmatica.dht.api.RingViewError.StaleView;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


/// The current view of each ring, and the D-I9 view fence (DHT spec, as amended by A-DHT-1 Q2): a ring's view is accepted
/// strictly in increasing `(authInc, ringEpoch, gcEpoch)` order, and a view of the global ring only with a strict write
/// majority, `2 * cf > rf` (a Q-7 transitional view is checked by the same rule). [#applyView] is the one way a view
/// changes; a stale or non-quorum view accepted here would corrupt placement silently.
public interface RingViewStore {
    /// The view the ring currently has, if any was ever applied.
    Option<RingView> current(RingId ringId);
    /// Make `view` the current view of its ring, or refuse it: [NonQuorumGlobalView] when a global view has no write
    /// majority, [StaleView] when it is not above the ring's current view. Applies to one ring are linearizable: each takes
    /// effect at one compare-and-set on that ring, so of several appliers racing with the same next view exactly one is
    /// accepted. Rings never order against each other.
    Result<RingView> applyView(RingView view);

    static RingViewStore ringViewStore() {
        return ringViewStore(new ConcurrentHashMap<>());
    }

    /// The store over `views`, which must start empty or hold only views that were accepted by this rule.
    static RingViewStore ringViewStore(ConcurrentMap<RingId, RingView> views) {
        return new ringViewStore(views);
    }

    record ringViewStore(ConcurrentMap<RingId, RingView> views) implements RingViewStore {
        /// D-I9 order; equal to the model's guard (DhtDataPlane.tla: ring version higher, or equal with a higher gcStamp).
        private static final Comparator<RingView> VIEW_ORDER = Comparator.comparing(RingView::version).thenComparingLong(RingView::gcEpoch);

        @Override
        public Option<RingView> current(RingId ringId) {
            return option(views.get(ringId));
        }

        @Override
        public Result<RingView> applyView(RingView view) {
            return hasWriteMajority(view)
                   ? install(view)
                   : nonQuorum(view).result();
        }

        private Result<RingView> install(RingView view) {
            return current(view.ringId()).fold(() -> claimFirst(view), current -> replace(current, view));
        }

        private Result<RingView> claimFirst(RingView view) {
            return option(views.putIfAbsent(view.ringId(), view)).isEmpty()
                   ? success(view)
                   : install(view);
        }

        private Result<RingView> replace(RingView current, RingView view) {
            return supersedes(view, current)
                   ? compareAndSet(current, view)
                   : stale(current, view).result();
        }

        /// A lost compare-and-set means another view was installed after `current` was read: judge `view` again against it.
        private Result<RingView> compareAndSet(RingView current, RingView view) {
            return views.replace(view.ringId(), current, view)
                   ? success(view)
                   : install(view);
        }

        private static boolean hasWriteMajority(RingView view) {
            return ! (view.ringId() instanceof Global) || 2L * view.cf() > view.rf();
        }

        private static boolean supersedes(RingView offered, RingView current) {
            return VIEW_ORDER.compare(offered, current) > 0;
        }

        private static NonQuorumGlobalView nonQuorum(RingView view) {
            return NonQuorumGlobalView.nonQuorumGlobalView(view.rf(), view.cf());
        }

        private static StaleView stale(RingView current, RingView offered) {
            return StaleView.staleView(offered.ringId(), current, offered);
        }
    }
}
