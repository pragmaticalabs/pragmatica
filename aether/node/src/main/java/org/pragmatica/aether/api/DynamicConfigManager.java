// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.Map;

import org.pragmatica.config.DynamicConfigurationProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.config.toml.PrintedKey.printedKey;


@SuppressWarnings("JBCT-RET-01")
public class DynamicConfigManager {
    private static final Logger log = LoggerFactory.getLogger(DynamicConfigManager.class);
    /// The name of a listener registered without one.
    private static final String UNNAMED_LISTENER = "unnamed";

    private final ClusterNode<KVCommand<AetherKey>> clusterNode;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final DynamicConfigurationProvider provider;
    private final NodeId self;
    private final List<AppliedListener> appliedListeners = new CopyOnWriteArrayList<>();
    /// The two scopes of a dotted key are separate layers (#2756): the overlay holds, per key, the node-scoped value
    /// if present, else the cluster-wide one - never whichever arrived last. A put or remove changes only its own
    /// layer, then the overlay entry is recomputed from both. Both maps are guarded by `layerLock`; the lock is held
    /// across the overlay write so the overlay always follows the layers in the order they changed.
    private final Object layerLock = new Object();
    private final Map<String, String> clusterLayer = new HashMap<>();
    private final Map<String, String> nodeLayer = new HashMap<>();

    /// A registered applied-listener, under the name its registration gave it.
    private record AppliedListener(String name, Consumer<String> listener) {
        static AppliedListener appliedListener(String name, Consumer<String> listener) {
            return new AppliedListener(name, listener);
        }
    }

    private DynamicConfigManager(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 DynamicConfigurationProvider provider,
                                 NodeId self) {
        this.clusterNode = clusterNode;
        this.kvStore = kvStore;
        this.provider = provider;
        this.self = self;
    }

    public static DynamicConfigManager dynamicConfigManager(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                                            KVStore<AetherKey, AetherValue> kvStore,
                                                            DynamicConfigurationProvider provider,
                                                            NodeId self) {
        var manager = new DynamicConfigManager(clusterNode, kvStore, provider, self);

        manager.loadFromKvStore();

        return manager;
    }

    private void loadFromKvStore() {
        kvStore.forEach(ConfigKey.class, ConfigValue.class, this::loadConfig);
        log.info("Loaded {} config overrides from KV-Store",
                 provider.overlayMap().size());
    }

    private void loadConfig(ConfigKey key, ConfigValue value) {
        if (shouldApply(key)) {
            putLayered(key, value.value());
            log.debug("Loaded config from KV-Store: {}={}",
                      printedKey(key.key()),
                      redactIfSensitive(key.key(), value.value()));
        }
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onConfigPut(ValuePut<ConfigKey, ConfigValue> valuePut) {
        var configKey = valuePut.cause().key();
        var configValue = valuePut.cause().value();

        if (shouldApply(configKey)) {
            putLayered(configKey, configValue.value());
            log.debug("Config updated from cluster: {}={}",
                      printedKey(configKey.key()),
                      redactIfSensitive(configKey.key(), configValue.value()));
            notifyApplied(configKey.key());
        }
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onConfigRemove(ValueRemove<ConfigKey, ConfigValue> valueRemove) {
        var configKey = valueRemove.cause().key();

        if (shouldApply(configKey)) {
            removeLayered(configKey);
            log.debug("Config removed from cluster: {}", printedKey(configKey.key()));
            notifyApplied(configKey.key());
        }
    }

    /// #381 — called with the dotted config key AFTER the overlay provider has applied a committed
    /// put or remove that this node honours, so a listener reading through the provider sees the new
    /// value. The node registers `NodeDeploymentManager::onConfigChanged` here; the initial KV load at
    /// construction does not notify (no slice is registered before activation).
    public void onApplied(Consumer<String> listener) {
        onApplied(UNNAMED_LISTENER, listener);
    }

    /// As [#onApplied(Consumer)], under `name`: the registration is recorded, so the order the listeners run in can be read at runtime
    /// ([#appliedListenerNames]) instead of inferred from the order of the source text that registers them (v-2643 finding 3).
    public void onApplied(String name, Consumer<String> listener) {
        appliedListeners.add(AppliedListener.appliedListener(name, listener));
    }

    /// The names of the applied-listeners in the order they run: the order they were registered in.
    public List<String> appliedListenerNames() {
        return appliedListeners.stream()
                               .map(AppliedListener::name)
                               .toList();
    }

    /// Runs on the KV applier thread, which holds `KVStore.mutationLock`. Every listener call is total: a listener
    /// that throws is logged and the next one still runs, and nothing surfaces in the KV router's dispatch (the
    /// overlay write this follows has already happened). A `VirtualMachineError` is rethrown by `Result.lift`.
    private void notifyApplied(String key) {
        for (var applied : appliedListeners) {
            Result.lift(Causes::fromThrowable,
                        () -> applied.listener()
                                     .accept(key))
                  .onFailure(cause -> log.error("Config applied-listener failed for {}: {}",
                                                printedKey(key),
                                                cause.message()));
        }
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> setConfig(String key, String value) {
        var configKey = ConfigKey.forKey(key);
        var configValue = ConfigValue.configValue(key, value);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Put<>(configKey, configValue);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportConfigSet(key, value))
                          .onFailure(cause -> log.error("Failed to persist config {}: {}",
                                                        printedKey(key),
                                                        cause.message()));
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> setNodeConfig(String key, String value, NodeId nodeId) {
        var configKey = ConfigKey.forKey(key, nodeId);
        var configValue = ConfigValue.configValue(key, value);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Put<>(configKey, configValue);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportNodeConfigSet(key, value, nodeId))
                          .onFailure(cause -> log.error("Failed to persist node config {} for {}: {}",
                                                        printedKey(key),
                                                        nodeId.id(),
                                                        cause.message()));
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> removeConfig(String key) {
        var configKey = ConfigKey.forKey(key);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Remove<>(configKey);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportConfigRemoved(key))
                          .onFailure(cause -> log.error("Failed to persist config removal {}: {}",
                                                        printedKey(key),
                                                        cause.message()));
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> removeNodeConfig(String key, NodeId nodeId) {
        var configKey = ConfigKey.forKey(key, nodeId);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Remove<>(configKey);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportNodeConfigRemoved(key, nodeId))
                          .onFailure(cause -> log.error("Failed to persist node config removal {} for {}: {}",
                                                        printedKey(key),
                                                        nodeId.id(),
                                                        cause.message()));
    }

    public Map<String, String> overrides() {
        return provider.overlayMap();
    }

    public String allConfigAsJson() {
        return mapToJson(provider.asMap());
    }

    public String overridesAsJson() {
        return mapToJson(provider.overlayMap());
    }

    // The overlay is written only by the commit's own onConfigPut/onConfigRemove (inside KVStore.mutate, before the
    // apply promise resolves). These continuations used to write it a second time, after the fact, which could
    // resurrect a value a later commit had already replaced - silently, without notifying any listener.
    private Unit reportConfigSet(String key, String value) {
        log.info("Config set and persisted: {}={}", printedKey(key), redactIfSensitive(key, value));

        return Unit.unit();
    }

    private Unit reportNodeConfigSet(String key, String value, NodeId nodeId) {
        log.info("Node config set and persisted: {}={} for node {}",
                 printedKey(key),
                 redactIfSensitive(key, value),
                 nodeId.id());

        return Unit.unit();
    }

    private Unit reportConfigRemoved(String key) {
        log.info("Config removed and persisted: {}", printedKey(key));

        return Unit.unit();
    }

    private Unit reportNodeConfigRemoved(String key, NodeId nodeId) {
        log.info("Node config removed and persisted: {} for node {}", printedKey(key), nodeId.id());

        return Unit.unit();
    }

    private void putLayered(ConfigKey configKey, String value) {
        synchronized (layerLock) {
            layerOf(configKey).put(configKey.key(), value);
            reconcileOverlay(configKey.key());
        }
    }

    private void removeLayered(ConfigKey configKey) {
        synchronized (layerLock) {
            layerOf(configKey).remove(configKey.key());
            reconcileOverlay(configKey.key());
        }
    }

    private Map<String, String> layerOf(ConfigKey configKey) {
        return configKey.isClusterWide()
               ? clusterLayer
               : nodeLayer;
    }

    /// Caller holds `layerLock`. The overlay entry becomes the effective value of the two layers, or is dropped when neither holds one.
    private void reconcileOverlay(String dottedKey) {
        effectiveValue(dottedKey).onPresent(value -> provider.put(dottedKey, value))
                      .onEmpty(() -> provider.remove(dottedKey));
    }

    private Option<String> effectiveValue(String dottedKey) {
        return Option.option(nodeLayer.get(dottedKey)).orElse(() -> Option.option(clusterLayer.get(dottedKey)));
    }

    private boolean shouldApply(ConfigKey configKey) {
        if (configKey.isClusterWide()) {
            return true;
        }

        return configKey.nodeScope()
                        .filter(self::equals)
                        .isPresent();
    }

    private String mapToJson(Map<String, String> map) {
        var sb = new StringBuilder();

        sb.append("{");
        boolean first = true;

        for (var entry : map.entrySet()) {
            if (!first) sb.append(",");

            sb.append("\"")
              .append(escapeJson(entry.getKey()))
              .append("\":\"")
              .append(escapeJson(redactIfSensitive(entry.getKey(),
                                                   entry.getValue())))
              .append("\"");
            first = false;
        }

        sb.append("}");

        return sb.toString();
    }

    // RET-06: defensive null-coalescing when serializing a possibly-absent string field to JSON.
    @SuppressWarnings("JBCT-RET-06")
    private String escapeJson(String s) {
        if (s == null) return "";

        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
                .replace("\b", "\\b")
                .replace("\f", "\\f");
    }

    private static String redactIfSensitive(String key, String value) {
        var lower = key.toLowerCase(Locale.ROOT);

        if (lower.contains("password") || lower.contains("secret") || lower.contains("key") || lower.contains("token")) {
            return "***REDACTED***";
        }

        return value;
    }
}
