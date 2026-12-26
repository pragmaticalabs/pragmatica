// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ClusterEvent.AlertInjected;
import org.pragmatica.aether.api.ClusterEvent.Severity;
import org.pragmatica.aether.api.ManagementApiResponses.AlertInjectResponse;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.invoke.SliceFailureEvent;
import org.pragmatica.aether.resource.entity.EntityCheckpointDriver;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AlertThresholdKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AlertThresholdValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageReceiver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@SuppressWarnings("JBCT-RET-01")
public class AlertManager {
    private static final Logger log = LoggerFactory.getLogger(AlertManager.class);
    /// Alert-ladder severities. These are the ALERT's own ladder and are deliberately distinct from
    /// [ClusterEvent.Severity], which is the event log's bucket — a CRITICAL alert and a CRITICAL
    /// event mean different things to different consumers, and conflating them is how the two ladders
    /// would drift.
    private static final String SEVERITY_WARNING = "WARNING";
    private static final String SEVERITY_CRITICAL = "CRITICAL";
    /// Cap for [#sliceFailureHistory], which is now this constant's ONLY user. The threshold-alert
    /// deque it also bounded is gone (#957): threshold history lives in the cluster event log, whose
    /// RetentionPolicy (count + bytes + age) replaces the 100-entry cap. Renamed rather than left as
    /// `MAX_ALERT_HISTORY`, which would have named a thing that no longer exists.
    private static final int MAX_SLICE_FAILURE_HISTORY = 100;
    /// Default bound on a history read. Clients poll `/api/alerts/history` (the removed dashboard did, every 2s), so this
    /// read must NOT become a full scan of the retained event window (up to 10,000 events) — it takes
    /// the most recent entries, preserving the effective shape of the 100-entry deque it replaces.
    private static final int DEFAULT_HISTORY_LIMIT = 100;

    private final ClusterNode<KVCommand<AetherKey>> clusterNode;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Map<String, Threshold> thresholds = new ConcurrentHashMap<>();
    /// The MAINTAINED VIEW of what is firing now — and it is deliberately NOT the durable record.
    ///
    /// It looks like the map #957 removed and its role is the opposite. The old `activeAlerts` was
    /// ACCUMULATED state: authoritative, the only copy, lost forever on restart. This is DERIVED state:
    /// every entry is recomputed from live metrics by [#checkThreshold] on each evaluation tick, so
    /// after a restart or a failover it repopulates within one tick and is correct again.
    ///
    /// **Rebuilt from live metrics, never by replaying the log**, and that is what keeps the hot query
    /// honest. Stream retention is `RetentionMode.ANY` (count OR bytes OR age), so a breach older than
    /// the age floor has had its `ThresholdBreached` evicted while still firing — a view folded from the
    /// log would report it clear. Re-deriving from current values cannot make that mistake.
    ///
    /// It also holds the EDGE STATE that makes a sustained breach fire once rather than once per tick,
    /// which is why evaluation runs on every node even though only the owner publishes: an owner that
    /// evaluated only while holding the gate would start empty and re-fire every active alert on each
    /// ownership change.
    private final Map<String, ActiveAlert> derivedActiveAlerts = new ConcurrentHashMap<>();
    /// Nodes this node's membership FSM holds DEAD (#4061). The collector keeps their metrics until a quorum-gated
    /// decision drops them, so without this an evaluation would raise an ended alert again.
    private final Set<NodeId> departedNodes = ConcurrentHashMap.newKeySet();
    private final Map<String, InjectedAlert> injectedAlerts = new ConcurrentHashMap<>();
    private final AtomicLong injectionSequence = new AtomicLong();

    /// Narrow event-sink shape for publishing operator-injected alerts as
    /// `ClusterEvent.AlertInjected` variants through the framework events stream. Tests can bind
    /// a no-op or recording sink; production binds `ClusterEventAggregator::emit`.
    @FunctionalInterface
    public interface EventSink {
        void emit(ClusterEvent event);
    }

    /// Optional sink for emitting `AlertInjected` events into the cluster-wide events stream.
    /// Bound post-construction because the aggregator's publisher is wired after `AlertManager`
    /// in `AetherNode`. When unbound (`readOnly` factory, unit tests without consensus), inject
    /// paths fall back to the legacy node-local map only — preserving the prior contract.
    private volatile Option<EventSink> eventSink = Option.none();
    /// Optional HLC clock for stamping emitted events. Bound alongside `eventSink`. When
    /// `eventSink` is unbound, this is unused.
    private volatile Option<HlcClock> hlcClock = Option.none();
    /// Optional cluster-wide read source for cross-node visibility on `/api/alerts`. Returns a
    /// Promise because the underlying namespace-stream consumer is async.
    private volatile Option<Supplier<Promise<List<ClusterEvent>>>> clusterEventsSource = Option.none();
    /// Hysteresis margin (#969), bound from node config by [#bindAlertConfig]. Defaulted rather than
    /// Option-wrapped because every read is on the evaluation path and a damping margin has a sane
    /// default; an unconfigured node damps at [AlertConfig#DEFAULT_HYSTERESIS_MARGIN].
    private volatile double hysteresisMargin = AlertConfig.DEFAULT_HYSTERESIS_MARGIN;
    /// Optional outbound hop for raised alerts. See [#bindAlertForwarder].
    private volatile Option<AlertForwarder> alertForwarder = Option.none();

    private AlertManager(ClusterNode<KVCommand<AetherKey>> clusterNode, KVStore<AetherKey, AetherValue> kvStore) {
        this.clusterNode = clusterNode;
        this.kvStore = kvStore;
    }

    /// Bind the events-stream sink + HLC clock for emitting `AlertInjected` variants. Idempotent.
    /// Called from `AetherNode` once `ClusterEventAggregator` is wired.
    public void bindEventSink(EventSink sink, HlcClock clock) {
        this.eventSink = Option.option(sink);
        this.hlcClock = Option.option(clock);
    }

    /// Bind the cross-node cluster events reader. The supplier should expose the full,
    /// up-to-date events stream (typically `ClusterEventAggregator::events`). Filtering by
    /// `AlertInjected` variant happens in `activeAlertsAsList()` to keep the binding
    /// projection-agnostic.
    public void bindClusterEventsSource(Supplier<Promise<List<ClusterEvent>>> source) {
        this.clusterEventsSource = Option.option(source);
    }

    /// Bind node configuration — the hysteresis margin (#969) and the durable-entity checkpoint-lag
    /// default threshold (#1302). Called from `AetherNode` after
    /// [org.pragmatica.aether.config.AlertConfig#check] has passed at boot, so a margin that reaches
    /// here has already been validated to lie in `[0.0, 1.0)` and the lag pair to be ordered.
    ///
    /// The lag threshold is installed only when the cluster holds none for the metric, so an
    /// operator's `/api/v1/thresholds` value always wins over the configured default.
    public void bindAlertConfig(AlertConfig alertConfig) {
        this.hysteresisMargin = alertConfig.hysteresisMargin();
        thresholds.putIfAbsent(EntityCheckpointDriver.CHECKPOINT_LAG_METRIC,
                               new Threshold(alertConfig.entityCheckpointLag().warning(),
                                             alertConfig.entityCheckpointLag().critical()));
    }

    /// Bind the forwarder that carries raised alerts OUT of this process (webhooks). Bound
    /// post-construction from `AetherNode`, mirroring `bindEventSink`. When unbound -- the
    /// `readOnly` factory and unit tests without a forwarder -- alerts are still raised, recorded
    /// and broadcast exactly as before; only the outbound hop is skipped.
    ///
    /// Before this binding existed, `AlertEvent.ThresholdAlert` was declared, pattern-matched by
    /// `AlertForwarder`'s renderer and received by its `@MessageReceiver` -- and constructed
    /// NOWHERE in `src/main`. The renderer handling a variant is not the same as anything emitting
    /// one (#957).
    public void bindAlertForwarder(AlertForwarder forwarder) {
        this.alertForwarder = Option.option(forwarder);
    }

    /// Release the bound forwarder's webhook client, if any. Called once from `AetherNode.stop()`.
    public Promise<Unit> closeForwarder() {
        return alertForwarder.map(AlertForwarder::close)
                             .or(Promise.unitPromise());
    }

    /// Webhook sends given up since this node started; `0` with no forwarder bound.
    long webhookSendsGivenUp() {
        return alertForwarder.map(AlertForwarder::givenUpCount)
                             .or(0L);
    }

    /// Construct the forwarder from config and bind it, as ONE production expression.
    ///
    /// This exists so a test can call the same expression production calls instead of re-typing
    /// `bindAlertForwarder(alertForwarder(config))` in a fixture -- a fixture that rebuilds the
    /// wiring cannot pin the wiring, and that shape has stayed green through a full revert in this
    /// repo before. `AetherNode` calls this and nothing else; `dead-surface-gate` asserts this method
    /// is reachable from production bytecode, so deleting that call reddens a test (#957).
    public AlertManager withAlertForwarder(AlertConfig alertConfig) {
        bindAlertForwarder(AlertForwarder.alertForwarder(alertConfig));

        return this;
    }

    public static AlertManager alertManager(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                            KVStore<AetherKey, AetherValue> kvStore) {
        var manager = new AlertManager(clusterNode, kvStore);

        manager.loadThresholdsFromKvStore();
        manager.ensureDefaultThresholds();

        return manager;
    }

    // JBCT-RET-08: standalone (no-cluster) construction — clusterNode absent by design
    @SuppressWarnings("JBCT-RET-08")
    public static AlertManager readOnly(KVStore<AetherKey, AetherValue> kvStore) {
        var manager = new AlertManager(null, kvStore);

        manager.loadThresholdsFromKvStore();

        return manager;
    }

    private void loadThresholdsFromKvStore() {
        kvStore.forEach(AlertThresholdKey.class, AlertThresholdValue.class, this::loadThreshold);
        log.info("Loaded {} thresholds from KV-Store", thresholds.size());
    }

    private void loadThreshold(AlertThresholdKey thresholdKey, AlertThresholdValue thresholdValue) {
        thresholds.put(thresholdKey.metricName(),
                       new Threshold(thresholdValue.warningThreshold(), thresholdValue.criticalThreshold()));
        log.debug("Loaded threshold from KV-Store: {} warning={}, critical={}",
                  thresholdKey.metricName(),
                  thresholdValue.warningThreshold(),
                  thresholdValue.criticalThreshold());
    }

    private void ensureDefaultThresholds() {
        if (thresholds.isEmpty()) {
            thresholds.put("cpu.usage", new Threshold(0.7, 0.9));
            thresholds.put("heap.usage", new Threshold(0.7, 0.85));
            log.info("Initialized default thresholds (in-memory only until explicitly set)");
        }
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> setThreshold(String metric, double warning, double critical) {
        var key = new AetherKey.AlertThresholdKey(metric);
        var value = AetherValue.AlertThresholdValue.alertThresholdValue(metric, warning, critical);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Put<>(key, value);

        return clusterNode.<Unit> apply(List.of(command))
                          .mapToUnit()
                          .onSuccess(_ -> reportThresholdSet(metric, warning, critical))
                          .onFailure(cause -> log.error("Failed to persist threshold for {}: {}",
                                                        metric,
                                                        cause.message()));
    }

    // The map is written only by the commit's own onAlertThresholdPut/onAlertThresholdRemove. These continuations
    // used to write it a second time, after the fact, which could resurrect a value a later commit had already
    // replaced (#2616; the DynamicConfigManager F4/W-9 hazard).
    private void reportThresholdSet(String metric, double warning, double critical) {
        log.info("Threshold set and persisted for {}: warning={}, critical={}", metric, warning, critical);
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> removeThreshold(String metric) {
        var key = new AetherKey.AlertThresholdKey(metric);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Remove<>(key);

        return clusterNode.<Unit> apply(List.of(command))
                          .mapToUnit()
                          .onSuccess(_ -> reportThresholdRemoved(metric))
                          .onFailure(cause -> log.error("Failed to persist threshold removal for {}: {}",
                                                        metric,
                                                        cause.message()));
    }

    private void reportThresholdRemoved(String metric) {
        log.info("Threshold removed and persisted for {}", metric);
    }

    public Map<String, double[]> getAllThresholds() {
        Map<String, double[]> result = new ConcurrentHashMap<>();

        thresholds.forEach((k, v) -> result.put(k, new double[]{v.warning, v.critical}));

        return result;
    }

    public Promise<AlertInjectResponse> inject(String name,
                                               String severity,
                                               String message,
                                               Option<String> metric,
                                               Option<Double> value) {
        return inject(name, severity, message, metric, value, RequestOrigin.current());
    }

    /// An injection under a stated origin, for the node's own alerts.
    public Promise<AlertInjectResponse> inject(String name,
                                               String severity,
                                               String message,
                                               Option<String> metric,
                                               Option<Double> value,
                                               RequestOrigin origin) {
        return validateInjectionInput(name, severity, message).async()
                                     .map(_ -> stampAndStoreInjection(name, severity, message, metric, value, origin));
    }

    /// #1564 (v1735 B1): a node-raised alert that must CLEAR with its condition. It is stored in THIS node's list
    /// only and never replicated to the cluster event log: a replicated `AlertInjected` copy is served by every node's
    /// `/api/alerts/active` until log retention, and [#clearInjected] cannot remove it. Listed on this node's
    /// `/api/alerts/active`; its [#clearInjected] resolves it completely.
    public Promise<AlertInjectResponse> injectLocal(String name, String severity, String message) {
        return validateInjectionInput(name, severity, message).async()
                                     .map(_ -> responseFor(storeInjection(name,
                                                                          severity,
                                                                          message,
                                                                          Option.none(),
                                                                          Option.none())));
    }

    // RET-06: `name`/`message` are raw injection-request fields; the null/blank checks ARE the
    // parse-don't-validate entry validation.
    @SuppressWarnings("JBCT-RET-06")
    private Result<Unit> validateInjectionInput(String name, String severity, String message) {
        if (name == null || name.isBlank()) {
            return InjectionError.NAME_REQUIRED.result();
        }

        if (message == null || message.isBlank()) {
            return InjectionError.MESSAGE_REQUIRED.result();
        }

        if (!isValidSeverity(severity)) {
            return InjectionError.INVALID_SEVERITY.result();
        }

        return Result.unitResult();
    }

    private static boolean isValidSeverity(String severity) {
        return "INFO".equals(severity) || "WARNING".equals(severity) || "CRITICAL".equals(severity);
    }

    private AlertInjectResponse stampAndStoreInjection(String name,
                                                       String severity,
                                                       String message,
                                                       Option<String> metric,
                                                       Option<Double> value,
                                                       RequestOrigin origin) {
        var alert = storeInjection(name, severity, message, metric, value);

        publishInjectionToClusterLog(alert, origin);

        return responseFor(alert);
    }

    private InjectedAlert storeInjection(String name,
                                         String severity,
                                         String message,
                                         Option<String> metric,
                                         Option<Double> value) {
        var timestamp = System.currentTimeMillis();
        var alertId = "injected-" + timestamp + "-" + injectionSequence.incrementAndGet();
        var alert = new InjectedAlert(alertId, name, severity, message, metric, value, timestamp);

        injectedAlerts.put(alertId, alert);
        log.info("Injected synthetic alert id={} name={} severity={}", alertId, name, severity);

        return alert;
    }

    private static AlertInjectResponse responseFor(InjectedAlert alert) {
        return new AlertInjectResponse(alert.alertId(),
                                       alert.name(),
                                       alert.severity(),
                                       alert.message(),
                                       alert.timestamp());
    }

    /// Replicate the injected alert via the cluster-wide events stream so peer nodes can return
    /// it on their `/api/alerts` reads. Failures are swallowed — the local map already holds
    /// the injection, so the originating node remains correct even if the stream publisher is
    /// briefly unavailable.
    private void publishInjectionToClusterLog(InjectedAlert alert, RequestOrigin origin) {
        eventSink.onPresent(sink -> hlcClock.onPresent(clock -> sink.emit(new AlertInjected(clock.now(),
                                                                                            severityFor(alert.severity),
                                                                                            alert.message,
                                                                                            origin.addedTo(buildAlertInjectMetadata(alert))))));
    }

    private static Severity severityFor(String severity) {
        return switch (severity) {
            case "CRITICAL" -> Severity.CRITICAL;
            case "WARNING" -> Severity.WARNING;
            default -> Severity.INFO;
        };
    }

    private static Map<String, String> buildAlertInjectMetadata(InjectedAlert alert) {
        var metadata = new LinkedHashMap<String, String>();

        metadata.put("alertId", alert.alertId);
        metadata.put("name", alert.name);
        metadata.put("severity", alert.severity);
        metadata.put("message", alert.message);
        metadata.put("timestamp", Long.toString(alert.timestamp));
        alert.metric.onPresent(m -> metadata.put("metric", m));
        alert.value.onPresent(v -> metadata.put("value", Double.toString(v)));

        return Map.copyOf(metadata);
    }

    private enum InjectionError implements Cause {
        NAME_REQUIRED("Injected alert requires a non-blank name"),
        MESSAGE_REQUIRED("Injected alert requires a non-blank message"),
        INVALID_SEVERITY("Injected alert severity must be one of INFO, WARNING, CRITICAL");
        private final String message;
        InjectionError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    public int activeAlertCount() {
        return derivedActiveAlerts.size();
    }

    public void checkThreshold(String metric, NodeId nodeId, double value) {
        Option.option(thresholds.get(metric))
              .filter(_ -> !departedNodes.contains(nodeId))
              .onPresent(threshold -> evaluateThreshold(threshold, metric, nodeId, value));
    }

    /// Package-visible for the removal and departure races: a tick holds what it read while the other commits.
    void evaluateThreshold(Threshold threshold, String metric, NodeId nodeId, double value) {
        var alertKey = metric + ":" + nodeId.id();
        var existing = Option.option(derivedActiveAlerts.get(alertKey));

        effectiveSeverity(threshold, existing, value).onEmpty(() -> resolveExistingAlert(alertKey,
                                                                                         existing,
                                                                                         threshold,
                                                                                         metric,
                                                                                         nodeId,
                                                                                         value))
                         .onPresent(severity -> handleAlertValue(alertKey,
                                                                 existing,
                                                                 severity,
                                                                 metric,
                                                                 nodeId,
                                                                 value,
                                                                 threshold));
    }

    /// The severity this metric holds AFTER hysteresis (#969) — the whole of the damping logic.
    ///
    /// **The margin applies to the CLEAR and DOWNGRADE edges only.** With no active alert the bare
    /// ladder position is returned unmodified: damping the RAISE edge would delay first detection,
    /// which is a regression, and raising is already edge-triggered so a sustained breach fires once
    /// regardless.
    private Option<String> effectiveSeverity(Threshold threshold, Option<ActiveAlert> existing, double value) {
        var raw = threshold.severity(value);

        return existing.fold(() -> raw, alert -> holdOrRelease(threshold, alert, raw, value));
    }

    /// An active alert HOLDS its current severity until the value falls below that severity's clear
    /// point, so a metric oscillating across the boundary does not re-fire on every crossing.
    ///
    /// **An UPGRADE is never damped.** Without this arm a WARNING alert would hold at WARNING even as
    /// the value crossed into CRITICAL — the clear point for WARNING sits far below it, so the hold
    /// branch would win and the escalation would be swallowed. Damping exists to suppress repeated
    /// notification of the SAME condition, never to hide a worsening one.
    private Option<String> holdOrRelease(Threshold threshold, ActiveAlert alert, Option<String> raw, double value) {
        if (isUpgrade(alert.severity, raw)) {
            return raw;
        }

        return value >= threshold.clearPoint(alert.severity, hysteresisMargin)
               ? Option.option(alert.severity)
               : raw;
    }

    private static boolean isUpgrade(String current, Option<String> raw) {
        return SEVERITY_WARNING.equals(current) && raw.filter(SEVERITY_CRITICAL::equals)
                                                      .isPresent();
    }

    private void resolveExistingAlert(String alertKey,
                                      Option<ActiveAlert> existing,
                                      Threshold threshold,
                                      String metric,
                                      NodeId nodeId,
                                      double value) {
        existing.onPresent(alert -> resolveAlert(alertKey, threshold, metric, nodeId, value, alert));
    }

    private void resolveAlert(String alertKey,
                              Threshold threshold,
                              String metric,
                              NodeId nodeId,
                              double value,
                              ActiveAlert alert) {
        if (derivedActiveAlerts.remove(alertKey, alert)) {
            emitThresholdCleared(threshold, metric, nodeId, value, alert);
        }
    }

    /// Emit the raised threshold as an `AlertEvent.ThresholdAlert` on the outbound hop. Failure to
    /// forward is logged and never propagated: an unreachable webhook must not suppress the alert's
    /// in-process recording, which is the operator's other surface.
    private void forwardThresholdAlert(String alertKey,
                                       String metric,
                                       NodeId nodeId,
                                       double value,
                                       String severity,
                                       Threshold threshold) {
        alertForwarder.onPresent(forwarder -> forwarder.forward(new AlertEvent.ThresholdAlert(alertKey,
                                                                                              System.currentTimeMillis(),
                                                                                              toEventSeverity(severity),
                                                                                              metric,
                                                                                              nodeId,
                                                                                              value,
                                                                                              threshold.forSeverity(severity)))
                                                       .onFailure(cause -> log.error("Failed to forward threshold alert {}: {}",
                                                                                     alertKey,
                                                                                     cause.message())));
    }

    private static AlertEvent.Severity toEventSeverity(String severity) {
        return "CRITICAL".equals(severity)
               ? AlertEvent.Severity.CRITICAL
               : AlertEvent.Severity.WARNING;
    }

    private void handleAlertValue(String alertKey,
                                  Option<ActiveAlert> existing,
                                  String severity,
                                  String metric,
                                  NodeId nodeId,
                                  double value,
                                  Threshold threshold) {
        var shouldTrigger = existing.filter(alert -> alert.severity.equals(severity)).isEmpty();

        if (shouldTrigger) {
            var alert = new ActiveAlert(metric,
                                        nodeId,
                                        value,
                                        threshold.forSeverity(severity),
                                        severity,
                                        System.currentTimeMillis());

            derivedActiveAlerts.put(alertKey, alert);
            emitThresholdBreached(alert);
            forwardThresholdAlert(alertKey, metric, nodeId, value, severity, threshold);
            endIfThresholdRemoved(metric);
            endIfNodeDeparted(nodeId);
        }
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onAlertThresholdPut(ValuePut<AlertThresholdKey, AlertThresholdValue> valuePut) {
        var thresholdKey = valuePut.cause().key();
        var thresholdValue = valuePut.cause().value();

        thresholds.put(thresholdKey.metricName(),
                       new Threshold(thresholdValue.warningThreshold(), thresholdValue.criticalThreshold()));
        log.debug("Threshold updated from cluster: {} warning={}, critical={}",
                  thresholdKey.metricName(),
                  thresholdValue.warningThreshold(),
                  thresholdValue.criticalThreshold());
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onAlertThresholdRemove(ValueRemove<AlertThresholdKey, AlertThresholdValue> valueRemove) {
        var thresholdKey = valueRemove.cause().key();

        thresholds.remove(thresholdKey.metricName());
        endThresholdAlerts(thresholdKey.metricName());
        log.debug("Threshold removed from cluster: {}", thresholdKey.metricName());
    }

    /// A removed threshold ends its metric's alerts (#4061): [#checkThreshold] skips a metric that has none, so no
    /// later evaluation could clear them.
    private void endThresholdAlerts(String metric) {
        withdrawThresholdAlerts(alert -> alert.metric.equals(metric), Withdrawal.THRESHOLD_REMOVED);
    }

    /// A departed node ends its threshold alerts (#4061): its metrics go away, and with them every evaluation that
    /// could clear an alert. Stale or missing metrics alone end nothing.
    @Contract
    public void onNodeDeparted(NodeId departed) {
        departedNodes.add(departed);
        endNodeThresholdAlerts(departed);
    }

    @Contract
    public void onNodeReadmitted(NodeId readmitted) {
        departedNodes.remove(readmitted);
    }

    private void endNodeThresholdAlerts(NodeId departed) {
        withdrawThresholdAlerts(alert -> alert.nodeId.equals(departed), Withdrawal.NODE_DEPARTED);
    }

    private void withdrawThresholdAlerts(Predicate<ActiveAlert> gone, Withdrawal withdrawal) {
        derivedActiveAlerts.entrySet()
                           .stream()
                           .filter(entry -> gone.test(entry.getValue()))
                           .forEach(entry -> withdrawAlert(entry, withdrawal));
    }

    /// The conditional removal claims the alert, so one of two concurrent enders publishes the clear.
    private void withdrawAlert(Map.Entry<String, ActiveAlert> entry, Withdrawal withdrawal) {
        if (derivedActiveAlerts.remove(entry.getKey(), entry.getValue())) {
            emitThresholdWithdrawn(entry.getValue(), withdrawal);
        }
    }

    /// An evaluation holds the threshold it read; a removal committed since then has already swept and could not
    /// see the alert recorded after it, so the recorder ends it.
    private void endIfThresholdRemoved(String metric) {
        if (!thresholds.containsKey(metric)) {
            endThresholdAlerts(metric);
        }
    }

    /// The same order for a departure: the tick passed the departed check, the departure swept, the tick recorded.
    private void endIfNodeDeparted(NodeId nodeId) {
        if (departedNodes.contains(nodeId)) {
            endNodeThresholdAlerts(nodeId);
        }
    }

    /// Publish a threshold breach to the cluster event log (#957).
    ///
    /// Routed through the bound sink, which `AetherNode` binds to `ClusterEventAggregator::emit` — the
    /// OWNER-GATED path. Every node holds every other node's metrics via `ClusterSyncCollector`, so every
    /// node reaches this same conclusion; the gate is what keeps it to one write per breach in the steady
    /// state, where an un-gated emit would write it once per node. It is not a guarantee: the gate is each
    /// node's own view of partition-0 ownership, so across an ownership handover the old and the new owner
    /// can both pass it and the breach is written twice, with distinct `eventId`s that no read collapses
    /// (#1653; at-least-once across a handover, see guarantees.md).
    private void emitThresholdBreached(ActiveAlert alert) {
        emitClusterEvent(clock -> new ClusterEvent.ThresholdBreached(clock.now(),
                                                                     severityFor(alert.severity),
                                                                     "Metric " + alert.metric
                                                                    + " on node " + alert.nodeId.id()
                                                                    + " breached its " + alert.severity
                                                                    + " threshold (" + alert.value
                                                                    + " >= " + alert.threshold
                                                                    + ")",
                                                                     Map.of("metric",
                                                                            alert.metric,
                                                                            "nodeId",
                                                                            alert.nodeId.id(),
                                                                            "value",
                                                                            String.valueOf(alert.value),
                                                                            "threshold",
                                                                            String.valueOf(alert.threshold),
                                                                            "alertSeverity",
                                                                            alert.severity)));
    }

    /// Publish the clear edge (#957). This must be its own event because **an append-only log cannot
    /// represent absence** — there is nothing to delete to signal that a breach ended.
    ///
    /// `clearPoint` is recorded alongside the value so an operator can see WHY it cleared here rather
    /// than at the breach threshold: the hysteresis margin moved the boundary.
    private void emitThresholdCleared(Threshold threshold,
                                      String metric,
                                      NodeId nodeId,
                                      double value,
                                      ActiveAlert alert) {
        var clearPoint = threshold.clearPoint(alert.severity, hysteresisMargin);

        emitClusterEvent(clock -> new ClusterEvent.ThresholdCleared(clock.now(),
                                                                    Severity.INFO,
                                                                    "Metric " + metric
                                                                   + " on node " + nodeId.id()
                                                                   + " cleared its " + alert.severity
                                                                   + " threshold (" + value
                                                                   + " < " + clearPoint
                                                                   + ")",
                                                                    Map.of("metric",
                                                                           metric,
                                                                           "nodeId",
                                                                           nodeId.id(),
                                                                           "value",
                                                                           String.valueOf(value),
                                                                           "clearedFrom",
                                                                           alert.severity,
                                                                           "clearPoint",
                                                                           String.valueOf(clearPoint))));
    }

    /// The clear edge of an alert that lost its threshold or its node (#4061). No value fell below anything, so
    /// `details` has `reason` and no `clearPoint`.
    private void emitThresholdWithdrawn(ActiveAlert alert, Withdrawal withdrawal) {
        emitClusterEvent(clock -> new ClusterEvent.ThresholdCleared(clock.now(),
                                                                    Severity.INFO,
                                                                    "Metric " + alert.metric
                                                                   + " on node " + alert.nodeId.id()
                                                                   + " cleared its " + alert.severity
                                                                   + " threshold: " + withdrawal.explanation,
                                                                    Map.of("metric",
                                                                           alert.metric,
                                                                           "nodeId",
                                                                           alert.nodeId.id(),
                                                                           "value",
                                                                           String.valueOf(alert.value),
                                                                           "clearedFrom",
                                                                           alert.severity,
                                                                           "reason",
                                                                           withdrawal.reason)));
    }

    private enum Withdrawal {
        THRESHOLD_REMOVED("threshold_removed", "the threshold was removed"),
        NODE_DEPARTED("node_departed", "the node departed");
        private final String reason;
        private final String explanation;
        Withdrawal(String reason, String explanation) {
            this.reason = reason;
            this.explanation = explanation;
        }
    }

    /// Emit through the bound sink, if one is bound. Unbound (the `readOnly` factory, unit tests with
    /// no consensus) is a no-op: evaluation and the derived view still work, only publication is
    /// skipped — which is exactly the degradation the bootstrap window sees.
    private void emitClusterEvent(Function<HlcClock, ClusterEvent> factory) {
        eventSink.onPresent(sink -> hlcClock.onPresent(clock -> sink.emit(factory.apply(clock))));
    }

    /// View record for `/api/alerts` and `/api/alerts/active`. Flattens the union of
    /// `ActiveAlert` (threshold-driven, `source="threshold"`) and `InjectedAlert`
    /// (operator-driven via `POST /api/alerts/inject`, `source="injected"`). Fields not
    /// applicable to a given alert kind are emitted as `null` so consumers can discriminate
    /// by presence (e.g. `alertId` ⟹ injected, `nodeId` ⟹ threshold).
    ///
    /// Replaces the previous pre-serialized JSON String pathway (`activeAlertsAsJson`, and
    /// `alertHistoryAsJson` until #957 removed it with the deque that backed it): wrapping a String in
    /// an Object-typed handler caused Jackson to double-encode the response, breaking integration
    /// assertions on field substrings.
    public record AlertView(String alertId,
                            String name,
                            String severity,
                            String message,
                            String source,
                            String metric,
                            Double value,
                            String nodeId,
                            Double threshold,
                            Long triggeredAt,
                            Long timestamp) {}

    /// View record for `/api/alerts/history`. Mirrors `AlertHistoryEntry` 1:1 as a public
    /// type so Jackson can serialize without the String-double-encoding bug.
    public record AlertHistoryView(long timestamp,
                                   String metric,
                                   String nodeId,
                                   double value,
                                   String severity,
                                   String status) {}

    /// View record for `/api/alerts/thresholds`. Flattens the `Map<String, Threshold>` into
    /// a list. Replaces the JSON-as-String `thresholdsAsJson` path.
    public record ThresholdView(String metric, double warning, double critical) {}

    // JBCT-RET-08: Jackson view DTO — null is the absent-JSON-field representation, wire-contract-fixed
    @SuppressWarnings("JBCT-RET-08")
    public Promise<List<AlertView>> activeAlertsAsList() {
        var list = new java.util.ArrayList<AlertView>(derivedActiveAlerts.size() + injectedAlerts.size());
        var seenInjectedIds = new java.util.HashSet<String>();

        for (var alert : derivedActiveAlerts.values()) {
            list.add(new AlertView(null,
                                   null,
                                   alert.severity,
                                   null,
                                   "threshold",
                                   alert.metric,
                                   alert.value,
                                   alert.nodeId.id(),
                                   alert.threshold,
                                   alert.triggeredAt,
                                   null));
        }

        for (var alert : injectedAlerts.values()) {
            seenInjectedIds.add(alert.alertId);
            list.add(new AlertView(alert.alertId,
                                   alert.name,
                                   alert.severity,
                                   alert.message,
                                   "injected",
                                   alert.metric.or((String) null),
                                   alert.value.or((Double) null),
                                   null,
                                   null,
                                   null,
                                   alert.timestamp));
        }
        // #4061: every-instance-failed alerts, listed until the method serves again. Held on the leader only.
        activeSliceFailureAlerts.forEach((alertKey, alert) -> list.add(sliceFailureView(alertKey, alert)));
        // #926: node-health alerts reach the SAME /api/alerts surface as every other kind. An alert
        // raised but not rendered is not operator-visible, which is the defect this ticket is about one
        // layer up. Discriminated by source="node_health"; nodeId names the FAILED node and message
        // carries the reason.
        for (var alert : activeNodeHealthAlerts.values()) {
            list.add(new AlertView(alert.alertId(),
                                   "node.failed",
                                   alert.severity().name(),
                                   alert.reason(),
                                   "node_health",
                                   null,
                                   null,
                                   alert.nodeId().id(),
                                   null,
                                   alert.timestamp(),
                                   alert.timestamp()));
        }

        return appendClusterWideInjectedAlerts(list, seenInjectedIds).map(_ -> List.copyOf(list));
    }

    private Promise<Unit> appendClusterWideInjectedAlerts(java.util.List<AlertView> sink,
                                                          java.util.Set<String> seenIds) {
        return clusterEventsSource.fold(() -> Promise.success(Unit.unit()),
                                        source -> source.get()
                                                        .map(events -> {
                                                                 for (var event : events) {
                                                                     if (! (event instanceof AlertInjected)) {
                                                                         continue;
                                                                     }

                                                                     var view = projectClusterEventToAlertView(event);

                                                                     if (view == null) {
                                                                         continue;
                                                                     }

                                                                     if (view.alertId() != null && !seenIds.add(view.alertId())) {
                                                                         continue;
                                                                     }

                                                                     sink.add(view);
                                                                 }

                                                                 return Unit.unit();
                                                             }));
    }

    // JBCT-RET-08: Jackson view DTO — null is the absent-JSON-field representation, wire-contract-fixed
    @NullReturn
    @SuppressWarnings("JBCT-RET-08")
    private static AlertView projectClusterEventToAlertView(ClusterEvent event) {
        var details = event.details();
        var alertId = details.get("alertId");

        if (alertId == null) {
            return null;
        }

        var name = details.getOrDefault("name", "");
        var severity = details.getOrDefault("severity",
                                            event.severity().name());
        var message = details.getOrDefault("message", event.summary());
        var metric = details.get("metric");
        var value = parseDoubleOrNull(details.get("value"));
        var timestamp = parseLongOrNull(details.get("timestamp"));

        return new AlertView(alertId, name, severity, message, "injected", metric, value, null, null, null, timestamp);
    }

    // RET-06: `raw` is a nullable value from a JDK Map.get; the null guard is a framework boundary.
    @NullReturn
    @SuppressWarnings("JBCT-RET-06")
    private static Double parseDoubleOrNull(String raw) {
        if (raw == null) {
            return null;
        }

        return org.pragmatica.lang.parse.Number.parseDouble(raw)
                                               .option()
                                               .or((Double) null);
    }

    // RET-06: `raw` is a nullable value from a JDK Map.get; the null guard is a framework boundary.
    @NullReturn
    @SuppressWarnings("JBCT-RET-06")
    private static Long parseLongOrNull(String raw) {
        if (raw == null) {
            return null;
        }

        return org.pragmatica.lang.parse.Number.parseLong(raw)
                                               .option()
                                               .or((Long) null);
    }

    /// Alert history, projected from the CLUSTER EVENT LOG (#957) rather than from a node-local deque.
    ///
    /// Three behaviour changes an operator sees, all improvements, none free:
    /// - **Cluster-wide.** The deque held only what THIS node observed; the log is replicated, so a
    ///   breach on any node is now visible from any node. `/api/alerts/history` had no cross-node union
    ///   at all before this.
    /// - **Retention-bounded, not count-bounded.** The 100-entry cap degraded to a ~50-SECOND window on
    ///   a flapping metric. The stream's RetentionPolicy (10,000 events / 16 MB / 24 h, `ANY`) is a far
    ///   larger window — but it IS still a bound, and an unqualified "durable" claim would be wrong.
    /// - **Async.** The read crosses the partition transport, so this returns a `Promise`. Unbound
    ///   source (bootstrap window, `readOnly` factory) yields an empty list rather than failing.
    ///
    /// **Bounded deliberately.** Clients poll this (the removed dashboard did, every 2 seconds); an unbounded projection would
    /// scan the full retained window (up to 10,000 events) on every poll.
    public Promise<List<AlertHistoryView>> alertHistoryAsList() {
        return alertHistoryAsList(DEFAULT_HISTORY_LIMIT);
    }

    public Promise<List<AlertHistoryView>> alertHistoryAsList(int limit) {
        return clusterEventsSource.fold(() -> Promise.success(List.of()),
                                        source -> source.get()
                                                        .map(events -> projectHistory(events, limit)));
    }

    /// Keep only alert-bearing variants, newest last, and take the most recent `limit`.
    private static List<AlertHistoryView> projectHistory(List<ClusterEvent> events, int limit) {
        var all = new java.util.ArrayList<AlertHistoryView>();

        for (var event : events) {
            historyViewOf(event).onPresent(all::add);
        }

        return all.size() <= limit
               ? List.copyOf(all)
               : List.copyOf(all.subList(all.size() - limit, all.size()));
    }

    /// Map a cluster event to a history row, or none for the events that are not alerts. `status`
    /// preserves the wire contract the deque produced: TRIGGERED / RESOLVED / INJECTED.
    private static Option<AlertHistoryView> historyViewOf(ClusterEvent event) {
        return switch (event) {
            case ClusterEvent.ThresholdBreached breached -> Option.option(historyRow(breached,
                                                                                     breached.details().getOrDefault("alertSeverity",
                                                                                                                     breached.severity().name()),
                                                                                     "TRIGGERED"));
            case ClusterEvent.ThresholdCleared cleared -> Option.option(historyRow(cleared,
                                                                                   cleared.details().getOrDefault("clearedFrom",
                                                                                                                  cleared.severity().name()),
                                                                                   "RESOLVED"));
            case AlertInjected injected -> Option.option(historyRow(injected,
                                                                    injected.details().getOrDefault("severity",
                                                                                                    injected.severity().name()),
                                                                    "INJECTED"));
            default -> Option.none();
        };
    }

    /// `@operator` is the nodeId marker the deque used for injected rows; kept so the JSON shape does
    /// not shift under consumers that already parse it.
    private static AlertHistoryView historyRow(ClusterEvent event, String severity, String status) {
        var details = event.details();
        var value = org.pragmatica.lang.parse.Number.parseDouble(details.getOrDefault("value", "0")).option().or(0.0);

        return new AlertHistoryView(event.at().physicalMillis(),
                                    details.getOrDefault("metric", event.summary()),
                                    details.getOrDefault("nodeId", "@operator"),
                                    value,
                                    severity,
                                    status);
    }

    public List<ThresholdView> thresholdsAsList() {
        var list = new java.util.ArrayList<ThresholdView>(thresholds.size());

        for (var entry : thresholds.entrySet()) {
            list.add(new ThresholdView(entry.getKey(), entry.getValue().warning, entry.getValue().critical));
        }

        return List.copyOf(list);
    }

    @SuppressWarnings("JBCT-PAT-01")
    public String activeAlertsAsJson() {
        var sb = new StringBuilder();

        sb.append("[");
        boolean first = true;
        var seenInjectedIds = new java.util.HashSet<String>();

        for (var alert : derivedActiveAlerts.values()) {
            if (!first) sb.append(",");

            sb.append("{");
            sb.append("\"metric\":\"").append(escapeJson(alert.metric)).append("\",");
            sb.append("\"nodeId\":\"").append(escapeJson(alert.nodeId.id())).append("\",");
            sb.append("\"value\":").append(alert.value).append(",");
            sb.append("\"threshold\":").append(alert.threshold).append(",");
            sb.append("\"severity\":\"").append(escapeJson(alert.severity)).append("\",");
            sb.append("\"triggeredAt\":").append(alert.triggeredAt);
            sb.append("}");
            first = false;
        }

        for (var alert : injectedAlerts.values()) {
            seenInjectedIds.add(alert.alertId);
            if (!first) sb.append(",");

            sb.append("{");
            sb.append("\"alertId\":\"").append(escapeJson(alert.alertId)).append("\",");
            sb.append("\"name\":\"").append(escapeJson(alert.name)).append("\",");
            sb.append("\"severity\":\"").append(escapeJson(alert.severity)).append("\",");
            sb.append("\"message\":\"").append(escapeJson(alert.message)).append("\",");
            sb.append("\"metric\":\"").append(escapeJson(alert.metric.or(""))).append("\",");
            sb.append("\"value\":").append(alert.value.or(0.0)).append(",");
            sb.append("\"source\":\"injected\",");
            sb.append("\"timestamp\":").append(alert.timestamp);
            sb.append("}");
            first = false;
        }
        // Cross-node UNION: include ALERT_INJECTED events from peer nodes via the replicated
        // log. Dedup by alertId so the originator's local entry is not duplicated.
        for (var injection : clusterWideInjectedAlerts(seenInjectedIds)) {
            if (!first) sb.append(",");

            sb.append("{");
            sb.append("\"alertId\":\"").append(escapeJson(injection.alertId())).append("\",");
            sb.append("\"name\":\"").append(escapeJson(injection.name())).append("\",");
            sb.append("\"severity\":\"").append(escapeJson(injection.severity())).append("\",");
            sb.append("\"message\":\"").append(escapeJson(injection.message())).append("\",");
            sb.append("\"metric\":\"")
              .append(escapeJson(injection.metric() == null
                                 ? ""
                                 : injection.metric()))
              .append("\",");
            sb.append("\"value\":").append(injection.value() == null
                                           ? 0.0
                                           : injection.value()).append(",");
            sb.append("\"source\":\"injected\",");
            sb.append("\"timestamp\":").append(injection.timestamp() == null
                                               ? 0L
                                               : injection.timestamp());
            sb.append("}");
            first = false;
        }

        sb.append("]");

        return sb.toString();
    }

    private List<AlertView> clusterWideInjectedAlerts(java.util.Set<String> seenIds) {
        // Legacy sync path for `activeAlertsAsJson()`. Returns empty — the cluster-wide read
        // requires Promise composition (see `activeAlertsAsList()` which is the async replacement).
        // `activeAlertsAsJson()` is being phased out per the AlertView migration note at line 427.
        return java.util.List.of();
    }

    @MessageReceiver
    public void onAllInstancesFailed(SliceFailureEvent.AllInstancesFailed event) {
        var alertKey = sliceFailureKey(event.artifact(), event.method());
        var alert = new SliceFailureAlert(event.artifact(),
                                          event.method(),
                                          event.lastError(),
                                          event.attemptedNodes(),
                                          event.requestId(),
                                          event.timestamp());
        // A repeated report of an alert still active (the detector lost and regained its verdict) is not a new alert.
        if (Option.option(activeSliceFailureAlerts.putIfAbsent(alertKey, alert)).isEmpty()) {
            forwardSliceFailureAlert(alertKey, alert);
        }

        addSliceFailureToHistory(event);
        log.error("[requestId={}] CRITICAL: All instances failed for {}.{} - {} nodes attempted: {}",
                  event.requestId(),
                  event.artifact(),
                  event.method(),
                  event.attemptedNodes().size(),
                  event.lastError().map(Cause::message).or("unknown error"));
    }

    @Contract
    @MessageReceiver
    public void onAllInstancesFailureEnded(SliceFailureEvent.AllInstancesFailureEnded event) {
        log.info("All-instances failure of {}.{} ended: {}", event.artifact(), event.method(), event.ending());
        clearSliceFailureAlert(event.artifact(), event.method());
    }

    private static String sliceFailureKey(Artifact artifact, MethodName method) {
        return "slice.all_failed:" + artifact.asString() + "/" + method.name();
    }

    /// Same outbound hop and failure rule as [#forwardThresholdAlert]. FER: an undeliverable webhook leaves the
    /// alert recorded and listed; the forwarder's own retries are the only retries.
    @Contract
    private void forwardSliceFailureAlert(String alertKey, SliceFailureAlert alert) {
        var outbound = AlertEvent.SliceFailureAlert.sliceFailureAlert(alertKey,
                                                                      alert.artifact(),
                                                                      alert.method(),
                                                                      alert.requestId(),
                                                                      alert.attemptedNodes(),
                                                                      alert.lastError()
                                                                           .map(Cause::clientMessage)
                                                                           .or("unknown error"));

        alertForwarder.onPresent(forwarder -> forwarder.forward(outbound)
                                                       .onFailure(cause -> log.error("Failed to forward slice failure alert {}: {}",
                                                                                     alertKey,
                                                                                     cause.message())));
    }

    private static AlertView sliceFailureView(String alertKey, SliceFailureAlert alert) {
        return new AlertView(alertKey,
                             "slice.all_failed",
                             AlertEvent.Severity.CRITICAL.name(),
                             "All instances failed for " + alert.artifact().asString() + "." + alert.method().name(),
                             "slice_failure",
                             null,
                             null,
                             null,
                             null,
                             alert.triggeredAt(),
                             alert.triggeredAt());
    }

    private final Map<String, SliceFailureAlert> activeSliceFailureAlerts = new ConcurrentHashMap<>();

    private final LinkedBlockingDeque<SliceFailureHistoryEntry> sliceFailureHistory = new LinkedBlockingDeque<>(MAX_SLICE_FAILURE_HISTORY);

    private void addSliceFailureToHistory(SliceFailureEvent.AllInstancesFailed event) {
        var entry = new SliceFailureHistoryEntry(event.timestamp(),
                                                 event.requestId(),
                                                 event.artifact().asString(),
                                                 event.method().name(),
                                                 event.attemptedNodes().stream().map(NodeId::id).toList(),
                                                 event.lastError().map(Cause::clientMessage).or("unknown"));

        while (!sliceFailureHistory.offerLast(entry)) {
            sliceFailureHistory.pollFirst();
        }
    }

    public List<SliceFailureAlert> getActiveSliceFailureAlerts() {
        return List.copyOf(activeSliceFailureAlerts.values());
    }

    /// Hard cap on retained node-health alerts. `activeNodeHealthAlerts` is keyed by the FAILED node's
    /// id, and CTM auto-heal mints a FRESH random id for a replacement rather than reusing the departed
    /// one, so an id-exact clear can never match a replaced node. Without a bound, every replacement
    /// under churn would add a permanent entry, growing heap and the `/api/alerts` payload without
    /// limit. Mirrors the `MAX_SLICE_FAILURE_HISTORY` bound on `sliceFailureHistory`.
    private static final int MAX_NODE_HEALTH_ALERTS = 64;

    /// Membership-event causes that mean the node ANNOUNCED its departure rather than died.
    ///
    /// **`SwimDeparted` is NOT in this set, and putting it here was a blocking regression.** Round 2 of
    /// #926 included it on the strength of `MembershipFsm.onSwimDeparted`'s docstring ("SWIM reported
    /// `id` DEPARTED gracefully") — a comment that contradicts its own producer.
    /// `SwimProtocol.emitFaultyEdgePair` delivers `FaultyObserved` and `DepartedObserved` **as a pair at
    /// the FAULTY edge**, because "FAULTY IS confirmed death (canonical SWIM) … The death broadcast
    /// therefore fires AT the FAULTY edge" — deliberately, to cut `NODE_FAILED` latency inside the 60s
    /// SLO. `DepartedObserved` routes to `onSwimDeparted` (`AetherNode:4968`), which dispatches
    /// `SwimDeparted`. **So `SwimDeparted` is SWIM's death broadcast and is the PRIMARY crash path**,
    /// not a graceful goodbye: with it in this set, `kill -9` raised no CRITICAL alert at all.
    ///
    /// That is precisely the failure [`#onNodeFailed`] warns against one paragraph down — suppressing a
    /// real failure re-creates the defect #926 exists to remove — reached by trusting a docstring
    /// instead of its producer.
    ///
    /// `DrainRequested` alone is sound: it is raised only by the operator/controller drain command, and
    /// nothing in SWIM's failure detection produces it. **Do not add a cause here without tracing it to
    /// the code that RAISES it.** A graceful shutdown that is not operator-driven is currently
    /// indistinguishable from a crash at this layer, so it stays noisy — noisy beats silent on a
    /// failure-detection surface, and no signal SWIM carries can separate them.
    private static final java.util.Set<String> GRACEFUL_DEPARTURE_CAUSES = java.util.Set.of("DrainRequested");

    /// Active node-health alerts, keyed by [`AlertEvent.NodeHealthAlert#alertId`] (derived from the
    /// failed node id). Per-node local state — never replicated, never consensus-backed — which is
    /// precisely why it survives the conditions of #926. Bounded by [`#MAX_NODE_HEALTH_ALERTS`].
    private final Map<String, AlertEvent.NodeHealthAlert> activeNodeHealthAlerts = new ConcurrentHashMap<>();

    /// Insertion order for [`#activeNodeHealthAlerts`], oldest first — the eviction order.
    ///
    /// Round 2 ordered eviction by `min(timestamp)`. That was both unpinned (flipping it to `max` left
    /// the suite green, since the bound test asserted only size) and **unpinnable**: alerts raised in a
    /// tight loop share a `System.currentTimeMillis()` value, so "oldest" was not even well defined.
    /// An insertion queue makes the order deterministic and therefore assertable.
    private final java.util.concurrent.ConcurrentLinkedQueue<String> nodeHealthAlertOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /// Node ids observed announcing a graceful departure, with the record stamps and the settled ids that order them
    /// against each life's DEAD edge (#3858 round 2). Bounded by [`#MAX_NODE_HEALTH_ALERTS`]; when full, new marks are
    /// DROPPED rather than evicting, so the failure mode is a spurious CRITICAL alert and never a suppressed one.
    private final DepartureMarks departureMarks = DepartureMarks.departureMarks(MAX_NODE_HEALTH_ALERTS);

    /// Feed for `MembershipFsm` transitions (#926 round 2). Records that `nodeId` announced a departure,
    /// so the DEAD edge that follows can be told apart from a crash.
    ///
    /// The DEAD edge itself cannot make that distinction — a graceful `SwimDeparted` and a drain both
    /// reach DEAD through the same `Stopped` transition a failure does — so without this every rolling
    /// restart raised a CRITICAL node-health alert on every surviving node. An alert surface that fires
    /// CRITICAL during routine planned operations gets muted, and a muted alert is the same end state
    /// as the silence #926 exists to fix, reached from the opposite direction.
    ///
    /// Ordering is guaranteed, and by a different mechanism than round 2 claimed. The earlier note said
    /// the transition and confirmed-departure emissions share one `emissions` list; **that is false** —
    /// the two arrive from SEPARATE dispatches (e.g. `DrainRequested` then `Stopped`), each building
    /// its own list. What actually holds the order is `MemberTracking.dispatch`, which runs
    /// `synchronized (transitionGuard) { applyEvent(event).forEach(Runnable::run) }`: every dispatch for
    /// a member is serialised on that member's guard and runs its staged fan-out synchronously before
    /// returning, so an earlier dispatch's transition record has always run before a later dispatch's
    /// DEAD hooks. **Recorded precisely because a guarantee resting on a fictional mechanism cannot be
    /// re-checked when the code moves** — if that fan-out ever becomes asynchronous, this ordering is
    /// what breaks, and the guard is where to look.
    ///
    /// Within a single dispatch the order is also fixed: `applyEvent` stages the calls "in the exact
    /// order the pre-#929 inline code fired them (transition, JOINED delta, DEPARTING hook,
    /// DEPARTING-recovery hook, then the DEAD hooks)".
    @Contract
    public void noteMembershipTransition(NodeId nodeId, String cause) {
        if (GRACEFUL_DEPARTURE_CAUSES.contains(cause)) {
            departureMarks.announceFromEdge(nodeId, System.currentTimeMillis());
        }
    }

    /// How long a node must stay absent from every drain record, while reporting itself READY, before a mark
    /// the record created is dropped (#2014). The drain set is LEADER-LOCAL (`DrainCommandRegistry`, in memory,
    /// not committed), so after a leader change the new leader's pings omit a drainee that is still draining.
    public static final long DRAIN_OMISSION_GRACE_MS = 30_000L;

    /// Feed from a DRAIN RECORD: the leader's broadcast drain set on every authoritative ping (empty set
    /// included), and the leader's own registry on its tick (#2014). The mark keys on that record, never on
    /// a membership edge or a clock: run 2 showed a SWIM incarnation refutation clearing it mid-drain, and run 3
    /// showed a 30 s clock expiring it before a follower's DEAD edge, which lags the drainee's halt by ~50 s.
    ///
    /// Marks every node in `drainSet` (never `self`). The mark's lifecycle is ordered against the DEAD edge of the node's life by
    /// [`DepartureMarks`] (#3858 round 2): the DEAD edge's consumer settles the id and nothing re-creates a mark after it, and a
    /// record that names a node whose DEAD edge is still in flight marks it, so the consumer reads a planned departure. `holdsDead`
    /// is the observer's FSM holding the node `Dead`: it never refuses a mark (the FSM changes the state before its DEAD hooks run,
    /// so it says nothing about whether the consumer ran); it only tells a settled id that the FSM has moved on to a later life.
    ///
    /// A mark the record created is dropped only on POSITIVE evidence that the drain is over: the node is absent from the record for
    /// [`#DRAIN_OMISSION_GRACE_MS`], `drainEnded` holds, and `holdsDead` does not (a `Dead` node whose mark is still held is the DEAD
    /// edge in flight, #2315 F4). `drainEnded` is read from state and is one of two facts: the node reports itself READY (alive,
    /// responsive, not draining), or the observer's FSM holds no tracking of it and no retiring one (no DEAD edge, hence no departure
    /// notification, will ever come for it, #2315 L5; `MembershipFsm#noDeadEdgePending`), read inside the marks' monitor.
    ///
    /// A drainee that halted reports nothing, so its mark stays until its DEAD edge consumes it; a cancelled drain returns the node to
    /// READY, so a later real crash of it alerts.
    @Contract
    public void observeDrainSet(java.util.Set<NodeId> drainSet,
                                NodeId self,
                                long nowMs,
                                Predicate<NodeId> drainEnded,
                                Predicate<NodeId> holdsDead) {
        drainSet.stream()
                .filter(id -> !id.equals(self))
                .forEach(id -> departureMarks.announceFromRecord(id, nowMs, holdsDead));
        departureMarks.known()
                      .stream()
                      .filter(id -> !drainSet.contains(id))
                      .forEach(id -> departureMarks.expire(id, nowMs, DRAIN_OMISSION_GRACE_MS, drainEnded, holdsDead));
    }

    /// How many distinct nodes this observer holds drain tracking for, as announced-departure marks (#2315; the record
    /// timestamps live and die with their marks, #3858 round 2). Bounded by the nodes named in a drain record that have not yet reached DEAD or
    /// reported READY again, so it is at most the live nodes plus the drains in flight.
    public int trackedDrainNodes() {
        return departureMarks.trackedCount();
    }

    /// Whether this node holds an announced-departure mark for `nodeId` (#2014). A NON-consuming read, for diagnostics and
    /// tests: the DEAD edge's routing reads the answer of [`#onNodeFailed`], which consumes the mark. The mark is fed by the local FSM's `DrainRequested` edge AND by the leader's
    /// broadcast drain set, so a follower that never saw `DrainRequested` still holds it.
    @Contract
    public boolean hasAnnouncedDeparture(NodeId nodeId) {
        return departureMarks.isMarked(nodeId);
    }

    /// Raise a node-health alert for a confirmed member death (#926).
    ///
    /// Invoked from the ungated `MembershipFsm` DEAD edge on EVERY node that confirms the death, so it
    /// is reachable with no leader and no quorum. Node health previously had no alerting path at all:
    /// `AlertEvent` carried only threshold, slice-failure and resolved variants, and repo-wide
    /// "unhealthy" in `aether/node/src/main` appeared twice, both rendering a status string into an
    /// HTTP response.
    ///
    /// GUARANTEE: **at-most-one active alert per ABRUPTLY departed node, per observing node.** The map
    /// key is derived from the failed node alone, so a repeated observation of the same death replaces
    /// rather than accumulates — idempotent, needing no dedup token and no coordination. Each node keeps
    /// its own map, so there is no cross-node duplication to reconcile: the alert is a local judgment
    /// about a remote peer, exposed on the observing node's own `/api/alerts`.
    ///
    /// A departure this node saw ANNOUNCED (see [`#noteMembershipTransition`]) is logged at INFO and
    /// raises NO alert. The mark is CONSUMED on read, so a node that gracefully departs, rejoins and
    /// later crashes still alerts on the crash. **The bias is deliberate and one-directional:** an
    /// unmarked departure always alerts, so a missed or dropped mark costs a spurious CRITICAL, never a
    /// silent one. Suppressing a real failure would re-create the defect this ticket exists to remove.
    ///
    /// Cleared by [`#clearNodeHealthAlert`] when the node rejoins, i.e. when the membership FSM that raised
    /// this alert re-admits it. Raising without clearing would leave a permanently red signal, which trains an
    /// operator to ignore the surface.
    ///
    /// Forwarded to the configured webhooks once per raise on each observing node (#4061): every node that confirms
    /// the death raises, and so sends, its own alert, told apart by `observedBy`.
    ///
    /// Returns whether the departure was ANNOUNCED. The consume is the one decision point, so the departure notifier routes its
    /// event by this answer and not by a separate read of the mark (#3858 round 2).
    @Contract
    public boolean onNodeFailed(NodeId failed, NodeId observedBy) {
        // #2315: the DEAD edge ends the node's drain tracking. A drainee that halted never reports READY again, so the
        // age-out alone would keep its record stamp for the life of this process. #3858 round 2: one step consumes the mark
        // and settles the id, so no record re-creates a mark after this consumer ran, and the answer routes the departure.
        if (departureMarks.settle(failed)) {
            log.info("Node {} departed gracefully (announced; observed by {}) — no alert raised",
                     failed.id(),
                     observedBy.id());

            return true;
        }

        var alert = AlertEvent.NodeHealthAlert.nodeFailed(failed, observedBy);
        // #4061: only a new raise is forwarded; a re-observation replaces the listed entry and sends nothing.
        if (activeNodeHealthAlerts.put(alert.alertId(), alert) == null) {
            nodeHealthAlertOrder.add(alert.alertId());
            forwardNodeHealthAlert(alert);
        }

        evictOldestNodeHealthAlertIfOverCap();
        log.error("CRITICAL: node {} confirmed failed (observed by {}) — cluster membership degraded",
                  failed.id(),
                  observedBy.id());

        return false;
    }

    /// Same outbound hop and failure rule as [#forwardThresholdAlert]. FER: an undeliverable webhook leaves the
    /// alert recorded and listed; the forwarder's own retries are the only retries.
    @Contract
    private void forwardNodeHealthAlert(AlertEvent.NodeHealthAlert alert) {
        alertForwarder.onPresent(forwarder -> forwarder.forward(alert)
                                                       .onFailure(cause -> log.error("Failed to forward node-health alert {}: {}",
                                                                                     alert.alertId(),
                                                                                     cause.message())));
    }

    /// Drop the OLDEST-INSERTED alerts once the map exceeds [`#MAX_NODE_HEALTH_ALERTS`]. A replaced
    /// node's alert can never be cleared by id (the replacement carries a new one), so the bound — not
    /// the clear path — is what keeps this map finite under sustained churn. Oldest-first is the
    /// deliberate direction: the most recent failures are the ones an operator is still acting on.
    private void evictOldestNodeHealthAlertIfOverCap() {
        while (activeNodeHealthAlerts.size() > MAX_NODE_HEALTH_ALERTS) {
            var oldest = nodeHealthAlertOrder.poll();

            if (oldest == null) {
                return;
            }

            activeNodeHealthAlerts.remove(oldest);
        }
    }

    /// Resolve the node-health alert for `rejoined` (#926). Wired to the membership FSM's edge INTO `Member`
    /// (`MembershipAssembly`), the same ungated per-node FSM whose DEAD edge raised it, so recovery is exactly as
    /// reachable as the failure it clears and reverses the same verdict. A no-op when no alert is active for that
    /// node.
    ///
    /// #2061: it was wired to the transport `PeerJoined` handshake, and a handshake is not a rejoin. A node whose
    /// SWIM traffic is lost but whose QUIC Hello still passes re-dials the observer that just dropped its link, the
    /// transport re-admits it (configured core), and the alert was resolved 130 ms after it was raised, while the
    /// observer's FSM still held the node DEAD and its replacement was being provisioned. The DEAD edge fires once,
    /// so nothing re-raised it: an unplanned death with no operator alert. The drain marks still end on the
    /// handshake ([`#forgetDepartureMarks`]); losing one early costs a spurious CRITICAL, never a silent one.
    ///
    /// This clear is id-exact and therefore CANNOT resolve a CTM-replaced node, whose replacement boots
    /// under a freshly minted random id. That case is handled by the bound above, not here; the honest
    /// statement is that a replaced node's alert ages out under churn rather than being resolved.
    @Contract
    public void clearNodeHealthAlert(NodeId rejoined) {
        nodeHealthAlertOrder.remove(AlertEvent.NodeHealthAlert.alertId(rejoined));
        Option.option(activeNodeHealthAlerts.remove(AlertEvent.NodeHealthAlert.alertId(rejoined))).onPresent(cleared -> log.info("Node-health alert resolved for {} — node rejoined (was: {})",
                                                                                                                                 rejoined.id(),
                                                                                                                                 cleared.reason()));
    }

    /// Drop the announced-departure marks for `reconnected` (#926), wired to the transport `PeerJoined` handshake
    /// that used to clear them together with the alert. The alert itself is NOT resolved here (#2061, see
    /// [`#clearNodeHealthAlert`]).
    ///
    /// #3858 round 2: a handshake is not evidence that the life's DEAD edge is over. A node whose handshake lands while that edge is
    /// pending or in flight is still to die on this observer, and dropping its mark there turns a planned departure into a CRITICAL
    /// alert. `noEdgePending` is the caller's proof that no DEAD edge can come for the node (`MembershipFsm#noDeadEdgePending`), read inside the marks' monitor;
    /// without it the mark stays, and its own consumer or the age-out ends it.
    @Contract
    public void forgetDepartureMarks(NodeId reconnected, Predicate<NodeId> noEdgePending) {
        departureMarks.endOnHandshake(reconnected, noEdgePending);
    }

    /// The consumer of a NEVER-REACHABLE death (`NodeDepartureNotifier#onNeverJoined`, #2315): that death raises no node-health
    /// alert, so the mark ends there instead of in [`#onNodeFailed`]. Like it, the consume settles the id, so nothing re-creates a mark
    /// after the DEAD edge ran (#3858 round 2).
    @Contract
    public void consumeDepartureMarks(NodeId departed) {
        departureMarks.settle(departed);
    }

    /// #1564: resolve every injected alert named `name`. For a node-raised alert whose condition has cleared (the
    /// `cluster-events-registration-refused` refusal, once a corrected cluster config commits the stream), so the
    /// alert does not outlive its cause on `/api/alerts/active`. Returns how many were resolved.
    @Contract
    public int clearInjected(String name) {
        var resolved = injectedAlerts.values()
                                     .stream()
                                     .filter(alert -> alert.name()
                                                           .equals(name))
                                     .map(InjectedAlert::alertId)
                                     .toList();

        resolved.forEach(injectedAlerts::remove);
        if (!resolved.isEmpty()) {
            log.info("Resolved {} injected alert(s) named {}", resolved.size(), name);
        }

        return resolved.size();
    }

    public List<AlertEvent.NodeHealthAlert> getActiveNodeHealthAlerts() {
        return List.copyOf(activeNodeHealthAlerts.values());
    }

    public void clearSliceFailureAlert(Artifact artifact, MethodName method) {
        activeSliceFailureAlerts.remove(sliceFailureKey(artifact, method));
        log.info("Cleared slice failure alert for {}.{}", artifact, method);
    }

    @SuppressWarnings("JBCT-PAT-01")
    public String sliceFailureAlertsAsJson() {
        var sb = new StringBuilder();

        sb.append("[");
        boolean first = true;

        for (var alert : activeSliceFailureAlerts.values()) {
            if (!first) sb.append(",");

            sb.append("{");
            sb.append("\"type\":\"SLICE_ALL_INSTANCES_FAILED\",");
            sb.append("\"severity\":\"CRITICAL\",");
            sb.append("\"artifact\":\"").append(escapeJson(alert.artifact.asString())).append("\",");
            sb.append("\"method\":\"").append(escapeJson(alert.method.name())).append("\",");
            sb.append("\"requestId\":\"").append(escapeJson(alert.requestId)).append("\",");
            sb.append("\"attemptedNodes\":[");
            boolean firstNode = true;

            for (var nodeId : alert.attemptedNodes) {
                if (!firstNode) sb.append(",");

                sb.append("\"").append(escapeJson(nodeId.id())).append("\"");
                firstNode = false;
            }

            sb.append("],");
            sb.append("\"lastError\":\"")
              .append(escapeJson(alert.lastError.map(Cause::clientMessage).or("unknown")))
              .append("\",");
            sb.append("\"timestamp\":").append(alert.triggeredAt);
            sb.append("}");
            first = false;
        }

        sb.append("]");

        return sb.toString();
    }

    @SuppressWarnings("JBCT-PAT-01")
    public String sliceFailureHistoryAsJson() {
        var sb = new StringBuilder();

        sb.append("[");
        boolean first = true;

        for (var entry : sliceFailureHistory) {
            if (!first) sb.append(",");

            sb.append("{");
            sb.append("\"timestamp\":").append(entry.timestamp).append(",");
            sb.append("\"requestId\":\"").append(escapeJson(entry.requestId)).append("\",");
            sb.append("\"artifact\":\"").append(escapeJson(entry.artifact)).append("\",");
            sb.append("\"method\":\"").append(escapeJson(entry.method)).append("\",");
            sb.append("\"attemptedNodes\":[");
            boolean firstNode = true;

            for (var nodeId : entry.attemptedNodes) {
                if (!firstNode) sb.append(",");

                sb.append("\"").append(escapeJson(nodeId)).append("\"");
                firstNode = false;
            }

            sb.append("],");
            sb.append("\"lastError\":\"").append(escapeJson(entry.lastError)).append("\"");
            sb.append("}");
            first = false;
        }

        sb.append("]");

        return sb.toString();
    }

    private String escapeJson(String s) {
        return JsonText.escape(s);
    }

    public record SliceFailureAlert(Artifact artifact,
                                    MethodName method,
                                    Option<Cause> lastError,
                                    List<NodeId> attemptedNodes,
                                    String requestId,
                                    long triggeredAt) {}

    private record SliceFailureHistoryEntry(long timestamp,
                                            String requestId,
                                            String artifact,
                                            String method,
                                            List<String> attemptedNodes,
                                            String lastError) {}

    record Threshold(double warning, double critical) {
        Option<String> severity(double value) {
            if (value >= critical) return Option.option(SEVERITY_CRITICAL);

            if (value >= warning) return Option.option(SEVERITY_WARNING);

            return Option.none();
        }

        double forSeverity(String severity) {
            return SEVERITY_CRITICAL.equals(severity)
                   ? critical
                   : warning;
        }

        /// The value an active alert at `severity` must fall BELOW before it clears (#969).
        ///
        /// **The clamp is the load-bearing part, not the margin.** Without `max(..., warning)` a
        /// CRITICAL alert on a threshold pair closer together than the margin would clear beneath its
        /// own WARNING threshold and re-raise as WARNING on the same tick — manufacturing exactly the
        /// flapping the margin exists to damp. With it, an inversion is impossible for ANY operator
        /// configuration, which is what makes the margin's value a tunable default rather than a
        /// correctness constant.
        ///
        /// No clamp is needed for WARNING: there is no lower rung to invert into, so a WARNING alert
        /// clears at `warning * (1 - margin)` and the metric simply stops alerting.
        double clearPoint(String severity, double margin) {
            var damped = forSeverity(severity) * (1.0 - margin);

            return SEVERITY_CRITICAL.equals(severity)
                   ? Math.max(damped, warning)
                   : damped;
        }
    }

    private record ActiveAlert(String metric,
                               NodeId nodeId,
                               double value,
                               double threshold,
                               String severity,
                               long triggeredAt) {}

    private record AlertHistoryEntry(long timestamp,
                                     String metric,
                                     String nodeId,
                                     double value,
                                     String severity,
                                     String status) {}

    private record InjectedAlert(String alertId,
                                 String name,
                                 String severity,
                                 String message,
                                 Option<String> metric,
                                 Option<Double> value,
                                 long timestamp) {}
}
