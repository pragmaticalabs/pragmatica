// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.hetzner;

import java.util.HashMap;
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
import org.pragmatica.cloud.hetzner.HetznerClient;
import org.pragmatica.cloud.hetzner.api.Server;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.concurrent.StoppableThread;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;


public final class HetznerDiscoveryProvider implements DiscoveryProvider {
    private static final Logger log = LoggerFactory.getLogger(HetznerDiscoveryProvider.class);
    private static final String LABEL_CLUSTER = "aether-cluster";
    private static final String LABEL_PORT = "aether-port";
    private static final String LABEL_ROLE = "aether-role";
    private static final String DEFAULT_ROLE = "core";

    private static final EnvironmentError NO_SELF_SERVER_ID = EnvironmentError.operationNotSupported("registerSelf/deregisterSelf requires selfServerId");

    private final HetznerClient client;
    private final String clusterName;
    private final Option<Long> selfServerId;
    private final long pollIntervalMs;
    private final PeerPortTag portTag;
    private final StoppableThread watchThread = StoppableThread.stoppableThread();

    private HetznerDiscoveryProvider(HetznerClient client,
                                     String clusterName,
                                     Option<Long> selfServerId,
                                     long pollIntervalMs,
                                     PeerPortTag portTag) {
        this.client = client;
        this.clusterName = clusterName;
        this.selfServerId = selfServerId;
        this.pollIntervalMs = pollIntervalMs;
        this.portTag = portTag;
    }

    public static HetznerDiscoveryProvider hetznerDiscoveryProvider(HetznerClient client,
                                                                    HetznerEnvironmentConfig config) {
        return hetznerDiscoveryProvider(client, config, log::warn);
    }

    /// With the sink for unreadable port tags supplied, so a test can count the reports.
    static HetznerDiscoveryProvider hetznerDiscoveryProvider(HetznerClient client,
                                                             HetznerEnvironmentConfig config,
                                                             Consumer<String> warn) {
        return new HetznerDiscoveryProvider(client,
                                            config.clusterName().map(ClusterName::value).or("default"),
                                            config.selfServerId(),
                                            config.discoveryPollIntervalMs(),
                                            PeerPortTag.peerPortTag(LABEL_PORT, warn));
    }

    @Override
    public Promise<List<PeerInfo>> discoverPeers() {
        return client.listServers(clusterLabelSelector())
                     .map(this::toPeerInfoList)
                     .mapError(HetznerDiscoveryProvider::toDiscoveryError);
    }

    @Override
    public Promise<Unit> watchPeers(Consumer<List<PeerInfo>> onChange) {
        var thread = Thread.ofVirtual().name("hetzner-discovery-watcher").start(() -> pollLoop(onChange));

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
        return selfServerId.map(id -> applyRegistrationLabels(id, self))
                           .or(NO_SELF_SERVER_ID.promise());
    }

    @Override
    public Promise<Unit> deregisterSelf() {
        return selfServerId.map(this::clearLabels)
                           .or(NO_SELF_SERVER_ID.promise());
    }

    private String clusterLabelSelector() {
        return LABEL_CLUSTER + "=" + clusterName;
    }

    /// #442 v2b — Hetzner's label update REPLACES the whole map. Emitting only the discovery labels
    /// here would wipe the `aether-source` / `aether-node-id` labels the create stamped (and the
    /// subsequent `applyNodeIdTag` would then wipe the rest down to `aether-node-id` alone). Read-
    /// modify-write: fetch the server's current labels and overlay the discovery labels (cluster,
    /// port, role), so registration ADDS `aether-port` and refreshes cluster/role without dropping
    /// the create-stamped base set. Runs once at join, serialized on the node, so the lost-update
    /// window is negligible.
    private Promise<Unit> applyRegistrationLabels(long serverId, PeerInfo self) {
        return client.getServer(serverId)
                     .map(server -> mergedSelfLabels(server, self))
                     .flatMap(merged -> client.updateServerLabels(serverId, merged));
    }

    private Map<String, String> mergedSelfLabels(Server server, PeerInfo self) {
        var merged = new HashMap<String, String>(option(server.labels()).or(Map.of()));

        merged.putAll(buildSelfLabels(self));

        return Map.copyOf(merged);
    }

    private Promise<Unit> clearLabels(long serverId) {
        return client.updateServerLabels(serverId, Map.of());
    }

    private Map<String, String> buildSelfLabels(PeerInfo self) {
        return Map.of(LABEL_CLUSTER,
                      clusterName,
                      LABEL_PORT,
                      String.valueOf(self.port()),
                      LABEL_ROLE,
                      self.metadata().getOrDefault("role", DEFAULT_ROLE));
    }

    private List<PeerInfo> toPeerInfoList(List<Server> servers) {
        return servers.stream()
                      .map(this::serverToPeerInfo)
                      .toList();
    }

    private PeerInfo serverToPeerInfo(Server server) {
        return new PeerInfo(extractHost(server), extractPort(server), extractMetadata(server));
    }

    private static String extractHost(Server server) {
        return firstPrivateIp(server).or(() -> publicIpv4(server).or("0.0.0.0"));
    }

    private static Option<String> firstPrivateIp(Server server) {
        return option(server.privateNet()).flatMap(HetznerDiscoveryProvider::firstIp);
    }

    private static Option<String> firstIp(List<Server.PrivateNet> nets) {
        return Option.from(nets.stream().findFirst()).map(Server.PrivateNet::ip);
    }

    private static Option<String> publicIpv4(Server server) {
        return option(server.publicNet()).flatMap(net -> option(net.ipv4()))
                     .map(Server.Ipv4::ip);
    }

    private int extractPort(Server server) {
        return portTag.portOf(String.valueOf(server.id()),
                              option(server.labels()).flatMap(labels -> option(labels.get(LABEL_PORT))));
    }

    private static Map<String, String> extractMetadata(Server server) {
        return option(server.labels()).or(Map.of());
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
                    .map(HetznerDiscoveryProvider::peerKey)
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
