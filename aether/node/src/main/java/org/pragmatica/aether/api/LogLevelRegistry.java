// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@SuppressWarnings("JBCT-RET-01")
public class LogLevelRegistry {
    private static final Logger log = LoggerFactory.getLogger(LogLevelRegistry.class);

    private final ClusterNode<KVCommand<AetherKey>> clusterNode;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Map<String, String> registry = new ConcurrentHashMap<>();

    private LogLevelRegistry(ClusterNode<KVCommand<AetherKey>> clusterNode, KVStore<AetherKey, AetherValue> kvStore) {
        this.clusterNode = clusterNode;
        this.kvStore = kvStore;
    }

    public static LogLevelRegistry logLevelRegistry(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                                    KVStore<AetherKey, AetherValue> kvStore) {
        var registry = new LogLevelRegistry(clusterNode, kvStore);

        registry.loadFromKvStore();

        return registry;
    }

    // JBCT-RET-08: standalone (no-cluster) construction — clusterNode absent by design
    @SuppressWarnings("JBCT-RET-08")
    public static LogLevelRegistry readOnly(KVStore<AetherKey, AetherValue> kvStore) {
        var registry = new LogLevelRegistry(null, kvStore);

        registry.loadFromKvStore();

        return registry;
    }

    private void loadFromKvStore() {
        kvStore.forEach(LogLevelKey.class, LogLevelValue.class, this::loadLevel);
        log.info("Loaded {} log level overrides from KV-Store", registry.size());
    }

    private void loadLevel(LogLevelKey key, LogLevelValue value) {
        registry.put(key.loggerName(), value.level());
        applyLevel(key.loggerName(), value.level());
        log.debug("Loaded log level from KV-Store: {} -> {}",
                  key.loggerName(),
                  value.level());
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> setLevel(String loggerName, String level) {
        var key = LogLevelKey.forLogger(loggerName);
        var value = LogLevelValue.logLevelValue(loggerName, level);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Put<>(key, value);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportLevelSet(loggerName, level))
                          .onFailure(cause -> log.error("Failed to persist log level for {}: {}",
                                                        loggerName,
                                                        cause.message()));
    }

    @SuppressWarnings("unchecked")
    public Promise<Unit> resetLevel(String loggerName) {
        var key = LogLevelKey.forLogger(loggerName);
        var command = (KVCommand<AetherKey>)(KVCommand<?>) new KVCommand.Remove<>(key);

        return clusterNode.<Unit> apply(List.of(command))
                          .map(_ -> reportLevelReset(loggerName))
                          .onFailure(cause -> log.error("Failed to persist log level removal for {}: {}",
                                                        loggerName,
                                                        cause.message()));
    }

    public Map<String, String> allLevels() {
        return Map.copyOf(registry);
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onLogLevelPut(ValuePut<LogLevelKey, LogLevelValue> valuePut) {
        var logLevelKey = valuePut.cause().key();
        var logLevelValue = valuePut.cause().value();

        registry.put(logLevelKey.loggerName(), logLevelValue.level());
        applyLevel(logLevelKey.loggerName(), logLevelValue.level());
        log.debug("Log level updated from cluster: {} -> {}",
                  logLevelKey.loggerName(),
                  logLevelValue.level());
    }

    @MessageReceiver
    @SuppressWarnings("JBCT-RET-01")
    public void onLogLevelRemove(ValueRemove<LogLevelKey, LogLevelValue> valueRemove) {
        var logLevelKey = valueRemove.cause().key();

        registry.remove(logLevelKey.loggerName());
        resetLogLevel(logLevelKey.loggerName());
        log.debug("Log level reset from cluster: {}", logLevelKey.loggerName());
    }

    // The registry and the logger configuration are written only by the commit's own onLogLevelPut/onLogLevelRemove.
    // These continuations used to write them a second time, after the fact, which could resurrect a level a later
    // commit had already replaced (#2616; the DynamicConfigManager F4/W-9 hazard).
    private Unit reportLevelSet(String loggerName, String level) {
        log.info("Log level set for {}: {}", loggerName, level);

        return Unit.unit();
    }

    private Unit reportLevelReset(String loggerName) {
        log.info("Log level reset for {}", loggerName);

        return Unit.unit();
    }

    private static void applyLevel(String loggerName, String level) {
        Configurator.setLevel(loggerName, Level.toLevel(level));
    }

    private static void resetLogLevel(String loggerName) {
        Configurator.setLevel(loggerName, (Level) null);
    }
}
