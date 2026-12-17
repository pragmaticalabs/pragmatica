// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The current view of each ring. STUB: accepts every view (red-first commit; the D-I9 fence lands next).
public interface RingViewStore {
    /// The view the ring currently has, if any was ever applied.
    Option<RingView> current(RingId ringId);
    /// Make `view` the current view of its ring.
    Result<RingView> applyView(RingView view);

    static RingViewStore ringViewStore() {
        return ringViewStore(new ConcurrentHashMap<>());
    }

    static RingViewStore ringViewStore(ConcurrentMap<RingId, RingView> views) {
        return new ringViewStore(views);
    }

    record ringViewStore(ConcurrentMap<RingId, RingView> views) implements RingViewStore {
        @Override
        public Option<RingView> current(RingId ringId) {
            return Option.option(views.get(ringId));
        }

        @Override
        public Result<RingView> applyView(RingView view) {
            return Result.success(view).onSuccess(applied -> views.put(applied.ringId(), applied));
        }
    }
}
