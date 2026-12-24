// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.RateLimiter;
import org.pragmatica.lang.utils.TimeSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The log line for a forwarded management request whose API key this node refuses although the sending node accepted it.
/// The client sees a plain 401, so the line says what to check here: the key's entry in this node's configuration file.
/// It names the sending node and the request id, never the key; the sending node's audit log names the key id for that
/// request id. At most one line per sending node per [#PERIOD], with the number of refusals left out since the last one.
record ForwardedKeyRefusals(TimeSource timeSource, Map<NodeId, Sender> senders) {
    private static final Logger log = LoggerFactory.getLogger(ForwardedKeyRefusals.class);
    static final TimeSpan PERIOD = TimeSpan.timeSpan(1).minutes();

    record Sender(RateLimiter limiter, AtomicLong leftOut) {
        private static Sender sender(TimeSource timeSource) {
            // Constant configuration: always representable, so the limiter's refusal cannot occur.
            return new Sender(RateLimiter.builder().rate(1).period(PERIOD).timeSource(timeSource).unwrap(),
                              new AtomicLong());
        }
    }

    static ForwardedKeyRefusals forwardedKeyRefusals(TimeSource timeSource) {
        return new ForwardedKeyRefusals(timeSource, new ConcurrentHashMap<>());
    }

    @Contract
    void report(Cause cause, NodeId sender, String requestId) {
        if (SecurityError.INVALID_API_KEY.equals(cause)) {
            reportUnknownKey(senders.computeIfAbsent(sender, _ -> Sender.sender(timeSource)),
                             sender,
                             requestId);
        }
    }

    @Contract
    void forget(NodeId sender) {
        senders.remove(sender);
    }

    @Contract
    private static void reportUnknownKey(Sender state, NodeId sender, String requestId) {
        if (!state.limiter().tryAcquire()) {
            state.leftOut().incrementAndGet();

            return;
        }

        log.warn("Refused the API key of request {} forwarded by node {}, which accepted it: is the key in this node's "
                + "configuration file? A key declared under [app-http.api-keys] must be in the configuration file of every "
                + "node. {} more refused from that node since the last such line.",
                 requestId,
                 sender.id(),
                 state.leftOut().getAndSet(0));
    }
}
