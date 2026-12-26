// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.aws;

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
import org.pragmatica.cloud.aws.AwsClient;
import org.pragmatica.cloud.aws.api.DescribeInstancesResponse;
import org.pragmatica.cloud.aws.api.Instance;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.concurrent.StoppableThread;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;


public final class AwsDiscoveryProvider implements DiscoveryProvider {
    private static final Logger log = LoggerFactory.getLogger(AwsDiscoveryProvider.class);
    private static final String TAG_CLUSTER = "aether-cluster";
    private static final String TAG_PORT = "aether-port";
    private static final String TAG_ROLE = "aether-role";
    private static final String DEFAULT_ROLE = "core";

    private final AwsClient client;
    private final String clusterName;
    private final long pollIntervalMs;
    private final PeerPortTag portTag;
    private final StoppableThread watchThread = StoppableThread.stoppableThread();

    private AwsDiscoveryProvider(AwsClient client, String clusterName, long pollIntervalMs, PeerPortTag portTag) {
        this.client = client;
        this.clusterName = clusterName;
        this.pollIntervalMs = pollIntervalMs;
        this.portTag = portTag;
    }

    public static AwsDiscoveryProvider awsDiscoveryProvider(AwsClient client, AwsEnvironmentConfig config) {
        return awsDiscoveryProvider(client, config, log::warn);
    }

    /// With the sink for unreadable port tags supplied, so a test can count the reports.
    static AwsDiscoveryProvider awsDiscoveryProvider(AwsClient client,
                                                     AwsEnvironmentConfig config,
                                                     Consumer<String> warn) {
        return new AwsDiscoveryProvider(client,
                                        config.clusterName().map(ClusterName::value).or("default"),
                                        config.discoveryPollIntervalMs(),
                                        PeerPortTag.peerPortTag(TAG_PORT, warn));
    }

    @Override
    public Promise<List<PeerInfo>> discoverPeers() {
        return client.describeInstances(TAG_CLUSTER, clusterName)
                     .map(this::toPeerInfoList)
                     .mapError(AwsDiscoveryProvider::toDiscoveryError);
    }

    @Override
    public Promise<Unit> watchPeers(Consumer<List<PeerInfo>> onChange) {
        var thread = Thread.ofVirtual().name("aws-discovery-watcher").start(() -> pollLoop(onChange));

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
        return EnvironmentError.operationNotSupported("registerSelf — use EC2 tags directly").promise();
    }

    @Override
    public Promise<Unit> deregisterSelf() {
        return EnvironmentError.operationNotSupported("deregisterSelf — use EC2 tags directly").promise();
    }

    private List<PeerInfo> toPeerInfoList(DescribeInstancesResponse response) {
        return response.allInstances()
                       .stream()
                       .filter(AwsDiscoveryProvider::isRunning)
                       .map(this::instanceToPeerInfo)
                       .toList();
    }

    private static boolean isRunning(Instance instance) {
        return "running".equals(instance.instanceState().name());
    }

    private PeerInfo instanceToPeerInfo(Instance instance) {
        return new PeerInfo(extractHost(instance), extractPort(instance), extractMetadata(instance));
    }

    private static String extractHost(Instance instance) {
        return option(instance.privateIpAddress()).or(() -> option(instance.publicIpAddress()).or("0.0.0.0"));
    }

    private int extractPort(Instance instance) {
        return portTag.portOf(instance.instanceId(), tagValue(instance, TAG_PORT));
    }

    private static Map<String, String> extractMetadata(Instance instance) {
        return AwsComputeProvider.extractTags(instance);
    }

    private static Option<String> tagValue(Instance instance, String key) {
        return option(instance.tagSet()).flatMap(ts -> option(ts.items()))
                     .flatMap(tags -> findTagValue(tags, key));
    }

    private static Option<String> findTagValue(List<Instance.Tag> tags, String key) {
        return Option.from(tags.stream().filter(tag -> key.equals(tag.key())).map(Instance.Tag::value).findFirst());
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
                    .map(AwsDiscoveryProvider::peerKey)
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
