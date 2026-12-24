// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.observability;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics.DropSite;
import org.pragmatica.messaging.StreamType;

import static org.assertj.core.api.Assertions.assertThat;

/// #3154: refusals per lane and post-`Sent` drops per lane and site are readable in the Prometheus scrape, each under its own
/// labels, and read 0 before the first event. The values come from the real [QuicTransportMetrics#snapshot]; every series gets
/// a different count, so a swapped or constant label goes red. Series names and labels are spelled out: they are an interface.
/// (The Prometheus client drops the `_total` suffix from a gauge's name.)
class TransportLossGaugesTest {
    private static final List<String> LANES = List.of("CONSENSUS", "KV", "METRICS", "INVOKE", "FORWARD", "DHT", "CONTROL", "SYNC");
    private static final List<String> SITES = List.of("drain", "pendingLaneWrite", "retryGaveUp", "writeFailed", "offlineOldest",
                                                      "laneOpenOldest", "replacedConnection", "backstopEviction", "removedAtRetry");

    private final QuicTransportMetrics metrics = QuicTransportMetrics.quicTransportMetrics();
    private final ObservabilityRegistry registry = ObservabilityRegistry.prometheus();

    @BeforeEach
    void register() {
        registry.registerTransportMetrics(metrics::snapshot);
    }

    @Test
    void scrape_carriesTheRefusalsOfEveryLane_zeroBeforeTheFirst() {
        assertThat(series("quic_refused{")).containsExactlyInAnyOrderElementsOf(refusalLines(false));

        for (var lane : StreamType.values()) {
            IntStream.rangeClosed(0, lane.ordinal()).forEach(_ -> metrics.onRefused(lane));
        }

        assertThat(series("quic_refused{")).containsExactlyInAnyOrderElementsOf(refusalLines(true));
    }

    @Test
    void scrape_carriesTheDropsOfEveryLaneAndSite_zeroBeforeTheFirst() {
        assertThat(series("quic_dropped_after_sent{")).containsExactlyInAnyOrderElementsOf(dropLines(false));

        for (var lane : StreamType.values()) {
            for (var site : DropSite.values()) {
                metrics.onDroppedAfterSent(lane, site, 100L * (lane.ordinal() + 1) + site.ordinal());
            }
        }

        assertThat(series("quic_dropped_after_sent{")).containsExactlyInAnyOrderElementsOf(dropLines(true));
    }

    private static List<String> refusalLines(boolean recorded) {
        return IntStream.range(0, LANES.size())
                        .mapToObj(lane -> "quic_refused{lane=\"" + LANES.get(lane) + "\"} " + (recorded ? lane + 1.0 : 0.0))
                        .toList();
    }

    private static List<String> dropLines(boolean recorded) {
        return IntStream.range(0, LANES.size())
                        .boxed()
                        .flatMap(lane -> IntStream.range(0, SITES.size())
                                                  .mapToObj(site -> "quic_dropped_after_sent{lane=\"" + LANES.get(lane) + "\",site=\"" + SITES.get(site)
                                                                    + "\"} " + (recorded ? 100.0 * (lane + 1) + site : 0.0)))
                        .toList();
    }

    private List<String> series(String prefix) {
        return registry.scrape().lines().filter(line -> line.startsWith(prefix)).toList();
    }
}
