// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.azure;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.DiscoveryProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.PeerInfo;
import org.pragmatica.aether.environment.PeerPortTag;
import org.pragmatica.cloud.azure.AzureClient;
import org.pragmatica.cloud.azure.api.ResourceRow;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.concurrent.StoppableThread;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;


public final class AzureDiscoveryProvider implements DiscoveryProvider {
    private static final Logger log = LoggerFactory.getLogger(AzureDiscoveryProvider.class);
    private static final String TAG_CLUSTER = "aether-cluster";
    private static final String TAG_PORT = "aether-port";
    private static final String TAG_ROLE = "aether-role";
    private static final String DEFAULT_ROLE = "core";

    private static final EnvironmentError NO_SELF_VM_NAME = EnvironmentError.operationNotSupported("registerSelf/deregisterSelf requires selfVmName");

    private final AzureClient client;
    private final String clusterName;
    private final Option<String> selfVmName;
    private final long pollIntervalMs;
    private final PeerPortTag portTag;
    private final StoppableThread watchThread = StoppableThread.stoppableThread();

    private AzureDiscoveryProvider(AzureClient client,
                                   String clusterName,
                                   Option<String> selfVmName,
                                   long pollIntervalMs,
                                   PeerPortTag portTag) {
        this.client = client;
        this.clusterName = clusterName;
        this.selfVmName = selfVmName;
        this.pollIntervalMs = pollIntervalMs;
        this.portTag = portTag;
    }

    public static AzureDiscoveryProvider azureDiscoveryProvider(AzureClient client, AzureEnvironmentConfig config) {
        return azureDiscoveryProvider(client, config, log::warn);
    }

    /// `warn` receives the report of an unreadable port tag; tests read it instead of the log.
    static AzureDiscoveryProvider azureDiscoveryProvider(AzureClient client,
                                                         AzureEnvironmentConfig config,
                                                         Consumer<String> warn) {
        return new AzureDiscoveryProvider(client,
                                          config.clusterName().map(ClusterName::value).or("default"),
                                          config.selfVmName(),
                                          config.discoveryPollIntervalMs(),
                                          PeerPortTag.peerPortTag(TAG_PORT, warn));
    }

    @Override
    public Promise<List<PeerInfo>> discoverPeers() {
        return client.queryResources(clusterQuery())
                     .map(this::toPeerInfoList)
                     .mapError(AzureDiscoveryProvider::toDiscoveryError);
    }

    @Override
    public Promise<Unit> watchPeers(Consumer<List<PeerInfo>> onChange) {
        var thread = Thread.ofVirtual().name("azure-discovery-watcher").start(() -> pollLoop(onChange));

        watchThread.set(thread);

        return Promise.success(unit());
    }

    @Override
    public Promise<Unit> stopWatching() {
        interruptWatchThread();

        return Promise.success(unit());
    }

    @Override
    public Promise<Unit> registerSelf(PeerInfo self) {
        return selfVmName.map(name -> applyRegistrationTags(name, self))
                         .or(NO_SELF_VM_NAME.promise());
    }

    @Override
    public Promise<Unit> deregisterSelf() {
        return selfVmName.map(this::clearTags)
                         .or(NO_SELF_VM_NAME.promise());
    }

    String clusterQuery() {
        return "Resources | where type == \"microsoft.compute/virtualmachines\""
             + " | where tags[\"" + TAG_CLUSTER
             + "\"] == \"" + clusterName
             + "\"";
    }

    private Promise<Unit> applyRegistrationTags(String vmName, PeerInfo self) {
        return client.updateTags(vmName,
                                 buildSelfTags(self))
                     .mapToUnit();
    }

    private Promise<Unit> clearTags(String vmName) {
        return client.updateTags(vmName,
                                 Map.of())
                     .mapToUnit();
    }

    private Map<String, String> buildSelfTags(PeerInfo self) {
        return Map.of(TAG_CLUSTER,
                      clusterName,
                      TAG_PORT,
                      String.valueOf(self.port()),
                      TAG_ROLE,
                      self.metadata().getOrDefault("role", DEFAULT_ROLE));
    }

    private List<PeerInfo> toPeerInfoList(List<ResourceRow> rows) {
        return rows.stream()
                   .map(this::rowToPeerInfo)
                   .toList();
    }

    private PeerInfo rowToPeerInfo(ResourceRow row) {
        return new PeerInfo(extractHost(row), extractPort(row), extractMetadata(row));
    }

    private static String extractHost(ResourceRow row) {
        return row.name();
    }

    private int extractPort(ResourceRow row) {
        return portTag.portOf(row.name(),
                              option(row.tags()).flatMap(tags -> option(tags.get(TAG_PORT))));
    }

    private static Map<String, String> extractMetadata(ResourceRow row) {
        return option(row.tags()).or(Map.of());
    }

    private void pollLoop(Consumer<List<PeerInfo>> onChange) {
        var previousPeers = new AtomicReference<Set<String>>(Set.of());

        while (!Thread.currentThread().isInterrupted()) {
            pollOnce(onChange, previousPeers);
            sleepOrExit();
        }
    }

    private void pollOnce(Consumer<List<PeerInfo>> onChange, AtomicReference<Set<String>> previousPeers) {
        discoverPeers().await()
                     .onFailure(cause -> log.warn("Discovery poll failed: {}",
                                                  cause.message()))
                     .onSuccess(peers -> notifyIfChanged(peers, onChange, previousPeers));
    }

    private static void notifyIfChanged(List<PeerInfo> peers,
                                        Consumer<List<PeerInfo>> onChange,
                                        AtomicReference<Set<String>> previousPeers) {
        var currentKeys = toPeerKeys(peers);

        if (!currentKeys.equals(previousPeers.get())) {
            previousPeers.set(currentKeys);
            onChange.accept(peers);
        }
    }

    private static Set<String> toPeerKeys(List<PeerInfo> peers) {
        return peers.stream()
                    .map(AzureDiscoveryProvider::peerKey)
                    .collect(Collectors.toSet());
    }

    private static String peerKey(PeerInfo peer) {
        return peer.host() + ":" + peer.port();
    }

    private void sleepOrExit() {
        try {
            Thread.sleep(pollIntervalMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void interruptWatchThread() {
        watchThread.stop();
    }

    private static EnvironmentError toDiscoveryError(Cause cause) {
        return EnvironmentError.discoveryFailed("peer discovery", new RuntimeException(cause.message()));
    }
}
