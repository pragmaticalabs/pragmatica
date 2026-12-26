// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.deployment;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent.*;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.aether.metrics.deployment.DeploymentMetrics.DeploymentStatus;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsEntry;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPing;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPong;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageReceiver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.option;


public interface DeploymentMetricsCollector {
    int DEFAULT_RETENTION_COUNT = 10;

    @MessageReceiver
    @Contract
    void onDeploymentStarted(DeploymentStarted event);

    @MessageReceiver
    @Contract
    void onStateTransition(StateTransition event);

    @MessageReceiver
    @Contract
    void onDeploymentCompleted(DeploymentCompleted event);

    @MessageReceiver
    @Contract
    void onDeploymentFailed(DeploymentFailed event);

    Map<Artifact, List<DeploymentMetrics>> allDeploymentMetrics();
    List<DeploymentMetrics> metricsFor(Artifact artifact);
    Map<DeploymentKey, DeploymentMetrics> inProgressDeployments();

    @MessageReceiver
    @Contract
    void onDeploymentMetricsPing(DeploymentMetricsPing ping);

    @MessageReceiver
    @Contract
    void onDeploymentMetricsPong(DeploymentMetricsPong pong);

    @MessageReceiver
    @Contract
    void onMembershipDecision(MembershipDecision decision);

    org.pragmatica.lang.Unit onNodeDeparture(NodeId node);
    Map<String, List<DeploymentMetricsEntry>> collectLocalEntries();

    record DeploymentKey(Artifact artifact, NodeId nodeId) {}

    static DeploymentMetricsCollector deploymentMetricsCollector(NodeId self, ClusterNetwork network) {
        return new DeploymentMetricsCollectorImpl(self, network, DEFAULT_RETENTION_COUNT);
    }

    static DeploymentMetricsCollector deploymentMetricsCollector(NodeId self,
                                                                 ClusterNetwork network,
                                                                 int retentionCount) {
        return new DeploymentMetricsCollectorImpl(self, network, retentionCount);
    }
}

class DeploymentMetricsCollectorImpl implements DeploymentMetricsCollector {
    private static final Logger log = LoggerFactory.getLogger(DeploymentMetricsCollectorImpl.class);

    private final NodeId self;
    private final ClusterNetwork network;
    private final int retentionCount;
    private final ConcurrentHashMap<DeploymentKey, DeploymentMetrics> inProgress = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Artifact, List<DeploymentMetrics>> completed = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Artifact, List<DeploymentMetrics>> remoteMetrics = new ConcurrentHashMap<>();

    private static final int MAX_NAMED_ARTIFACTS = 100;
    private static final String FURTHER_ARTIFACTS = "(further artifacts)";

    /// Artifact names of peers this node could not read, each logged once: peers repeat their metrics on every ping. Such a name never becomes
    /// readable, so none leaves the set; it holds at most [#MAX_NAMED_ARTIFACTS], and one last line says that further ones go unnamed.
    private final Set<String> unreadableArtifacts = ConcurrentHashMap.newKeySet();

    DeploymentMetricsCollectorImpl(NodeId self, ClusterNetwork network, int retentionCount) {
        this.self = self;
        this.network = network;
        this.retentionCount = retentionCount;
    }

    @Override
    @Contract
    public void onDeploymentStarted(DeploymentStarted event) {
        var key = new DeploymentKey(event.artifact(), event.targetNode());
        var metrics = DeploymentMetrics.deploymentMetrics(event.artifact(), event.targetNode(), event.timestamp());

        inProgress.put(key, metrics);
        log.debug("Deployment started: {} on {}", event.artifact(), event.targetNode());
    }

    @Override
    @Contract
    public void onStateTransition(StateTransition event) {
        var key = new DeploymentKey(event.artifact(), event.nodeId());

        inProgress.computeIfPresent(key,
                                    (_, metrics) -> updateMetricsForTransition(metrics,
                                                                               event.from(),
                                                                               event.to(),
                                                                               event.timestamp()));
        log.trace("State transition: {} on {} from {} to {}", event.artifact(), event.nodeId(), event.from(), event.to());
    }

    private DeploymentMetrics updateMetricsForTransition(DeploymentMetrics metrics,
                                                         SliceState from,
                                                         SliceState to,
                                                         long timestamp) {
        return switch (to) {
            case LOAD -> metrics.withLoadTime(timestamp);
            case LOADED -> metrics.withLoadedTime(timestamp);
            case ACTIVATE -> metrics.withActivateTime(timestamp);
            default -> metrics;
        };
    }

    @Override
    @Contract
    public void onDeploymentCompleted(DeploymentCompleted event) {
        var key = new DeploymentKey(event.artifact(), event.nodeId());

        option(inProgress.remove(key)).onPresent(metrics -> finalizeCompleted(event, metrics));
    }

    private void finalizeCompleted(DeploymentCompleted event, DeploymentMetrics metrics) {
        var completedMetrics = metrics.completed(event.timestamp());

        addToCompleted(event.artifact(), completedMetrics);
        log.info("Deployment completed: {} on {} in {}ms",
                 event.artifact(),
                 event.nodeId(),
                 completedMetrics.fullDeploymentTime());
    }

    @Override
    @Contract
    public void onDeploymentFailed(DeploymentFailed event) {
        var key = new DeploymentKey(event.artifact(), event.nodeId());

        option(inProgress.remove(key)).onPresent(metrics -> finalizeFailed(event, metrics));
    }

    private void finalizeFailed(DeploymentFailed event, DeploymentMetrics metrics) {
        var failedMetrics = toFailedMetrics(event, metrics);

        addToCompleted(event.artifact(), failedMetrics);
        log.warn("Deployment failed: {} on {} at state {}: {}",
                 event.artifact(),
                 event.nodeId(),
                 event.failedAt(),
                 event.errorMessage());
    }

    private DeploymentMetrics toFailedMetrics(DeploymentFailed event, DeploymentMetrics metrics) {
        return switch (event.failedAt()) {
            case LOADING -> metrics.failedLoading(event.timestamp());
            case ACTIVATING, ROUTING -> metrics.failedActivating(event.timestamp());
            default -> metrics.failedLoading(event.timestamp());
        };
    }

    private void addToCompleted(Artifact artifact, DeploymentMetrics metrics) {
        completed.compute(artifact, (_, list) -> prependAndTrim(list, metrics));
    }

    @SuppressWarnings("JBCT-RET-06")  // JDK Map.compute remap: the existing-list arg is null when the artifact key is absent
    private List<DeploymentMetrics> prependAndTrim(List<DeploymentMetrics> existing, DeploymentMetrics metrics) {
        var newList = new ArrayList<>(existing != null
                                      ? existing
                                      : List.<DeploymentMetrics> of());

        newList.addFirst(metrics);
        while (newList.size() > retentionCount) {
            newList.removeLast();
        }

        return List.copyOf(newList);
    }

    @Override
    public Map<Artifact, List<DeploymentMetrics>> allDeploymentMetrics() {
        var result = new HashMap<Artifact, List<DeploymentMetrics>>();

        completed.forEach((artifact, list) -> result.put(artifact, sortByStartTimeDesc(list)));
        remoteMetrics.forEach((artifact, remoteList) -> result.merge(artifact, remoteList, this::mergeMetricsList));

        return result;
    }

    private List<DeploymentMetrics> sortByStartTimeDesc(List<DeploymentMetrics> list) {
        var sorted = new ArrayList<>(list);

        sorted.sort((a, b) -> Long.compare(b.startTime(), a.startTime()));

        return sorted;
    }

    @Override
    public List<DeploymentMetrics> metricsFor(Artifact artifact) {
        var local = completed.getOrDefault(artifact, List.of());
        var remote = remoteMetrics.getOrDefault(artifact, List.of());

        if (remote.isEmpty() && local.isEmpty()) {
            return List.of();
        }

        return mergeMetricsList(local, remote);
    }

    private List<DeploymentMetrics> mergeMetricsList(List<DeploymentMetrics> first, List<DeploymentMetrics> second) {
        var merged = new ArrayList<>(first);

        merged.addAll(second);
        merged.sort((a, b) -> Long.compare(b.startTime(), a.startTime()));

        return merged.size() > retentionCount
               ? merged.subList(0, retentionCount)
               : merged;
    }

    @Override
    public Map<DeploymentKey, DeploymentMetrics> inProgressDeployments() {
        return Map.copyOf(inProgress);
    }

    @Override
    @Contract
    public void onDeploymentMetricsPing(DeploymentMetricsPing ping) {
        if (!ping.sender().equals(self)) {
            storeRemoteMetrics(ping.metrics());
        }

        network.send(ping.sender(), new DeploymentMetricsPong(self, collectLocalEntries()));
    }

    @Override
    @Contract
    public void onDeploymentMetricsPong(DeploymentMetricsPong pong) {
        if (!pong.sender().equals(self)) {
            storeRemoteMetrics(pong.metrics());
        }
    }

    @Override
    @Contract
    public void onMembershipDecision(MembershipDecision decision) {
        switch (decision) {
            case MembershipDecision.NodeRemoved(NodeId removedNode, _, _, _) -> onNodeDeparture(removedNode);
            case MembershipDecision.NodeDecommissioned(NodeId decommissioned, _, _, _) -> onNodeDeparture(decommissioned);
            default -> {}
        }
    }

    public org.pragmatica.lang.Unit onNodeDeparture(NodeId nodeId) {
        removeInProgressForNode(nodeId);
        removeRemoteMetricsForNode(nodeId);

        return org.pragmatica.lang.Unit.unit();
    }

    private void removeInProgressForNode(NodeId nodeId) {
        var toRemove = inProgress.keySet().stream().filter(key -> key.nodeId()
                                                                     .equals(nodeId)).toList();

        toRemove.forEach(inProgress::remove);
        if (!toRemove.isEmpty()) {
            log.debug("Cleaned up in-progress metrics for departed node {}", nodeId);
        }
    }

    private void removeRemoteMetricsForNode(NodeId nodeId) {
        remoteMetrics.replaceAll((_, metricsList) -> filterOutNode(metricsList, nodeId));
        remoteMetrics.entrySet().removeIf(e -> e.getValue()
                                                .isEmpty());
    }

    private List<DeploymentMetrics> filterOutNode(List<DeploymentMetrics> metricsList, NodeId nodeId) {
        return metricsList.stream()
                          .filter(m -> !m.nodeId()
                                         .equals(nodeId))
                          .toList();
    }

    private void storeRemoteMetrics(Map<String, List<DeploymentMetricsEntry>> entries) {
        entries.forEach(this::storeRemoteArtifactMetrics);
    }

    private void storeRemoteArtifactMetrics(String artifactStr, List<DeploymentMetricsEntry> entryList) {
        Artifact.artifact(artifactStr)
                .onSuccess(artifact -> storeFilteredMetrics(artifact, entryList))
                .onFailure(cause -> reportUnreadableArtifact(artifactStr, cause));
    }

    private void reportUnreadableArtifact(String artifactStr, Cause cause) {
        if (unreadableArtifacts.contains(artifactStr)) {
            return;
        }

        if (unreadableArtifacts.size() < MAX_NAMED_ARTIFACTS) {
            nameUnreadableArtifact(artifactStr, cause);
        } else {
            reportFurtherArtifacts();
        }
    }

    private void nameUnreadableArtifact(String artifactStr, Cause cause) {
        if (unreadableArtifacts.add(artifactStr)) {
            log.warn("Deployment metrics of a peer for artifact '{}' are left out on this node, the name cannot be read (logged once): {}",
                     artifactStr,
                     cause.message());
        }
    }

    private void reportFurtherArtifacts() {
        if (unreadableArtifacts.add(FURTHER_ARTIFACTS)) {
            log.warn("Peers sent more than {} artifact names that cannot be read; the metrics of further ones are left out without being named",
                     MAX_NAMED_ARTIFACTS);
        }
    }

    private void storeFilteredMetrics(Artifact artifact, List<DeploymentMetricsEntry> entryList) {
        var filteredList = entryList.stream()
                                    .map(DeploymentMetrics::fromEntry)
                                    .flatMap(Option::stream)
                                    .filter(m -> !m.nodeId()
                                                   .equals(self))
                                    .toList();

        if (!filteredList.isEmpty()) {
            remoteMetrics.put(artifact, filteredList);
        }
    }

    @Override
    public Map<String, List<DeploymentMetricsEntry>> collectLocalEntries() {
        var result = new HashMap<String, List<DeploymentMetricsEntry>>();

        completed.forEach((artifact, metricsList) -> result.put(artifact.asString(), toEntries(metricsList)));

        return result;
    }

    private List<DeploymentMetricsEntry> toEntries(List<DeploymentMetrics> metricsList) {
        return metricsList.stream()
                          .map(DeploymentMetrics::toEntry)
                          .toList();
    }
}
