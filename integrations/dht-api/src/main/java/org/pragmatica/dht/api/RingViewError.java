// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.utils.Causes;


/// Why [RingViewStore#applyView] refused a view (DHT spec D-I9). Neither is retryable as is: the same view is refused
/// again until the authority publishes a newer one.
public sealed interface RingViewError extends Cause {
    /// The offered view is not above the ring's current view in `(authInc, ringEpoch, gcEpoch)` order: an equal view is a
    /// replay, a lower one is stale.
    record StaleView(RingId ringId, RingView current, RingView offered, String message) implements RingViewError {
        public static final Fn3<StaleView, RingId, RingView, RingView> FACTORY = Causes.forThreeValues("View for ring %s is not newer than the current one: current %s, offered %s",
                                                                                                       StaleView::new);

        public static StaleView staleView(RingId ringId, RingView current, RingView offered) {
            return FACTORY.apply(ringId, current, offered);
        }
    }

    /// A view of the global ring whose write quorum is not a strict majority of its replicas (`2 * cf <= rf`).
    record NonQuorumGlobalView(int rf, int cf, String message) implements RingViewError {
        public static final Fn2<NonQuorumGlobalView, Integer, Integer> FACTORY = Causes.forTwoValues("Global ring view with rf=%s and cf=%s has no write majority (2 * cf <= rf)",
                                                                                                     NonQuorumGlobalView::new);

        public static NonQuorumGlobalView nonQuorumGlobalView(int rf, int cf) {
            return FACTORY.apply(rf, cf);
        }
    }
}
