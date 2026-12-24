// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.observability;

import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.consensus.net.quic.QuicTransportMetrics;
import org.pragmatica.consensus.net.quic.QuicTransportMetrics.DropSite;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.metrics.PromiseMetrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import static org.pragmatica.lang.Result.unitResult;


public interface ObservabilityRegistry {
    MeterRegistry registry();
    String scrape();
    PromiseMetrics timer(String name, String... tags);
    PromiseMetrics combined(String name, String... tags);
    <T extends Number> Gauge gauge(String name, T number, String... tags);
    Gauge gauge(String name, Supplier<Number> supplier, String... tags);
    Counter counter(String name, String... tags);
    Result<Unit> registerNodeCount(Supplier<Number> nodeCountSupplier);
    Result<Unit> registerSliceCount(Supplier<Number> sliceCountSupplier);
    Result<Unit> registerTransportMetrics(Supplier<Map<String, Number>> metricsSupplier);
    Result<Unit> registerConsensusMetrics(Supplier<Map<String, Number>> metricsSupplier);

    static ObservabilityRegistry prometheus() {
        var prometheusRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

        new ClassLoaderMetrics().bindTo(prometheusRegistry);
        new JvmMemoryMetrics().bindTo(prometheusRegistry);
        new JvmGcMetrics().bindTo(prometheusRegistry);
        new JvmThreadMetrics().bindTo(prometheusRegistry);
        new ProcessorMetrics().bindTo(prometheusRegistry);

        return new PrometheusObservabilityRegistry(prometheusRegistry);
    }

    record PrometheusObservabilityRegistry(PrometheusMeterRegistry prometheusRegistry) implements ObservabilityRegistry {
        @Override
        public MeterRegistry registry() {
            return prometheusRegistry;
        }

        @Override
        public String scrape() {
            return prometheusRegistry.scrape();
        }

        @Override
        public PromiseMetrics timer(String name, String... tags) {
            return PromiseMetrics.timer(name)
                                 .registry(prometheusRegistry)
                                 .tags(tags)
                                 .build();
        }

        @Override
        public PromiseMetrics combined(String name, String... tags) {
            return PromiseMetrics.combined(name)
                                 .registry(prometheusRegistry)
                                 .tags(tags)
                                 .build();
        }

        @Override
        public <T extends Number> Gauge gauge(String name, T number, String... tags) {
            return Gauge.builder(name, number, Number::doubleValue)
                        .tags(tags)
                        .register(prometheusRegistry);
        }

        @Override
        public Gauge gauge(String name, Supplier<Number> supplier, String... tags) {
            return Gauge.builder(name,
                                 () -> supplier.get()
                                               .doubleValue())
                        .tags(tags)
                        .register(prometheusRegistry);
        }

        @Override
        public Counter counter(String name, String... tags) {
            return prometheusRegistry.counter(name, tags);
        }

        @Override
        public Result<Unit> registerNodeCount(Supplier<Number> nodeCountSupplier) {
            Gauge.builder("aether.cluster.nodes",
                          () -> nodeCountSupplier.get()
                                                 .doubleValue())
                 .description("Number of nodes in the cluster")
                 .register(prometheusRegistry);

            return unitResult();
        }

        @Override
        public Result<Unit> registerSliceCount(Supplier<Number> sliceCountSupplier) {
            Gauge.builder("aether.slices.active",
                          () -> sliceCountSupplier.get()
                                                  .doubleValue())
                 .description("Number of active slice instances")
                 .register(prometheusRegistry);

            return unitResult();
        }

        @Override
        @SuppressWarnings("JBCT-PAT-01")
        public Result<Unit> registerTransportMetrics(Supplier<Map<String, Number>> metricsSupplier) {
            registerTransportGauge("quic_active_connections", "Active QUIC peer connections", metricsSupplier);
            registerTransportGauge("quic_handshake_total", "Total QUIC handshakes completed", metricsSupplier);
            registerTransportGauge("quic_handshake_failures_total",
                                   "QUIC connects that failed in their TLS handshake (not other dial failures)",
                                   metricsSupplier);
            registerTransportGauge("quic_dial_failures_total",
                                   "Every failed QUIC dial, whatever the stage (unreachable, refused, timed out, rejected, TLS)",
                                   metricsSupplier);
            registerTransportGauge("quic_dial_abandoned_total",
                                   "#1578: dials abandoned before their QUIC handshake because the peer connected over another link",
                                   metricsSupplier);
            registerTransportGauge("quic_messages_sent_total", "Messages sent over QUIC", metricsSupplier);
            registerTransportGauge("quic_messages_received_total", "Messages received over QUIC", metricsSupplier);
            registerTransportGauge("quic_bytes_sent_total",
                                   "#726: QUIC payload bytes sent at the lane boundary — not a wire-byte or bandwidth figure",
                                   metricsSupplier);
            registerTransportGauge("quic_bytes_received_total",
                                   "#726: QUIC payload bytes received at the lane boundary — not a wire-byte or bandwidth figure",
                                   metricsSupplier);
            registerTransportGauge("quic_write_failures_total", "QUIC write failures", metricsSupplier);
            registerTransportGauge("quic_backpressure_drops_total", "QUIC backpressure drops", metricsSupplier);
            registerTransportGauge("identity_ledger_durable",
                                   "#2429: 1 when this core's identity ledger (its record of retired NodeIds) was written successfully, 0 when it is lost, unwritable or absent",
                                   metricsSupplier);
            Stream.of(StreamType.values()).forEach(lane -> registerLaneLossGauges(lane, metricsSupplier));

            return unitResult();
        }

        /// #3154: refusals per lane and post-`Sent` drops per lane and site. The lane set and the site set are enums, so every
        /// series exists from registration and reads 0 until its first event.
        @Contract
        private void registerLaneLossGauges(StreamType lane, Supplier<Map<String, Number>> metricsSupplier) {
            registerSuppliedGauge(QuicTransportMetrics.REFUSED_METRIC,
                                  QuicTransportMetrics.refusedExportKey(lane),
                                  "#3154: QUIC sends refused because their lane was not writable (the caller was told), per lane",
                                  Tags.of("lane", lane.name()),
                                  metricsSupplier);
            Stream.of(DropSite.values()).forEach(site -> registerDropSiteGauge(lane, site, metricsSupplier));
        }

        @Contract
        private void registerDropSiteGauge(StreamType lane,
                                           DropSite site,
                                           Supplier<Map<String, Number>> metricsSupplier) {
            registerSuppliedGauge(QuicTransportMetrics.DROPPED_AFTER_SENT_METRIC,
                                  QuicTransportMetrics.droppedAfterSentExportKey(lane, site),
                                  "#3154: QUIC frames dropped after the send was reported successful, per lane and drop site",
                                  Tags.of("lane", lane.name(), "site", site.token()),
                                  metricsSupplier);
        }

        /// #674: the consensus-load counters, served from the same supplier-map shape — and the same
        /// key vocabulary (`RabiaMetrics.counterMap()`) — as the HTTP consensus block, so Prometheus
        /// and the management API can never disagree about a counter's name or meaning. All are
        /// monotonic totals except `consensus_pending_batches`, `consensus_oldest_pending_batch_age_ms` and
        /// `consensus_consecutive_empty_slots_with_pending`, which are levels.
        @Override
        @SuppressWarnings("JBCT-PAT-01")
        public Result<Unit> registerConsensusMetrics(Supplier<Map<String, Number>> metricsSupplier) {
            registerTransportGauge("consensus_decisions_total", "Rabia decisions applied", metricsSupplier);
            registerTransportGauge("consensus_proposals_total", "Rabia proposals submitted", metricsSupplier);
            registerTransportGauge("consensus_vote_round1_total", "Rabia round-1 votes processed", metricsSupplier);
            registerTransportGauge("consensus_vote_round2_total", "Rabia round-2 votes processed", metricsSupplier);
            registerTransportGauge("consensus_sync_success_total", "Rabia sync rounds succeeded", metricsSupplier);
            registerTransportGauge("consensus_sync_failure_total", "Rabia sync rounds failed", metricsSupplier);
            registerTransportGauge("consensus_pending_batches",
                                   "Rabia batches awaiting decision (level)",
                                   metricsSupplier);
            registerTransportGauge("consensus_oldest_pending_batch_age_ms",
                                   "#1117: age of the oldest Rabia batch still awaiting a decision, 0 when none (level)",
                                   metricsSupplier);
            registerTransportGauge("consensus_apply_timeouts_total",
                                   "#1117: Rabia applies never answered within the apply timeout",
                                   metricsSupplier);
            registerTransportGauge("consensus_consecutive_empty_slots_with_pending",
                                   "#2045: Rabia slots decided in a row without applying a batch while batches were pending (level)",
                                   metricsSupplier);

            return unitResult();
        }

        /// Name notwithstanding, this is the generic supplied-map gauge binder — the consensus
        /// registration reuses it verbatim (#674); only the historical name is transport-flavored.
        private void registerTransportGauge(String name,
                                            String description,
                                            Supplier<Map<String, Number>> metricsSupplier) {
            registerSuppliedGauge(name, name, description, Tags.empty(), metricsSupplier);
        }

        /// `key` is the entry of the supplied map; it differs from `name` when tags carry part of it.
        @Contract
        private void registerSuppliedGauge(String name,
                                           String key,
                                           String description,
                                           Tags tags,
                                           Supplier<Map<String, Number>> metricsSupplier) {
            Gauge.builder(name,
                          () -> metricsSupplier.get()
                                               .getOrDefault(key, 0)
                                               .doubleValue())
                 .tags(tags)
                 .description(description)
                 .register(prometheusRegistry);
        }
    }
}
