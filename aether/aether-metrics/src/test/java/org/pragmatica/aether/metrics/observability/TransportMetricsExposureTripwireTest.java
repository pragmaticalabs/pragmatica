// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.observability;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics;

import io.micrometer.core.instrument.Meter;

import static org.assertj.core.api.Assertions.assertThat;


/// D-05: every counter of `QuicTransportMetrics.snapshot()`, and the `boot_token_refusals_total` that
/// `QuicClusterNetwork.transportMetrics()` adds, is registered on the Prometheus surface, so an alert can see it.
///
/// Level: the registry class itself. The produced key set is read from the real `QuicTransportMetrics`, so a counter
/// added later without a registration turns the real assertion red rather than going unnoticed.
class TransportMetricsExposureTripwireTest {
    /// Added by `QuicClusterNetwork.transportMetrics()` on top of the snapshot (terminal-removal admissions refused).
    private static final String BOOT_TOKEN_REFUSALS = "boot_token_refusals_total";

    /// One name per counter family: the lane and site suffix of a #3154 key is a tag on the Prometheus side.
    private static Set<String> producedKeys() {
        var keys = new TreeSet<String>();

        QuicTransportMetrics.quicTransportMetrics().snapshot().keySet().forEach(key -> keys.add(key.split("\\.")[0]));
        keys.add(BOOT_TOKEN_REFUSALS);

        return keys;
    }

    private static Set<String> exposedKeys() {
        var registry = ObservabilityRegistry.prometheus();

        registry.registerTransportMetrics(Map::of);

        var exposed = new TreeSet<String>();

        for (Meter meter : registry.registry().getMeters()) {
            var name = meter.getId().getName();

            if (name.startsWith("quic_") || name.equals(BOOT_TOKEN_REFUSALS)) {
                exposed.add(name);
            }
        }

        return exposed;
    }

    private static Set<String> unexposedKeys() {
        var missing = new TreeSet<>(producedKeys());

        missing.removeAll(exposedKeys());

        return missing;
    }

    @Test
    void registerTransportMetrics_exposesEveryProducedCounter() {
        assertThat(producedKeys()).as("control: the transport produces counters").contains("quic_messages_sent_total", BOOT_TOKEN_REFUSALS);
        assertThat(unexposedKeys()).as("transport counters not registered on the Prometheus surface").isEmpty();
    }

    /// #2030: the two ends of a dual-dial loser's drain, each under its own name.
    @Test
    void scrape_carriesBothLoserDrainEnds_underTheirOwnNames() {
        var metrics = QuicTransportMetrics.quicTransportMetrics();
        var registry = ObservabilityRegistry.prometheus();

        registry.registerTransportMetrics(metrics::snapshot);
        metrics.onLoserDrainEnded(true);
        metrics.onLoserDrainEnded(false);
        metrics.onLoserDrainEnded(false);

        assertThat(registry.scrape().lines()).contains("quic_loser_drains_flushed 1.0", "quic_loser_drains_bound_hit 2.0");
    }
}
